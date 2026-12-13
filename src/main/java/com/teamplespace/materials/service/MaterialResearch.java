package com.teamplespace.materials.service;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.materials.infra.OpenAiResearchClient;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;
import com.teamplespace.processing.service.JobFailure;
import com.teamplespace.processing.service.JobHandler;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.workspace.service.ProjectAccess;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 조사 결과를 보관하고 기존 자료에 요청한 변경을 함께 반영한다
@Service
public class MaterialResearch implements JobHandler {

	static final String TYPE = "material_research";
	static final String THREAD = "research_thread";
	private static final String PROMPT_VERSION = "material-research-v1";
	static final int TOPIC_MAX = 200;
	static final int QUOTE_MAX = 3000;
	// 사용자 한 명이 한 시간에 요청할 수 있는 조사 수
	private static final int HOURLY_LIMIT = 20;
	// 이어 묻는 조사에 맥락으로 보내는 앞선 질문과 답변의 수와 답변 길이
	static final int TURNS_MAX = 3;
	static final int TURN_TEXT_MAX = 3000;

	record Input(String topic, String model, String promptVersion) {
	}

	private record Previous(String status, JsonNode snapshot, JsonNode result, UUID requester) {
	}

	// 조사 없이 앞선 답변을 저장하거나 다시 쓴 결과
	private record Reply(OpenAiResearchClient.Intent intent, JsonNode previous) {
	}

	private final ObjectMapper json;
	private final ProjectAccess access;
	private final JobQueue jobs;
	private final IdempotencyStore idempotency;
	private final AuthService auth;
	private final OpenAiResearchClient provider;
	private final ResearchApplications applications;
	private final ResearchImages images;
	private final JdbcClient jdbc;

	public MaterialResearch(ObjectMapper json, ProjectAccess access, JobQueue jobs, IdempotencyStore idempotency,
			AuthService auth, OpenAiResearchClient provider, ResearchApplications applications, JdbcClient jdbc,
			ResearchImages images) {
		this.images = images;
		this.applications = applications;
		this.jdbc = jdbc;
		this.json = json;
		this.access = access;
		this.jobs = jobs;
		this.idempotency = idempotency;
		this.auth = auth;
		this.provider = provider;
	}

	@Transactional
	public JsonNode create(UUID actor, UUID projectId, String keyValue, JsonNode body) {
		access.lock(projectId);
		access.requireMember(projectId, actor);
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		var key = IdempotencyStore.Key.of(actor, "POST", "/v1/projects/" + projectId + "/research-jobs", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(body));
		if (stored.isPresent()) {
			return json.readTree(stored.get().body());
		}
		if (!provider.available()) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		String topic = topic(body);
		ObjectNode quote = quote(projectId, body);
		// 인용을 뺀 나머지는 인용 없는 요청과 같은 규칙으로 본다
		JsonNode rest = body;
		if (quote != null) {
			rest = body.deepCopy();
			((ObjectNode) rest).remove("quote");
		}
		auth.rateLimit("research:" + actor, HOURLY_LIMIT, 3600);
		var snapshot = json.createObjectNode();
		snapshot.set("input", json.valueToTree(new Input(topic, provider.model(), PROMPT_VERSION)));
		if (quote != null) {
			snapshot.set("quote", quote);
		}
		UUID thread = null;
		if (rest.has("followUpJobId")) {
			if (rest.size() != 2) throw new ApiException(ErrorCode.VALIDATION_FAILED);
			var conversation = conversation(projectId, actor, rest.get("followUpJobId"));
			snapshot.set("conversation", conversation);
			thread = UUID.fromString(conversation.get("threadId").asString());
		}
		else {
			var target = applications.target(projectId, actor, rest);
			if (target != null) {
				snapshot.set("target", json.valueToTree(target));
			}
		}
		// 이어 묻는 조사는 대화의 첫 조사를 대상으로 등록해 대화별로 조회한다
		UUID jobId = thread == null ? jobs.register(projectId, actor, TYPE, "project", projectId, snapshot)
				: jobs.register(projectId, actor, TYPE, THREAD, thread, snapshot);
		var response = json.valueToTree(jobs.get(actor, jobId));
		idempotency.complete(key, true, 202, json.writeValueAsString(response), jobId);
		return response;
	}

	@Override
	public String type() {
		return TYPE;
	}

