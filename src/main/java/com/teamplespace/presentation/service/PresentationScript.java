package com.teamplespace.presentation.service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;
import com.teamplespace.presentation.infra.OpenAiScriptClient;
import com.teamplespace.processing.service.JobFailure;
import com.teamplespace.processing.service.JobHandler;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.workspace.service.ProjectAccess;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 발표 전체의 키워드 대본을 한 번에 만든다. 성공한 결과만 슬라이드별로 덮어쓰고 실패하면 이전 대본을 그대로 둔다
@Service
public class PresentationScript implements JobHandler {

	static final String TYPE = "presentation_script";
	private static final int SCHEMA_VERSION = 1;
	private static final String PROMPT_VERSION = "presentation-script-v1";
	private static final int HOURLY_LIMIT = 10;

	record Source(UUID slideId, List<String> texts) {
	}

	record Input(int schemaVersion, UUID presentationId, long generation, String model, String promptVersion,
			List<Source> slides) {
	}

	record Written(UUID slideId, List<String> keywords, String transition, List<String> texts) {
	}

	private record Presentation(UUID projectId, long generation) {
	}

	private record Saved(long generation, JsonNode keywords, String transition, byte[] hash) {
	}

	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final ProjectAccess access;
	private final JobQueue jobs;
	private final IdempotencyStore idempotency;
	private final AuthService auth;
	private final OpenAiScriptClient provider;

	public PresentationScript(JdbcClient jdbc, ObjectMapper json, ProjectAccess access, JobQueue jobs,
			IdempotencyStore idempotency, AuthService auth, OpenAiScriptClient provider) {
		this.jdbc = jdbc;
		this.json = json;
		this.access = access;
		this.jobs = jobs;
		this.idempotency = idempotency;
		this.auth = auth;
		this.provider = provider;
	}

	// 진행 중인 대본 작업이 있으면 새로 만들지 않고 그 작업을 돌려준다
	@Transactional
	public JsonNode create(UUID actor, UUID presentationId, String keyValue) {
		Presentation presentation = presentation(presentationId);
		access.lock(presentation.projectId());
		access.requireMember(presentation.projectId(), actor);
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		var key = IdempotencyStore.Key.of(actor, "POST", "/v1/presentations/" + presentationId + "/script-jobs", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(json.createObjectNode()));
		if (stored.isPresent()) {
			return json.readTree(stored.get().body());
		}
		if (!provider.available()) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		UUID jobId = jdbc.sql("""
				SELECT BIN_TO_UUID(id) FROM jobs WHERE target_type = 'presentation' AND target_id = UUID_TO_BIN(?)
				  AND type = ? AND status IN ('queued', 'running') LIMIT 1
				""").params(presentationId.toString(), TYPE).query(String.class).optional().map(UUID::fromString)
			.orElse(null);
		if (jobId == null) {
			auth.rateLimit("script:" + actor, HOURLY_LIMIT, 3600);
			// 프로젝트 잠금 안에서 읽으므로 세대가 바뀌지 않는다
			long generation = presentation(presentationId).generation();
			var input = new Input(SCHEMA_VERSION, presentationId, generation, provider.model(), PROMPT_VERSION,
					sources(presentationId, generation));
			var snapshot = json.createObjectNode();
			snapshot.set("input", json.valueToTree(input));
			jobId = jobs.register(presentation.projectId(), actor, TYPE, "presentation", presentationId, snapshot);
		}
		JsonNode response = json.valueToTree(jobs.get(actor, jobId));
		idempotency.complete(key, true, 202, json.writeValueAsString(response), jobId);
		return response;
	}

	// 지금 슬라이드 순서대로 모두 담는다. 만든 뒤 글이 바뀌었거나 대본이 없는 슬라이드는 stale이다
	@Transactional(readOnly = true)
	public ObjectNode read(UUID actor, UUID presentationId) {
		Presentation presentation = presentation(presentationId);
		access.requireMember(presentation.projectId(), actor);
		Map<UUID, Saved> saved = new HashMap<>();
		jdbc.sql("""
				SELECT BIN_TO_UUID(slide_id) AS slide_id, generation, CAST(keywords AS CHAR) AS keywords,
				       transition_text, content_hash
				FROM slide_scripts WHERE presentation_id = UUID_TO_BIN(?)
				""").param(presentationId.toString()).query(rs -> {
			saved.put(UUID.fromString(rs.getString("slide_id")), new Saved(rs.getLong("generation"),
					json.readTree(rs.getString("keywords")), rs.getString("transition_text"), rs.getBytes("content_hash")));
		});
		var result = json.createObjectNode();
		saved.values().stream().mapToLong(Saved::generation).max()
			.ifPresentOrElse(value -> result.put("generation", value), () -> result.putNull("generation"));
		var slides = result.putArray("slides");
		for (Source source : sources(presentationId, presentation.generation())) {
			Saved script = saved.get(source.slideId());
			var slide = slides.addObject().put("slideId", source.slideId().toString());
			if (script == null) {
				slide.putArray("keywords");
				slide.putNull("transition");
				slide.put("stale", true);
				continue;
			}
			slide.set("keywords", script.keywords());
			slide.put("transition", script.transition());
			slide.put("stale", !Arrays.equals(script.hash(), hash(source.texts())));
		}
		var job = jobs.latest(TYPE, "presentation", presentationId);
		result.set("job", job == null ? json.nullNode() : json.valueToTree(job));
		return result;
	}

