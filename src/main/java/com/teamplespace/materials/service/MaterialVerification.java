package com.teamplespace.materials.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.materials.infra.LinkFetcher;
import com.teamplespace.materials.infra.OpenAiVerificationClient;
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

// 조사 메모의 인용 문장을 출처 페이지와 대조한다. 결과는 참고용이고 팀원 확인 표시는 바꾸지 않는다
@Service
public class MaterialVerification implements JobHandler {

	static final String TYPE = "material_verification";
	private static final String PROMPT_VERSION = "material-verification-v1";
	private static final int HOURLY_LIMIT = 20;
	private static final int MAX_CLAIMS = 20;
	private static final int CLAIM_MAX = 500;
	// ponytail: 페이지 앞부분만 보낸다. 긴 문서는 문장과 겹치는 단락을 골라 보내도록 바꾼다
	private static final int EXCERPT_MAX = 4000;
	private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s*출처\\s*$");
	private static final Pattern SOURCE = Pattern.compile("^\\s*(\\d+)[.)]\\s+.*?(?:<(https?://[^\\s<>]+)>|(https?://[^\\s<>()]+))");
	// [n]은 그 구간의 출처 목록, 조사 수정이 만드는 [n](<URL>)은 그 주소를 출처로 쓴다
	private static final Pattern CITATION = Pattern.compile("\\[(\\d+)\\](?:\\(<(https?://[^\\s<>]+)>\\)|(?!\\())");
	private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?。])\\s+(?!\\[\\d+\\])");
	private static final Pattern MARKER = Pattern.compile("^\\s*(?:[-*+>]|\\d+[.)]|#{1,6})\\s+");

	record Input(UUID materialId, UUID revisionId, String model, String promptVersion) {
	}

	record Claim(String text, String sourceUrl) {
	}

	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final ProjectAccess access;
	private final MaterialService materials;
	private final JobQueue jobs;
	private final IdempotencyStore idempotency;
	private final AuthService auth;
	private final LinkFetcher fetcher;
	private final OpenAiVerificationClient provider;

	public MaterialVerification(JdbcClient jdbc, ObjectMapper json, ProjectAccess access, MaterialService materials,
			JobQueue jobs, IdempotencyStore idempotency, AuthService auth, LinkFetcher fetcher,
			OpenAiVerificationClient provider) {
		this.jdbc = jdbc;
		this.json = json;
		this.access = access;
		this.materials = materials;
		this.jobs = jobs;
		this.idempotency = idempotency;
		this.auth = auth;
		this.fetcher = fetcher;
		this.provider = provider;
	}

	@Transactional
	public JsonNode create(UUID actor, UUID materialId, String keyValue, JsonNode body) {
		MaterialService.Row row = materials.writable(actor, materialId);
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		var key = IdempotencyStore.Key.of(actor, "POST", "/v1/materials/" + materialId + "/verification-jobs", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(body));
		if (stored.isPresent()) {
			return json.readTree(stored.get().body());
		}
		if (!provider.available()) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		UUID revisionId = expectedRevision(body);
		materials.requireResearchMemo(row);
		if (!Objects.equals(row.currentRevisionId(), revisionId)) {
			throw new ApiException(ErrorCode.MATERIAL_STATE_CONFLICT);
		}
		if (claims(markdown(row.id(), revisionId)).isEmpty()) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "expectedRevisionId", "NO_CITATIONS",
					"본문에 출처 목록과 인용이 있어야 대조할 수 있어요.");
		}
		auth.rateLimit("verification:" + actor, HOURLY_LIMIT, 3600);
		var snapshot = json.createObjectNode();
		snapshot.set("input", json.valueToTree(new Input(materialId, revisionId, provider.model(), PROMPT_VERSION)));
		UUID jobId = jobs.register(row.projectId(), actor, TYPE, "material", materialId, snapshot);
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
		current(job, input);
		// 요청한 개정을 대조한다. 그 사이 본문이 바뀌었는지는 결과의 revisionId로 판단한다
		List<Claim> claims = claims(markdown(input.materialId(), input.revisionId()));
		// ponytail: 출처를 차례로 가져온다. 느리면 출처별로 병렬 수집한다
		Map<String, String> excerpts = new LinkedHashMap<>();
		for (Claim claim : claims) {
			if (!excerpts.containsKey(claim.sourceUrl())) {
				excerpts.put(claim.sourceUrl(), excerpt(claim.sourceUrl()));
			}
		}
		List<String> reachable = excerpts.entrySet().stream().filter(e -> e.getValue() != null).map(Map.Entry::getKey).toList();
		List<OpenAiVerificationClient.Claim> asked = new ArrayList<>();
		for (Claim claim : claims) {
			int source = reachable.indexOf(claim.sourceUrl());
			if (source >= 0) {
				asked.add(new OpenAiVerificationClient.Claim(claim.text(), source));
			}
		}
		var verdicts = asked.isEmpty() ? List.<OpenAiVerificationClient.Verdict>of()
				: provider.verify(input.model(), asked, reachable.stream().map(excerpts::get).toList());
		var result = json.createObjectNode().put("type", TYPE).put("revisionId", input.revisionId().toString());
		var items = result.putArray("claims");
		int answered = 0;
		for (Claim claim : claims) {
			var item = items.addObject().put("text", claim.text()).put("sourceUrl", claim.sourceUrl());
			if (excerpts.get(claim.sourceUrl()) == null) {
				item.put("verdict", "unreachable").put("note", "출처를 가져오지 못했어요.");
			}
			else {
				var verdict = verdicts.get(answered++);
				item.put("verdict", verdict.verdict()).put("note", verdict.note());
			}
		}
		return result;
	}

	@Override
	public ObjectNode publish(JobQueue.Job job, Object output) {
		current(job, input(job));
		return (ObjectNode) output;
	}

	@Override
	public void settle(JobQueue.Job job, String status) {
		// 대조가 실패해도 자료와 확인 표시는 그대로 둔다
	}

	// 조사를 이어 붙인 메모는 구간마다 출처 목록이 있다. 구간의 문장은 바로 뒤 출처 목록과 짝짓는다
	static List<Claim> claims(String markdown) {
		String[] lines = markdown == null ? new String[0] : markdown.split("\n");
		List<Claim> claims = new ArrayList<>();
		int start = 0;
		while (start < lines.length) {
			int heading = start;
			while (heading < lines.length && !HEADING.matcher(lines[heading].strip()).matches()) {
				heading++;
			}
			Map<String, String> sources = new LinkedHashMap<>();
			int end = heading + 1;
			for (; end < lines.length; end++) {
				Matcher source = SOURCE.matcher(lines[end]);
				if (source.find()) {
					sources.putIfAbsent(source.group(1), source.group(2) != null ? source.group(2) : source.group(3));
				}
				else if (!lines[end].isBlank()) {
					break;
				}
			}
			if (collect(lines, start, Math.min(heading, lines.length), sources, claims)) {
				return claims;
			}
			start = end;
		}
		return claims;
	}

	// 가득 차면 true
	private static boolean collect(String[] lines, int from, int to, Map<String, String> sources, List<Claim> claims) {
		for (int i = from; i < to; i++) {
			for (String sentence : SENTENCE_END.split(MARKER.matcher(lines[i]).replaceFirst(""))) {
				String text = CITATION.matcher(sentence).replaceAll("").replaceAll("\\s+", " ").strip();
				if (text.codePointCount(0, text.length()) > CLAIM_MAX) {
					text = text.substring(0, text.offsetByCodePoints(0, CLAIM_MAX));
				}
				Matcher citation = CITATION.matcher(sentence);
				List<String> seen = new ArrayList<>();
				while (citation.find() && !text.isEmpty()) {
					String url = citation.group(2) != null ? citation.group(2) : sources.get(citation.group(1));
					if (url != null && !seen.contains(url)) {
						seen.add(url);
						claims.add(new Claim(text, url));
						if (claims.size() == MAX_CLAIMS) {
							return true;
						}
					}
				}
			}
		}
		return false;
	}

	// 차단 규칙은 수집기가 그대로 적용한다. 가져오지 못하면 null
	private String excerpt(String url) {
		try {
			String text = fetcher.fetch(url).text();
			if (text == null || text.isBlank()) {
				return null;
			}
			text = text.strip();
			return text.length() > EXCERPT_MAX ? text.substring(0, EXCERPT_MAX) : text;
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	private String markdown(UUID materialId, UUID revisionId) {
		return jdbc.sql("SELECT markdown FROM material_revisions WHERE id = UUID_TO_BIN(?) AND material_id = UUID_TO_BIN(?)")
			.params(revisionId.toString(), materialId.toString())
			.query(String.class)
			.optional()
			.orElse(null);
	}

	private Input input(JobQueue.Job job) {
		Input input = json.treeToValue(job.input().get("input"), Input.class);
		if (input == null || !PROMPT_VERSION.equals(input.promptVersion())) {
			throw JobFailure.targetGone();
		}
		return input;
	}

	private MaterialService.Row current(JobQueue.Job job, Input input) {
		try {
			access.requireMember(job.projectId(), job.requesterId());
		}
		catch (ApiException ex) {
			throw new JobFailure("JOB_VERIFICATION_ACCESS_REVOKED", "프로젝트 접근 권한이 없어 대조하지 않았어요.", false);
		}
		MaterialService.Row row = materials.find(input.materialId(), false);
		if (row.deleted() || !row.projectId().equals(job.projectId())) {
			throw JobFailure.targetGone();
		}
		return row;
	}

	private static UUID expectedRevision(JsonNode body) {
		if (body != null && body.isObject() && body.size() == 1 && body.path("expectedRevisionId").isString()) {
			String value = body.path("expectedRevisionId").asString();
			try {
				UUID id = UUID.fromString(value);
				if (id.toString().equalsIgnoreCase(value)) {
					return id;
				}
			}
			catch (IllegalArgumentException ignored) {
				// 잘못된 개정 식별자는 같은 입력 오류로 응답한다
			}
		}
		throw ApiException.field(ErrorCode.VALIDATION_FAILED, "expectedRevisionId", "INVALID_REVISION",
				"대조할 본문 개정을 확인해 주세요.");
	}
}