	@Override
	public Object execute(JobQueue.Job job) {
		Input input = input(job);
		requireMember(job);
		String quote = job.input().path("quote").path("text").asString("");
		quote = quote.isEmpty() ? null : quote;
		JsonNode conversation = job.input().path("conversation");
		if (conversation.isObject()) {
			JsonNode previous = jdbc.sql("""
					SELECT CAST(result_ref AS CHAR) FROM jobs
					WHERE project_id = UUID_TO_BIN(?) AND id = UUID_TO_BIN(?) AND type = ? AND result_ref IS NOT NULL
					""").params(job.projectId().toString(), conversation.path("previousJobId").asString(""), TYPE)
				.query(String.class).optional().map(text -> json.readTree(text)).orElse(null);
			var intent = previous == null ? null : provider.intent(input.model(), input.topic(), quote,
					previous.path("markdown").asString(""), previous.path("sources").size());
			if (intent != null && !"research".equals(intent.action())) {
				return new Reply(intent, previous);
			}
		}
		var context = applications.context(job);
		var result = provider.research(input.model(), input.topic(), quote, context, conversation.get("turns"));
		// 기존 자료에 반영하는 조사는 이미지를 담지 않는다
		return new OpenAiResearchClient.Result(result.markdown(), result.sources(),
				context == null ? images.verify(job.projectId(), result.images()) : List.of());
	}

	@Override
	public ObjectNode publish(JobQueue.Job job, Object output) {
		Input input = input(job);
		requireMember(job);
		var node = json.createObjectNode().put("type", TYPE).put("topic", input.topic());
		if (output instanceof Reply reply) {
			var intent = reply.intent();
			boolean asIs = intent.markdown().isEmpty();
			node.put("action", intent.action())
				.put("markdown", asIs ? reply.previous().path("markdown").asString("") : intent.markdown());
			// 다시 쓴 본문도 앞선 출처를 그대로 쓴다
			node.set("sources", reply.previous().path("sources").isArray() ? reply.previous().get("sources")
					: json.createArrayNode());
			node.set("images", reply.previous().path("images").isArray() ? reply.previous().get("images")
					: json.createArrayNode());
			if ("save".equals(intent.action())) {
				var conversation = job.input().path("conversation");
				applications.save(job, UUID.fromString(conversation.path("previousJobId").asString()),
						title(intent.title(), conversation.path("subject").asString(input.topic())), node, asIs);
			}
			return node;
		}
		var result = (OpenAiResearchClient.Result) output;
		node.put("action", "research").put("markdown", result.markdown());
		node.set("sources", json.valueToTree(result.sources()));
		node.set("images", json.valueToTree(result.images()));
		applications.publish(job, node);
		return node;
	}

	// 사용자가 말한 제목이 없으면 대화에서 가장 최근에 조사한 질문을 자료 제목 한도에 맞춰 쓴다
	private static String title(String given, String subject) {
		String title = given.replaceAll("\\s+", " ").strip();
		if (title.isEmpty()) {
			title = subject.replaceAll("\\s+", " ").strip();
		}
		if (title.length() > MaterialService.TITLE_MAX) {
			int end = MaterialService.TITLE_MAX;
			if (Character.isHighSurrogate(title.charAt(end - 1))) end--;
			title = title.substring(0, end).strip();
		}
		return title;
	}

	@Override
	public void settle(JobQueue.Job job, String status) {
		// 완료 시점에만 대상 자료를 변경한다
	}

	private Input input(JobQueue.Job job) {
		Input input = json.treeToValue(job.input().get("input"), Input.class);
		if (input == null || !PROMPT_VERSION.equals(input.promptVersion())) {
			throw new JobFailure("JOB_INPUT_STALE", "조사 방식이 바뀌었어요. 다시 요청해 주세요.", false);
		}
		return input;
	}

	private void requireMember(JobQueue.Job job) {
		try {
			access.requireMember(job.projectId(), job.requesterId());
		}
		catch (ApiException ex) {
			throw new JobFailure("JOB_RESEARCH_ACCESS_REVOKED", "프로젝트 접근 권한이 없어 조사하지 않았어요.", false);
		}
	}

