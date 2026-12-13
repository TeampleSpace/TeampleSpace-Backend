package com.teamplespace.materials.service;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.collaboration.service.ProjectEvents;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 자료에 팀원이 남기는 댓글. 읽기와 쓰기 권한은 자료 규칙을 그대로 따른다
@Service
public class MaterialComments {

	public record CommentRequest(String body, JsonNode anchor) {
	}

	static final int BODY_MAX = 2000;
	// 고른 글의 위치. 서버는 형식과 길이만 보고 뜻은 화면이 정한다
	private static final Map<String, int[]> ANCHOR = Map.of("exact", new int[] { 1, 1000 }, "prefix", new int[] { 0, 100 },
			"suffix", new int[] { 0, 100 }, "start", new int[] { 1, 1000 }, "end", new int[] { 1, 1000 });
	private static final int LIMIT_DEFAULT = 50;
	private static final int LIMIT_MAX = 100;

	private final MaterialService materials;
	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final ProjectEvents events;
	private final IdempotencyStore idempotency;

	public MaterialComments(MaterialService materials, JdbcClient jdbc, ObjectMapper json, ProjectEvents events,
			IdempotencyStore idempotency) {
		this.materials = materials;
		this.jdbc = jdbc;
		this.json = json;
		this.events = events;
		this.idempotency = idempotency;
	}

	// 오래된 댓글부터 돌려준다. cursor는 앞 페이지 마지막 댓글의 식별자다
	@Transactional(readOnly = true)
	public Map<String, Object> list(UUID actor, UUID materialId, String cursor, Integer limit) {
		materials.readable(actor, materialId);
		int size = limit == null ? LIMIT_DEFAULT : limit;
		if (size < 1 || size > LIMIT_MAX) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		String after = cursor == null ? null : cursorId(cursor);
		// 이 자료의 댓글이 아닌 커서는 빈 페이지 대신 오류로 알린다
		if (after != null && jdbc.sql("SELECT COUNT(*) FROM material_comments WHERE id = UUID_TO_BIN(?) AND material_id = UUID_TO_BIN(?)")
			.params(after, materialId.toString()).query(Integer.class).single() == 0) {
			throw new ApiException(ErrorCode.INVALID_CURSOR);
		}
		List<Map<String, Object>> items = jdbc.sql("""
				SELECT BIN_TO_UUID(c.id) AS id, c.body, BIN_TO_UUID(c.author_id) AS author_id, u.display_name, c.created_at,
				       CAST(c.anchor AS CHAR) AS anchor, c.resolved_at, BIN_TO_UUID(c.resolved_by) AS resolved_by, r.display_name AS resolver
				FROM material_comments c JOIN users u ON u.id = c.author_id LEFT JOIN users r ON r.id = c.resolved_by
				WHERE c.material_id = UUID_TO_BIN(:material) AND c.deleted_at IS NULL
				  AND (:after IS NULL OR (c.created_at, c.id) > (
				      SELECT created_at, id FROM material_comments WHERE id = UUID_TO_BIN(:after) AND material_id = UUID_TO_BIN(:material)))
				ORDER BY c.created_at, c.id
				LIMIT :size
				""")
			.param("material", materialId.toString())
			.param("after", after)
			.param("size", size + 1)
			.query((rs, n) -> view(materialId, rs))
			.list();
		Map<String, Object> page = new LinkedHashMap<>();
		page.put("items", items.stream().limit(size).toList());
		page.put("nextCursor", items.size() > size ? items.get(size - 1).get("id") : null);
		return page;
	}

