package com.teamplespace.materials.service;

import java.io.InputStream;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.teamplespace.billing.service.BillingService;
import com.teamplespace.materials.infra.FileStorage;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;
import com.teamplespace.workspace.service.ProjectAccess;

import tools.jackson.databind.ObjectMapper;

// 자료 업로드 준비, 파일 전송, 검사 뒤 자료 등록, 원문 파일 내려 주기
@Service
public class UploadService {

	public record UploadRequest(String kind, String fileName, String mimeType, Long sizeBytes, String checksumSha256) {
	}

	public record FileRequest(UUID uploadId, String title, String description) {
	}

	public record ImageRequest(UUID uploadId) {
	}

	// 내려 줄 원문 파일
	public record StoredFile(Path path, String mimeType, String fileName) {
	}

	private record Upload(UUID id, UUID userId, String kind, String name, String mime, long size, byte[] checksum,
			String stagingKey, String state, LocalDateTime expiresAt) {
	}

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	private final Clock clock;

	private final ProjectAccess access;

	private final IdempotencyStore idempotency;

	private final FileStorage storage;

	private final MaterialService materials;

	private final TransactionTemplate transaction;

	private final BillingService billing;

	private final long pdfMaxBytes;

	private final Duration uploadTtl;

	public UploadService(JdbcClient jdbc, ObjectMapper json, Clock clock, ProjectAccess access,
			IdempotencyStore idempotency, FileStorage storage, MaterialService materials,
			TransactionTemplate transaction, BillingService billing,
			@Value("${teamplespace.materials.pdf-max-bytes:20971520}") long pdfMaxBytes,
			@Value("${teamplespace.storage.upload-url-ttl:10m}") Duration uploadTtl) {
		this.jdbc = jdbc;
		this.json = json;
		this.clock = clock;
		this.access = access;
		this.idempotency = idempotency;
		this.storage = storage;
		this.materials = materials;
		this.transaction = transaction;
		this.billing = billing;
		this.pdfMaxBytes = pdfMaxBytes;
		this.uploadTtl = uploadTtl;
	}