	// 같은 프로젝트에서 성공한 새 조사에만 이어 묻는다. 앞선 질문과 답변은 등록할 때 고정한다
	private ObjectNode conversation(UUID projectId, UUID actor, JsonNode value) {
		UUID previous;
		try {
			previous = UUID.fromString(value.asString(""));
			if (!previous.toString().equalsIgnoreCase(value.asString())) throw new IllegalArgumentException();
		}
		catch (IllegalArgumentException ex) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "followUpJobId", "INVALID", "이어 물을 조사를 선택해 주세요.");
		}
		var row = jdbc.sql("""
				SELECT status, CAST(input_snapshot AS CHAR), CAST(result_ref AS CHAR), BIN_TO_UUID(requester_id) FROM jobs
				WHERE project_id = UUID_TO_BIN(?) AND id = UUID_TO_BIN(?) AND type = ?
				""").params(projectId.toString(), previous.toString(), TYPE)
			.query((rs, n) -> new Previous(rs.getString(1), json.readTree(rs.getString(2)),
					rs.getString(3) == null ? null : json.readTree(rs.getString(3)), UUID.fromString(rs.getString(4))))
			.optional().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		// 다른 팀원의 대화는 읽기만 한다
		if (!actor.equals(row.requester())) throw new ApiException(ErrorCode.FORBIDDEN);
		JsonNode snapshot = row.snapshot();
		JsonNode result = row.result();
		if (!"succeeded".equals(row.status()) || result == null || snapshot.has("target")) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "followUpJobId", "NOT_FOLLOWABLE",
					"완료된 새 조사에만 이어서 물을 수 있어요.");
		}
		JsonNode earlier = snapshot.path("conversation");
		var turns = json.createArrayNode();
		for (JsonNode turn : earlier.path("turns")) turns.add(turn);
		String answer = result.path("markdown").asString("");
		if (answer.codePointCount(0, answer.length()) > TURN_TEXT_MAX) {
			answer = answer.substring(0, answer.offsetByCodePoints(0, TURN_TEXT_MAX));
		}
		String topic = snapshot.path("input").path("topic").asString("");
		var turn = turns.addObject().put("topic", topic);
		if (snapshot.path("quote").isObject()) {
			turn.put("quote", snapshot.path("quote").path("text").asString(""));
		}
		turn.put("answer", answer);
		while (turns.size() > TURNS_MAX) turns.remove(0);
		// 저장이나 다시 쓰기 결과에 이어 물으면 그 전에 조사한 질문을 제목 후보로 물려받는다
		String action = result.path("action").asString("research");
		String subject = action.equals("save") || action.equals("rewrite") ? earlier.path("subject").asString(topic) : topic;
		var conversation = json.createObjectNode()
			.put("threadId", earlier.path("threadId").asString(previous.toString()))
			.put("previousJobId", previous.toString())
			.put("subject", subject);
		conversation.set("turns", turns);
		return conversation;
	}

	// 자료에서 고른 글. 이 프로젝트에서 지우지 않은 자료만 인용할 수 있고 글이 자료에 있는지는 보지 않는다
	private ObjectNode quote(UUID projectId, JsonNode body) {
		if (!body.has("quote")) {
			return null;
		}
		JsonNode value = body.get("quote");
		String text = value.path("text").isString() ? value.path("text").asString().strip() : "";
		UUID material = null;
		try {
			material = UUID.fromString(value.path("materialId").asString(""));
			if (!material.toString().equalsIgnoreCase(value.path("materialId").asString())) material = null;
		}
		catch (IllegalArgumentException ex) {
			// 아래에서 거절한다
		}
		if (!value.isObject() || value.size() != 2 || material == null || text.isEmpty()
				|| text.codePointCount(0, text.length()) > QUOTE_MAX) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "quote", "INVALID_QUOTE",
					"인용할 글을 " + QUOTE_MAX + "자 안으로 골라 주세요.");
		}
		boolean found = jdbc.sql("""
				SELECT 1 FROM materials WHERE id = UUID_TO_BIN(?) AND project_id = UUID_TO_BIN(?) AND deleted_at IS NULL
				""").params(material.toString(), projectId.toString()).query(Integer.class).optional().isPresent();
		if (!found) {
			throw new ApiException(ErrorCode.NOT_FOUND);
		}
		return json.createObjectNode().put("materialId", material.toString()).put("text", text);
	}

	private static String topic(JsonNode body) {
		if (body != null && body.isObject() && body.path("topic").isString()) {
			String topic = body.path("topic").asString().strip();
			if (!topic.isEmpty() && topic.codePointCount(0, topic.length()) <= TOPIC_MAX) {
				return topic;
			}
		}
		throw ApiException.field(ErrorCode.VALIDATION_FAILED, "topic", "INVALID_TOPIC",
				"조사할 주제를 " + TOPIC_MAX + "자 안으로 입력해 주세요.");
	}
}
