package com.teamplespace.materials.service;

import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.teamplespace.collaboration.service.MemoUpdates;
import com.teamplespace.collaboration.service.Signals;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.processing.service.JobFailure;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.workspace.service.ProjectAccess;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class ResearchApplications {

	record Target(UUID materialId, String operation, String title, String kind, UUID revisionId,
			long materialVersion, long noteVersion, String note, long memoSeq, long memoEpoch) {
		boolean memoBody() {
			return "memo".equals(kind);
		}
	}

	private record SavedJob(String status, JsonNode snapshot, JsonNode result, UUID requester) { }

	private final MaterialService materials;
	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final ProjectAccess access;
	private final MemoUpdates updates;
	private final Signals signals;
	private final ResearchImages images;

	public ResearchApplications(MaterialService materials, JdbcClient jdbc, ObjectMapper json, ProjectAccess access,
			MemoUpdates updates, Signals signals, ResearchImages images) {
		this.images = images;
		this.materials = materials;
		this.jdbc = jdbc;
		this.json = json;
		this.access = access;
		this.updates = updates;
		this.signals = signals;
	}

	// 프로젝트를 잠근 등록 트랜잭션에서 현재 개정과 팀 메모를 고정한다
	Target target(UUID projectId, UUID actor, JsonNode body) {
		if (body.size() == 1 && body.has("topic")) {
			return null;
		}
		if (!Set.of("topic", "materialId", "operation", "expectedVersion", "expectedMemoSeq", "expectedMemoEpoch").containsAll(body.propertyNames())
				|| !Set.of("append", "revise", "organize").contains(body.path("operation").asString(""))) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		UUID id;
		try {
			id = UUID.fromString(body.path("materialId").asString(""));
			if (!id.toString().equalsIgnoreCase(body.path("materialId").asString())) {
				throw new IllegalArgumentException();
			}
		}
		catch (IllegalArgumentException ex) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "materialId", "INVALID", "자료를 선택해 주세요.");
		}
		var row = materials.find(id, false);
		if (!row.projectId().equals(projectId) || row.deleted()) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		row = materials.find(id, true);
		if (row.deleted()) throw new ApiException(ErrorCode.NOT_FOUND);
		if (!row.state().equals("ready") || row.currentRevisionId() == null) {
			throw new ApiException(ErrorCode.MATERIAL_STATE_CONFLICT);
		}
		boolean memo = row.kind().equals("memo");
		long epoch = row.memoEpoch();
		long seq = memo ? updates.latest(id, epoch) : 0;
		boolean proof = seq > 0 || epoch > 0 || body.has("expectedMemoSeq") || body.has("expectedMemoEpoch");
		checkVersion(body, "expectedVersion", "materialVersion", row.version(), memo && proof);
		if (memo && proof) {
			checkVersion(body, "expectedMemoEpoch", "memoEpoch", epoch, true);
			checkVersion(body, "expectedMemoSeq", "memoSeq", seq, true);
		}
		else if (!memo && proof) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		var note = memo ? null : materials.note(actor, id);
		return new Target(id, body.get("operation").asString(), row.title(), row.kind(), row.currentRevisionId(),
				row.version(), memo ? 0 : ((Number) note.get("version")).longValue(),
				memo ? "" : (String) note.get("markdown"), seq, epoch);
	}

	private static void checkVersion(JsonNode body, String field, String counter, long current, boolean required) {
		JsonNode value = body.get(field);
		if (value == null) {
			if (required) throw ApiException.conflict(counter, current);
			return;
		}
		if (!value.isIntegralNumber() || !value.canConvertToLong() || value.asLong() < 0) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		if (current != value.asLong()) throw ApiException.conflict(counter, current);
	}

	JsonNode context(JobQueue.Job job) {
		Target target = targetOf(job.input());
		if (target == null) {
			return null;
		}
		var row = materials.find(target.materialId(), false);
		if (row.deleted() || !job.projectId().equals(row.projectId())) {
			throw JobFailure.targetGone();
		}
		var out = json.createObjectNode().put("title", target.title()).put("operation", target.operation());
		String source = revision(target);
		if (target.memoBody()) {
			out.put("editable", source);
		}
		else {
			out.put("editable", target.note());
			out.put("source", excerpt(source));
		}
		return out;
	}

	private String revision(Target target) {
		return jdbc.sql("""
				SELECT COALESCE(markdown, extracted_text, excerpt, '') FROM material_revisions
				WHERE id = UUID_TO_BIN(?) AND material_id = UUID_TO_BIN(?)
				""").params(target.revisionId().toString(), target.materialId().toString()).query(String.class).single();
	}

	private static String excerpt(String text) {
		int length = text.codePointCount(0, text.length());
		if (length <= 24000) {
			return text;
		}
		int middle = (length - 8000) / 2;
		return text.substring(0, text.offsetByCodePoints(0, 8000)) + "\n…\n"
				+ text.substring(text.offsetByCodePoints(0, middle), text.offsetByCodePoints(0, middle + 8000))
				+ "\n…\n" + text.substring(text.offsetByCodePoints(0, length - 8000));
	}

	private Target targetOf(JsonNode snapshot) {
		return snapshot.has("target") ? json.treeToValue(snapshot.get("target"), Target.class) : null;
	}

	@Transactional
	public Map<String, Object> apply(UUID actor, UUID projectId, UUID jobId, JsonNode body) {
		access.lock(projectId);
		access.requireMember(projectId, actor);
		var job = jdbc.sql("""
				SELECT status, CAST(input_snapshot AS CHAR), CAST(result_ref AS CHAR), BIN_TO_UUID(requester_id) FROM jobs
				WHERE project_id = UUID_TO_BIN(?) AND id = UUID_TO_BIN(?) AND type = 'material_research' FOR UPDATE
				""").params(projectId.toString(), jobId.toString())
			.query((rs, n) -> new SavedJob(rs.getString(1), json.readTree(rs.getString(2)),
					rs.getString(3) == null ? null : json.readTree(rs.getString(3)), UUID.fromString(rs.getString(4))))
			.optional().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		// 조사 결과는 질문한 팀원만 자료로 추가한다
		if (!actor.equals(job.requester())) throw new ApiException(ErrorCode.FORBIDDEN);
		if (!"succeeded".equals(job.status()) || job.result() == null) {
			throw new ApiException(ErrorCode.MATERIAL_STATE_CONFLICT);
		}
		if (job.result().has("appliedMaterialId")) {
			UUID applied = UUID.fromString(job.result().get("appliedMaterialId").asString());
			// 저장한 자료가 지워졌으면 제목을 받아 새로 저장한다
			if (targetOf(job.snapshot()) != null || body == null || !body.has("title") || !materials.find(applied, false).deleted()) {
				return Map.of("material", materials.get(actor, applied));
			}
		}
		if (targetOf(job.snapshot()) != null) {
			throw new ApiException(ErrorCode.MATERIAL_STATE_CONFLICT);
		}
		requireFields(body, "title");
		if (!body.path("title").isString()) throw new ApiException(ErrorCode.VALIDATION_FAILED);
		String title = materials.title(body.path("title").asString(), true);
		UUID materialId = materials.insertMemo(actor, projectId, title, withImages(projectId, job.result()), "research");
		jdbc.sql("UPDATE jobs SET result_ref = JSON_SET(result_ref, '$.appliedMaterialId', ?) WHERE id = UUID_TO_BIN(?)")
			.params(materialId.toString(), jobId.toString()).update();
		return Map.of("material", materials.view(actor, materialId));
	}

	// 작업 완료와 같은 트랜잭션에서 적용한다. 팀원의 변경이 먼저 저장됐으면 조사 결과만 보관한다
	void publish(JobQueue.Job job, ObjectNode result) {
		Target target = targetOf(job.input());
		if (target == null) return;
		UUID id = target.materialId();
		UUID actor = job.requesterId();
		var row = materials.find(id, true);
		if (row.deleted() || !row.projectId().equals(job.projectId())
				|| row.version() != target.materialVersion() || !target.revisionId().equals(row.currentRevisionId())) {
			result.put("applicationConflict", true);
			return;
		}
		String value = result.get("markdown").asString();
		if ("append".equals(target.operation())) {
			String previous = target.memoBody() ? revision(target) : target.note();
			String block = markdown(result);
			value = previous.isBlank() ? block : previous.stripTrailing() + "\n\n" + block;
		}
		if (value.length() > (target.memoBody() ? MaterialService.MARKDOWN_MAX : MaterialService.NOTE_MAX)) {
			result.put("applicationConflict", true);
			return;
		}
		if (target.memoBody()) {
			if (row.memoEpoch() != target.memoEpoch() || updates.latest(id, target.memoEpoch()) != target.memoSeq()) {
				result.put("applicationConflict", true);
				return;
			}
			materials.patch(actor, id, new MaterialService.PatchRequest(row.version(), null, null, value, target.memoEpoch()));
			jdbc.sql("UPDATE materials SET memo_epoch = memo_epoch + 1 WHERE id = UUID_TO_BIN(?)").param(id.toString()).update();
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					signals.publish(job.projectId(), "memo.reset", Map.of("materialId", id.toString(), "epoch", target.memoEpoch() + 1));
				}
			});
		}
		else {
			long version = ((Number) materials.note(actor, id).get("version")).longValue();
			if (version != target.noteVersion()) {
				result.put("applicationConflict", true);
				return;
			}
			materials.saveNote(actor, id, new MaterialService.NoteRequest(version, value));
		}
		result.put("appliedMaterialId", id.toString());
	}

	// 대화에서 저장을 요청한 답변을 완료 트랜잭션에서 메모 자료로 만든다
	// 그대로 저장하면 앞선 작업을 잠가 추가 버튼과 같은 자료를 쓴다
	void save(JobQueue.Job job, UUID previousJobId, String title, ObjectNode result, boolean asIs) {
		if (asIs) {
			JsonNode previous = json.readTree(jdbc.sql("SELECT CAST(result_ref AS CHAR) FROM jobs WHERE id = UUID_TO_BIN(?) FOR UPDATE")
				.param(previousJobId.toString()).query(String.class).single());
			// 지워진 자료는 다시 만든다
			if (previous.has("appliedMaterialId")
					&& !materials.find(UUID.fromString(previous.get("appliedMaterialId").asString()), false).deleted()) {
				result.set("appliedMaterialId", previous.get("appliedMaterialId"));
				return;
			}
		}
		UUID id = materials.insertMemo(job.requesterId(), job.projectId(), title, withImages(job.projectId(), result), "research");
		if (asIs) {
			jdbc.sql("UPDATE jobs SET result_ref = JSON_SET(result_ref, '$.appliedMaterialId', ?) WHERE id = UUID_TO_BIN(?)")
				.params(id.toString(), previousJobId.toString()).update();
		}
		result.put("appliedMaterialId", id.toString());
	}

	private static void requireFields(JsonNode body, String... names) {
		if (body == null || !body.isObject() || !body.propertyNames().equals(Set.of(names))) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
	}

	// 새 자료로 저장할 때만 이미지를 복사해 본문 끝, 출처 목록 앞에 넣는다
	private String withImages(UUID projectId, JsonNode result) {
		return markdown(result, images.markdown(projectId, result.path("images")));
	}

	static String markdown(JsonNode result) {
		return markdown(result, "");
	}

	static String markdown(JsonNode result, String imageBlock) {
		StringBuilder text = new StringBuilder("> AI 자료 조사로 정리한 내용이에요. 출처에서 사실을 확인해 주세요.\n\n");
		text.append(result.path("markdown").asString()).append("\n\n").append(imageBlock).append("## 출처\n\n");
		int number = 0;
		for (JsonNode source : result.path("sources")) {
			String title = source.get("title").asString().replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]");
			text.append(++number).append(". [").append(title).append("](<").append(source.get("url").asString()).append(">)\n");
		}
		return text.toString();
	}
}