	// 형식과 크기를 확인하고 임시 위치로 보낼 전송 주소를 발급한다
	@Transactional
	public Map<String, Object> prepare(UUID actor, UUID projectId, UploadRequest input) {
		// 한도 판정이 사용자 행을 잠그므로 파일 확정처럼 프로젝트를 먼저 잠근다
		access.lock(projectId);
		access.requireMember(projectId, actor);
		if (!"material_pdf".equals(input.kind()) && !"material_file".equals(input.kind()) && !"image".equals(input.kind())) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "kind", "NOT_ALLOWED", "올릴 수 없는 종류예요.");
		}
		String name = input.fileName() == null ? "" : input.fileName().replace('\\', '/');
		name = name.substring(name.lastIndexOf('/') + 1).strip();
		if (name.isEmpty() || name.length() > MaterialService.TITLE_MAX) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "fileName", "INVALID", "파일 이름을 확인해 주세요.");
		}
		MaterialFileType type = MaterialFileType.fromMime(input.mimeType());
		if (type == null || !type.allows(input.kind()) || !type.acceptsName(name)) {
			throw ApiException.field(ErrorCode.UPLOAD_TYPE_NOT_ALLOWED, "file", "TYPE_NOT_ALLOWED", "지원하지 않는 파일 형식이에요.");
		}
		if (input.sizeBytes() == null || input.sizeBytes() < 1) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "sizeBytes", "INVALID", "빈 파일은 올릴 수 없어요.");
		}
		long maxBytes = "image".equals(input.kind()) ? MaterialFileType.IMAGE_MAX_BYTES : pdfMaxBytes;
		if (input.sizeBytes() > maxBytes) {
			throw ApiException.field(ErrorCode.UPLOAD_TOO_LARGE, "file", "TOO_LARGE",
					(maxBytes / 1024 / 1024) + "MB까지 올릴 수 있어요.");
		}
		if (input.checksumSha256() == null || !input.checksumSha256().matches("[0-9a-f]{64}")) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "checksumSha256", "INVALID", "파일 확인 값을 다시 계산해 주세요.");
		}
		billing.check(actor, BillingService.UPLOAD_BYTES, input.sizeBytes());
		UUID id = UUID.randomUUID();
		Instant expiresAt = clock.instant().plus(uploadTtl).truncatedTo(java.time.temporal.ChronoUnit.SECONDS);
		jdbc.sql("""
				INSERT INTO uploads (id, project_id, user_id, kind, original_name, claimed_mime, size_bytes, checksum,
				                     staging_key, state, expires_at)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), ?, ?, ?, ?, ?, ?, 'prepared', ?)
				""")
			.params(id.toString(), projectId.toString(), actor.toString(), input.kind(), name, type.mime, input.sizeBytes(),
					HexFormat.of().parseHex(input.checksumSha256()), "staging/" + id,
					LocalDateTime.ofInstant(expiresAt, ZoneOffset.UTC))
			.update();
		Map<String, Object> ticket = new LinkedHashMap<>();
		ticket.put("uploadId", id.toString());
		ticket.put("uploadUrl", "/v1/storage/uploads/" + storage.sign("upload", id, expiresAt));
		ticket.put("uploadMethod", "PUT");
		ticket.put("uploadHeaders", Map.of("Content-Type", type.mime));
		ticket.put("expiresAt", expiresAt);
		return ticket;
	}

	// 전송 주소로 온 파일을 임시 위치에 받는다. 등록 전에는 같은 주소로 다시 보낼 수 있다
	public void receive(UUID actor, String token, long declaredLength, InputStream body) {
		UUID id = storage.verify("upload", token, clock.instant())
			.orElseThrow(() -> new ApiException(ErrorCode.FILE_URL_EXPIRED));
		Upload upload = find(id, null, false);
		if (upload == null || !upload.userId().equals(actor)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		requireOpen(upload);
		if (declaredLength > upload.size() || storage.receive(upload.stagingKey(), body, upload.size()) < 0) {
			throw ApiException.field(ErrorCode.UPLOAD_TOO_LARGE, "file", "SIZE_MISMATCH", "준비한 크기보다 큰 파일이에요.");
		}
	}

	// 전송한 파일을 검사해 바뀌지 않는 원본으로 확정하고 자료와 분석 작업을 만든다
	// 파일 이동과 검사는 프로젝트 잠금 밖에서 하고 잠금 안에서는 기록만 한다
	public Map<String, Object> createFile(UUID actor, UUID projectId, FileRequest input, String keyValue) {
		Object outcome = transaction.execute(status -> {
			access.requireMember(projectId, actor);
			if (input.uploadId() == null) {
				throw ApiException.field(ErrorCode.VALIDATION_FAILED, "uploadId", "REQUIRED", "업로드를 먼저 준비해 주세요.");
			}
			String title = materials.title(input.title(), false);
			String description = materials.text(input.description(), "description", MaterialService.DESCRIPTION_MAX, false)
				.strip();
			var key = materials.key(actor, "/v1/projects/" + projectId + "/materials/file", keyValue);
			var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(json.valueToTree(input)));
			if (stored.isPresent()) {
				// 거절도 처음 결과 그대로 다시 알린다
				return stored.get().status() == 201 ? materials.read(stored.get().body())
						: rejected(materials.read(stored.get().body()).get("reason").toString());
			}
			Upload upload = open(input.uploadId(), projectId, actor, false);
			UUID fileId = UUID.randomUUID();
			String reason = accept(upload, projectId, fileId, "files/", key);
			if (reason != null) {
				return rejected(reason);
			}
			// 검사하는 사이 팀에서 빠졌으면 기록하지 않는다
			access.requireMember(projectId, actor);
			UUID materialId = materials.insert(projectId, actor, "file", title.isEmpty() ? upload.name() : title,
					description.isEmpty() ? null : description, "processing", null);
			jdbc.sql("UPDATE materials SET source_file_id = UUID_TO_BIN(?) WHERE id = UUID_TO_BIN(?)")
				.params(fileId.toString(), materialId.toString())
				.update();
			Map<String, Object> result = materials.startAnalysis(actor, materialId);
			idempotency.complete(key, true, 201, json.writeValueAsString(result), materialId);
			return result;
		});
		if (outcome instanceof ApiException rejection) {
			throw rejection;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> result = (Map<String, Object>) outcome;
		return result;
	}

	// 메모에 넣을 이미지를 검사해 프로젝트 이미지로 확정한다
	// 파일 자료 등록과 같이 업로드 행을 먼저 잠그고 검사가 끝난 뒤 프로젝트를 잠근다. 순서가 다르면 같은 업로드로 동시에 요청할 때 교착된다
	public Map<String, Object> createImage(UUID actor, UUID projectId, ImageRequest input, String keyValue) {
		Object outcome = transaction.execute(status -> {
			access.requireMember(projectId, actor);
			if (input.uploadId() == null) {
				throw ApiException.field(ErrorCode.VALIDATION_FAILED, "uploadId", "REQUIRED", "업로드를 먼저 준비해 주세요.");
			}
			var key = materials.key(actor, "/v1/projects/" + projectId + "/images", keyValue);
			var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(json.valueToTree(input)));
			if (stored.isPresent()) {
				return stored.get().status() == 201 ? materials.read(stored.get().body())
						: rejected(materials.read(stored.get().body()).get("reason").toString());
			}
			Upload upload = open(input.uploadId(), projectId, actor, true);
			UUID fileId = UUID.randomUUID();
			String reason = accept(upload, projectId, fileId, "images/", key);
			if (reason != null) {
				return rejected(reason);
			}
			access.requireMember(projectId, actor);
			Map<String, Object> result = new LinkedHashMap<>();
			result.put("fileObjectId", fileId.toString());
			result.put("url", imageUrl(projectId, fileId));
			idempotency.complete(key, true, 201, json.writeValueAsString(result), fileId);
			return result;
		});
		if (outcome instanceof ApiException rejection) {
			throw rejection;
		}
		@SuppressWarnings("unchecked")
		Map<String, Object> result = (Map<String, Object>) outcome;
		return result;
	}

	static String imageUrl(UUID projectId, UUID fileId) {
		return "/v1/projects/" + projectId + "/images/" + fileId;
	}

	// 자료 원본인데 그 자료가 모두 지워진 파일 f. 메모 이미지처럼 자료에 이어지지 않은 파일은 해당하지 않는다
	public static final String DELETED_SOURCE = """
			(EXISTS (SELECT 1 FROM materials m WHERE m.project_id = f.project_id AND m.source_file_id = f.id)
			 AND NOT EXISTS (SELECT 1 FROM materials m WHERE m.project_id = f.project_id AND m.source_file_id = f.id AND m.deleted_at IS NULL))""";

	// 슬라이드에 놓을 수 있는 이미지 파일 f. 요소 추가와 이미지 목록이 같은 기준을 쓴다
	public static final String PLACEABLE_IMAGE = "f.state = 'ready' AND f.mime_type IN ('image/png', 'image/jpeg', 'image/webp') AND NOT "
			+ DELETED_SOURCE;

	// 슬라이드에 놓을 수 있는 이 프로젝트의 이미지를 최근에 올린 것부터 나눠 준다
	@Transactional(readOnly = true)
	public Map<String, Object> images(UUID actor, UUID projectId, String cursor, Integer limit) {
		access.requireMember(projectId, actor);
		int size = limit == null ? 30 : limit;
		if (size < 1 || size > 100) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		StringBuilder sql = new StringBuilder("""
				SELECT BIN_TO_UUID(f.id) AS id, f.mime_type, f.size_bytes, f.created_at,
				       (SELECT u.original_name FROM uploads u
				        WHERE u.project_id = f.project_id AND u.file_object_id = f.id LIMIT 1) AS file_name,
				       (SELECT BIN_TO_UUID(m.id) FROM materials m
				        WHERE m.project_id = f.project_id AND m.source_file_id = f.id AND m.deleted_at IS NULL
				        ORDER BY m.created_at LIMIT 1) AS material_id
				FROM file_objects f
				WHERE f.project_id = UUID_TO_BIN(:project) AND %s
				""".formatted(PLACEABLE_IMAGE));
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("project", projectId.toString());
		if (cursor != null && !cursor.isEmpty()) {
			// 커서는 앞 페이지 마지막 이미지의 식별자다
			String last;
			try {
				last = UUID.fromString(cursor).toString();
			}
			catch (IllegalArgumentException ex) {
				throw new ApiException(ErrorCode.INVALID_CURSOR);
			}
			LocalDateTime after = jdbc
				.sql("SELECT created_at FROM file_objects WHERE id = UUID_TO_BIN(:id) AND project_id = UUID_TO_BIN(:project)")
				.param("id", last)
				.param("project", projectId.toString())
				.query(LocalDateTime.class)
				.optional()
				.orElseThrow(() -> new ApiException(ErrorCode.INVALID_CURSOR));
			sql.append(" AND (f.created_at < :after OR (f.created_at = :after AND f.id < UUID_TO_BIN(:cursor)))");
			params.put("after", after);
			params.put("cursor", last);
		}
		sql.append(" ORDER BY f.created_at DESC, f.id DESC LIMIT :limit");
		params.put("limit", size + 1);
		List<Map<String, Object>> rows = jdbc.sql(sql.toString()).params(params).query((rs, row) -> {
			Map<String, Object> item = new LinkedHashMap<>();
			String id = rs.getString("id");
			item.put("fileObjectId", id);
			item.put("url", imageUrl(projectId, UUID.fromString(id)));
			item.put("fileName", rs.getString("file_name"));
			item.put("mimeType", rs.getString("mime_type"));
			item.put("sizeBytes", rs.getLong("size_bytes"));
			item.put("createdAt", rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
			item.put("materialId", rs.getString("material_id"));
			return item;
		}).list();
		Map<String, Object> page = new LinkedHashMap<>();
		page.put("items", new ArrayList<>(rows.subList(0, Math.min(size, rows.size()))));
		page.put("nextCursor", rows.size() > size ? rows.get(size - 1).get("fileObjectId") : null);
		return page;
	}

	// 프로젝트 이미지는 그 프로젝트의 활성 팀원만 받는다. 슬라이드에 놓은 이미지 자료의 원본도 같은 주소로 받고 지운 자료의 원본은 막는다
	@Transactional(readOnly = true)
	public StoredFile image(UUID actor, UUID projectId, UUID fileId) {
		access.requireMember(projectId, actor);
		Map<String, Object> row = jdbc.sql("""
				SELECT f.bucket_key, f.mime_type, %s AS deleted FROM file_objects f
				WHERE f.id = UUID_TO_BIN(?) AND f.project_id = UUID_TO_BIN(?) AND f.state = 'ready'
				  AND f.mime_type IN ('image/png', 'image/jpeg', 'image/gif', 'image/webp')
				""".formatted(DELETED_SOURCE)).params(fileId.toString(), projectId.toString())
			.query()
			.listOfRows()
			.stream()
			.findFirst()
			.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (((Number) row.get("deleted")).intValue() != 0) {
			throw new ApiException(ErrorCode.MATERIAL_DELETED);
		}
		return new StoredFile(storage.path((String) row.get("bucket_key")), (String) row.get("mime_type"), null);
	}

	// 내 업로드이고 용도가 맞으며 전송을 마쳤는지 확인한다
	private Upload open(UUID uploadId, UUID projectId, UUID actor, boolean image) {
		Upload upload = find(uploadId, projectId, true);
		if (upload == null || !upload.userId().equals(actor)) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		if (image != upload.kind().equals("image")) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "uploadId", "KIND_MISMATCH", "다른 용도로 준비한 업로드예요.");
		}
		requireOpen(upload);
		if (!storage.exists(upload.stagingKey())) {
			throw new ApiException(ErrorCode.UPLOAD_INCOMPLETE);
		}
		return upload;
	}

	// 전송한 파일을 검사해 바뀌지 않는 원본으로 확정한다. 거절하면 사유를 남기고 돌려준다
	private String accept(Upload upload, UUID projectId, UUID fileId, String folder, IdempotencyStore.Key key) {
		MaterialFileType type = MaterialFileType.fromMime(upload.mime());
		String finalKey = folder + projectId + "/" + fileId + "." + type.extension;
		TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
			@Override
			public void afterCompletion(int completion) {
				if (completion == STATUS_COMMITTED) storage.delete(upload.stagingKey());
				else if (completion == STATUS_ROLLED_BACK) storage.delete(finalKey);
			}
		});
		storage.promote(upload.stagingKey(), finalKey);
		String reason = inspect(upload, finalKey, type);
		if (reason != null) {
			storage.delete(finalKey);
			jdbc.sql("UPDATE uploads SET state = 'rejected' WHERE id = UUID_TO_BIN(?)")
				.param(upload.id().toString())
				.update();
			idempotency.complete(key, false, 422, json.writeValueAsString(Map.of("reason", reason)), upload.id());
			return reason;
		}
		// 기록은 프로젝트 잠금 안에서 한다. 원본 기록이 프로젝트를 참조해 잠금보다 먼저 쓰면 같은 프로젝트의 등록끼리 교착될 수 있다
		access.lock(projectId);
		jdbc.sql("""
				INSERT INTO file_objects (id, project_id, purpose, bucket_key, checksum, mime_type, size_bytes, state,
				                          verified_at)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), ?, ?, ?, ?, ?, 'ready', UTC_TIMESTAMP(6))
				""")
			.params(fileId.toString(), projectId.toString(), upload.kind().equals("image") ? "image" : type.kind(), finalKey,
					upload.checksum(), type.mime, upload.size())
			.update();
		jdbc.sql("""
				UPDATE uploads SET state = 'consumed', consumed_at = UTC_TIMESTAMP(6), file_object_id = UUID_TO_BIN(?)
				WHERE id = UUID_TO_BIN(?)
				""").params(fileId.toString(), upload.id().toString()).update();
		return null;
	}

	// 원문 주소로 온 요청. 주소가 유효해도 지금 팀원인지와 자료가 남아 있는지 다시 확인한다
	@Transactional(readOnly = true)
	public StoredFile file(UUID actor, String token) {
		UUID id = storage.verify("file", token, clock.instant())
			.orElseThrow(() -> new ApiException(ErrorCode.FILE_URL_EXPIRED));
		Map<String, Object> row = jdbc.sql("""
				SELECT BIN_TO_UUID(f.project_id) AS project_id, f.bucket_key, f.mime_type, u.original_name,
				       (SELECT COUNT(*) FROM materials m WHERE m.source_file_id = f.id AND m.deleted_at IS NULL) AS live
				FROM file_objects f JOIN uploads u ON u.file_object_id = f.id
				WHERE f.id = UUID_TO_BIN(?) AND f.state = 'ready'
				""")
			.param(id.toString())
			.query()
			.listOfRows()
			.stream()
			.findFirst()
			.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		access.requireMember(UUID.fromString((String) row.get("project_id")), actor);
		if (((Number) row.get("live")).intValue() == 0) {
			throw new ApiException(ErrorCode.MATERIAL_DELETED);
		}
		return new StoredFile(storage.path((String) row.get("bucket_key")), (String) row.get("mime_type"),
				(String) row.get("original_name"));
	}

	// 등록하지 않고 만료된 업로드의 임시 파일을 하루 뒤에 지운다
	@Scheduled(fixedDelayString = "${teamplespace.storage.cleanup-interval:1h}")
	public void cleanUpExpired() {
		List<String> expired = jdbc.sql("""
				SELECT BIN_TO_UUID(id) FROM uploads WHERE state = 'prepared' AND expires_at < :before LIMIT 200
				""").param("before", LocalDateTime.now(clock).minusDays(1)).query(String.class).list();
		for (String id : expired) {
			storage.delete("staging/" + id);
			jdbc.sql("UPDATE uploads SET state = 'expired' WHERE id = UUID_TO_BIN(?) AND state = 'prepared'")
				.param(id)
				.update();
		}
	}

	// 등록하기 전에 실제 파일 내용과 전송 정보를 대조한다
	private String inspect(Upload upload, String finalKey, MaterialFileType type) {
		if (storage.size(finalKey) != upload.size()) {
			return "SIZE_MISMATCH";
		}
		if (!Arrays.equals(storage.sha256(finalKey), upload.checksum())) {
			return "CHECKSUM_MISMATCH";
		}
		if (type.matches(storage.path(finalKey))) return null;
		return type == MaterialFileType.PDF ? "NOT_PDF" : "TYPE_MISMATCH";
	}

	private static ApiException rejected(String reason) {
		String message = switch (reason) {
			case "SIZE_MISMATCH" -> "전송한 파일의 크기가 처음 선택한 파일과 달라요.";
			case "CHECKSUM_MISMATCH" -> "전송한 파일이 처음 선택한 파일과 달라요.";
			case "NOT_PDF" -> "PDF 파일이 아니에요.";
			default -> "파일 내용이 선택한 형식과 달라요.";
		};
		return ApiException.field(ErrorCode.UPLOAD_REJECTED, "file", reason, message);
	}

	private void requireOpen(Upload upload) {
		if (upload.state().equals("consumed")) {
			throw new ApiException(ErrorCode.UPLOAD_ALREADY_USED);
		}
		if (upload.state().equals("rejected")) {
			throw rejected("application/pdf".equals(upload.mime()) ? "NOT_PDF" : "TYPE_MISMATCH");
		}
		if (upload.state().equals("expired") || !upload.expiresAt().isAfter(LocalDateTime.now(clock))) {
			throw new ApiException(ErrorCode.UPLOAD_EXPIRED);
		}
	}

	private Upload find(UUID id, UUID projectId, boolean lock) {
		return jdbc.sql("""
				SELECT BIN_TO_UUID(id) AS id, BIN_TO_UUID(user_id) AS user_id, kind, original_name, claimed_mime, size_bytes,
				       checksum, staging_key, state, expires_at
				FROM uploads
				WHERE id = UUID_TO_BIN(:id) AND (:project IS NULL OR project_id = UUID_TO_BIN(:project))
				""" + (lock ? " FOR UPDATE" : ""))
			.param("id", id.toString())
			.param("project", projectId == null ? null : projectId.toString())
			.query((rs, n) -> new Upload(UUID.fromString(rs.getString("id")), UUID.fromString(rs.getString("user_id")),
					rs.getString("kind"), rs.getString("original_name"), rs.getString("claimed_mime"), rs.getLong("size_bytes"),
					rs.getBytes("checksum"), rs.getString("staging_key"), rs.getString("state"),
					rs.getObject("expires_at", LocalDateTime.class)))
			.optional()
			.orElse(null);
	}

}