	@Override
	public String type() {
		return TYPE;
	}

	@Override
	public Object execute(JobQueue.Job job) {
		Input input = input(job);
		requireAccess(job);
		// 글이 없는 슬라이드는 묻지 않고 빈 대본으로 남긴다
		List<Source> filled = input.slides().stream().filter(source -> !source.texts().isEmpty()).toList();
		List<OpenAiScriptClient.Slide> answers = filled.isEmpty() ? List.of()
				: provider.write(input.model(), filled.stream().map(Source::texts).toList());
		List<Written> written = new ArrayList<>();
		int next = 0;
		for (Source source : input.slides()) {
			if (source.texts().isEmpty()) {
				written.add(new Written(source.slideId(), List.of(), null, source.texts()));
				continue;
			}
			var answer = answers.get(next++);
			written.add(new Written(source.slideId(), answer.keywords(), answer.transition(), source.texts()));
		}
		return written;
	}

	@Override
	@SuppressWarnings("unchecked")
	public ObjectNode publish(JobQueue.Job job, Object output) {
		Input input = input(job);
		requireAccess(job);
		Long current = jdbc.sql("SELECT generation FROM presentations WHERE id = UUID_TO_BIN(?) AND state = 'ready'")
			.param(input.presentationId().toString()).query(Long.class).optional().orElse(null);
		if (current == null || current != input.generation()) {
			throw new JobFailure("JOB_INPUT_STALE", "요청 뒤에 발표 자료가 다시 만들어져 대본을 저장하지 않았어요.", false);
		}
		// 그 사이 지운 슬라이드는 건너뛴다
		for (Written slide : (List<Written>) output) {
			jdbc.sql("""
					INSERT INTO slide_scripts (slide_id, project_id, presentation_id, generation, keywords, transition_text,
					                           content_hash, job_id)
					SELECT id, project_id, presentation_id, ?, CAST(? AS JSON), ?, ?, UUID_TO_BIN(?)
					FROM slides WHERE id = UUID_TO_BIN(?) AND presentation_id = UUID_TO_BIN(?) AND deleted_at IS NULL
					ON DUPLICATE KEY UPDATE generation = VALUES(generation), keywords = VALUES(keywords),
					  transition_text = VALUES(transition_text), content_hash = VALUES(content_hash), job_id = VALUES(job_id)
					""")
				.params(input.generation(), json.writeValueAsString(slide.keywords()), slide.transition(),
						hash(slide.texts()), job.id().toString(), slide.slideId().toString(),
						input.presentationId().toString())
				.update();
		}
		return json.createObjectNode().put("type", TYPE).put("presentationId", input.presentationId().toString())
			.put("generation", input.generation());
	}

	@Override
	public void settle(JobQueue.Job job, String status) {
		// 이전 대본을 그대로 두므로 정리할 것이 없다
	}

	private Presentation presentation(UUID presentationId) {
		return jdbc.sql("""
				SELECT BIN_TO_UUID(project_id) AS project_id, generation FROM presentations
				WHERE id = UUID_TO_BIN(?) AND state = 'ready'
				""").param(presentationId.toString())
			.query((rs, n) -> new Presentation(UUID.fromString(rs.getString("project_id")), rs.getLong("generation")))
			.optional()
			.orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	// 슬라이드 순서대로 글상자의 글을 쌓는 순서로 모은다
	private List<Source> sources(UUID presentationId, long generation) {
		Map<UUID, List<String>> slides = new LinkedHashMap<>();
		jdbc.sql("""
				SELECT BIN_TO_UUID(s.id) AS slide_id, JSON_UNQUOTE(JSON_EXTRACT(e.content, '$.text')) AS text
				FROM slides s
				LEFT JOIN slide_elements e ON e.slide_id = s.id AND e.type = 'text' AND e.deleted_at IS NULL
				WHERE s.presentation_id = UUID_TO_BIN(?) AND s.generation = ? AND s.deleted_at IS NULL
				ORDER BY s.position, e.z_order, e.id
				""").params(presentationId.toString(), generation).query(rs -> {
			List<String> texts = slides.computeIfAbsent(UUID.fromString(rs.getString("slide_id")), id -> new ArrayList<>());
			String text = rs.getString("text");
			if (text != null && !text.isBlank()) {
				texts.add(text);
			}
		});
		return slides.entrySet().stream().map(entry -> new Source(entry.getKey(), entry.getValue())).toList();
	}

	private byte[] hash(List<String> texts) {
		return CanonicalJson.sha256(json.valueToTree(texts));
	}

	private Input input(JobQueue.Job job) {
		Input result = json.treeToValue(job.input().get("input"), Input.class);
		if (result.schemaVersion() != SCHEMA_VERSION || !PROMPT_VERSION.equals(result.promptVersion())) {
			throw new JobFailure("JOB_INPUT_STALE", "요청 뒤에 입력이 바뀌어 대본을 만들지 않았어요.", false);
		}
		return result;
	}

	private void requireAccess(JobQueue.Job job) {
		try {
			access.requireMember(job.projectId(), job.requesterId());
		}
		catch (ApiException ex) {
			throw new JobFailure("JOB_SCRIPT_ACCESS_REVOKED", "프로젝트 접근 권한이 없어 대본을 만들지 않았어요.", false);
		}
	}

}