	@Transactional
	public Map<String, Object> create(UUID actor, UUID materialId, CommentRequest input, String keyValue) {
		var row = materials.writable(actor, materialId);
		// 앞뒤 공백을 걷은 뒤 길이를 잰다
		String body = materials.text(input.body() == null ? null : input.body().strip(), "body", BODY_MAX, true);
		if (body.isEmpty()) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "body", "REQUIRED", "내용을 입력해 주세요.");
		}
		anchor(input.anchor());
		ObjectNode request = json.valueToTree(input);
		// 위치 없는 요청은 전과 같은 값으로 재전송을 가린다
		if (input.anchor() == null) {
			request.remove("anchor");
		}
		var key = materials.key(actor, "/v1/materials/" + materialId + "/comments", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(request));
		if (stored.isPresent()) {
			return materials.read(stored.get().body());
		}
		UUID id = UUID.randomUUID();
		jdbc.sql("""
				INSERT INTO material_comments (id, project_id, material_id, author_id, body, anchor)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), ?, ?)
				""")
			.params(id.toString(), row.projectId().toString(), materialId.toString(), actor.toString(), body,
					input.anchor() == null ? null : json.writeValueAsString(input.anchor()))
			.update();
		append(row.projectId(), "material.comment.created", actor, materialId, id);
		Map<String, Object> created = comment(materialId, id);
		idempotency.complete(key, true, 201, json.writeValueAsString(created), id);
		return created;
	}

	// 자료에 쓸 수 있는 팀원이면 누구나 해결하고 다시 연다. 이미 같은 상태면 이벤트 없이 그대로 돌려준다
	@Transactional
	public Map<String, Object> update(UUID actor, UUID materialId, UUID commentId, JsonNode input) {
		var row = materials.writable(actor, materialId);
		if (input == null || !input.isObject() || input.size() != 1 || !input.path("resolved").isBoolean()) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "resolved", "INVALID", "해결 여부를 보내 주세요.");
		}
		boolean resolved = input.get("resolved").asBoolean();
		Boolean current = jdbc.sql("""
				SELECT resolved_at IS NOT NULL FROM material_comments
				WHERE id = UUID_TO_BIN(?) AND material_id = UUID_TO_BIN(?) AND deleted_at IS NULL FOR UPDATE
				""")
			.params(commentId.toString(), materialId.toString())
			.query(Boolean.class)
			.optional()
			.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (current != resolved) {
			jdbc.sql("""
					UPDATE material_comments SET resolved_at = IF(:resolved, UTC_TIMESTAMP(6), NULL),
					       resolved_by = IF(:resolved, UUID_TO_BIN(:actor), NULL)
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("resolved", resolved)
				.param("actor", actor.toString())
				.param("id", commentId.toString())
				.update();
			append(row.projectId(), "material.comment.updated", actor, materialId, commentId);
		}
		return comment(materialId, commentId);
	}

	// 작성자만 지운다. 이미 지운 댓글을 다시 지우면 같은 결과를 돌려준다
	@Transactional
	public Map<String, Object> delete(UUID actor, UUID materialId, UUID commentId) {
		var row = materials.writable(actor, materialId);
		var comment = jdbc.sql("""
				SELECT BIN_TO_UUID(author_id) AS author_id, deleted_at FROM material_comments
				WHERE id = UUID_TO_BIN(?) AND material_id = UUID_TO_BIN(?) FOR UPDATE
				""")
			.params(commentId.toString(), materialId.toString())
			.query()
			.listOfRows()
			.stream()
			.findFirst()
			.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!actor.toString().equals(comment.get("author_id"))) {
			throw new ApiException(ErrorCode.FORBIDDEN);
		}
		if (comment.get("deleted_at") == null) {
			jdbc.sql("UPDATE material_comments SET deleted_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?)")
				.param(commentId.toString())
				.update();
			append(row.projectId(), "material.comment.deleted", actor, materialId, commentId);
		}
		return Map.of("id", commentId.toString(), "materialId", materialId.toString(), "deleted", true);
	}

	private void append(UUID projectId, String type, UUID actor, UUID materialId, UUID commentId) {
		ObjectNode payload = json.createObjectNode();
		payload.put("materialId", materialId.toString());
		payload.put("commentId", commentId.toString());
		events.append(projectId, type, actor, null, materialId, payload);
	}

	private Map<String, Object> comment(UUID materialId, UUID id) {
		return jdbc.sql("""
				SELECT BIN_TO_UUID(c.id) AS id, c.body, BIN_TO_UUID(c.author_id) AS author_id, u.display_name, c.created_at,
				       CAST(c.anchor AS CHAR) AS anchor, c.resolved_at, BIN_TO_UUID(c.resolved_by) AS resolved_by, r.display_name AS resolver
				FROM material_comments c JOIN users u ON u.id = c.author_id LEFT JOIN users r ON r.id = c.resolved_by
				WHERE c.id = UUID_TO_BIN(?)
				""")
			.param(id.toString())
			.query((rs, n) -> view(materialId, rs))
			.single();
	}

	// 위치 없는 댓글과 해결되지 않은 댓글에는 그 항목을 넣지 않는다
	private Map<String, Object> view(UUID materialId, ResultSet rs) throws SQLException {
		Map<String, Object> comment = new LinkedHashMap<>();
		comment.put("id", rs.getString("id"));
		comment.put("materialId", materialId.toString());
		comment.put("body", rs.getString("body"));
		comment.put("author", Map.of("userId", rs.getString("author_id"), "name", rs.getString("display_name")));
		comment.put("createdAt", rs.getObject("created_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
		if (rs.getString("anchor") != null) {
			comment.put("anchor", json.readTree(rs.getString("anchor")));
		}
		if (rs.getObject("resolved_at") != null) {
			comment.put("resolvedAt", rs.getObject("resolved_at", LocalDateTime.class).toInstant(ZoneOffset.UTC));
			comment.put("resolvedBy", Map.of("userId", rs.getString("resolved_by"), "name", rs.getString("resolver")));
		}
		return comment;
	}

	private static void anchor(JsonNode anchor) {
		if (anchor == null) {
			return;
		}
		boolean valid = anchor.isObject() && anchor.has("exact") && anchor.has("start") == anchor.has("end");
		if (valid) {
			for (var entry : anchor.properties()) {
				int[] range = ANCHOR.get(entry.getKey());
				String text = entry.getValue().isString() ? entry.getValue().asString() : null;
				int length = text == null ? -1 : text.codePointCount(0, text.length());
				valid &= range != null && length >= range[0] && length <= range[1];
			}
		}
		if (!valid) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "anchor", "INVALID", "선택한 글의 위치를 확인해 주세요.");
		}
	}

	private static String cursorId(String cursor) {
		try {
			return UUID.fromString(cursor).toString();
		}
		catch (IllegalArgumentException ex) {
			throw new ApiException(ErrorCode.INVALID_CURSOR);
		}
	}

}
