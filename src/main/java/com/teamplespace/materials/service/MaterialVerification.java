package com.teamplespace.materials.service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;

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
	private static final String PROMPT_VERSION = "material-verification-v2";
	private static final int HOURLY_LIMIT = 20;
	private static final int MAX_CLAIMS = 20;
	private static final int CLAIM_MAX = 500;
	// 출처마다 판정에 보내는 글자 수. 더 긴 출처는 문장과 겹치는 구간을 골라 보낸다
	static final int EXCERPT_MAX = 4000;
	private static final int WINDOW = 400;
	private static final Pattern HEADING = Pattern.compile("^#{1,6}\\s*출처\\s*$");
	private static final Pattern SOURCE = Pattern.compile("^\\s*(\\d+)[.)]\\s+.*?(?:<(https?://[^\\s<>]+)>|(https?://[^\\s<>()]+))");
	// [n]은 그 구간의 출처 목록, 조사 수정이 만드는 [n](<URL>)은 그 주소를 출처로 쓴다
	// 편집기가 이스케이프해 저장한 \[1\]도 같은 인용으로 읽는다
	private static final Pattern CITATION = Pattern.compile("\\\\?\\[(\\d+)\\\\?\\](?:\\(<(https?://[^\\s<>]+)>\\)|(?!\\())");
	private static final Pattern SENTENCE_END = Pattern.compile("(?<=[.!?。])\\s+(?!\\\\?\\[\\d+\\\\?\\])");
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
		List<Claim> all = claims(markdown(input.materialId(), input.revisionId()));
		List<Claim> claims = all.subList(0, Math.min(MAX_CLAIMS, all.size()));
		// ponytail: 출처를 차례로 가져온다. 느리면 출처별로 병렬 수집한다
		Map<String, String> excerpts = new LinkedHashMap<>();
		List<String> partial = new ArrayList<>();
		for (Claim claim : claims) {
			String url = claim.sourceUrl();
			if (!excerpts.containsKey(url)) {
				String text = page(url);
				if (text != null && text.length() > EXCERPT_MAX) {
					partial.add(url);
				}
				excerpts.put(url, text == null ? null : passages(text,
						claims.stream().filter(c -> c.sourceUrl().equals(url)).map(Claim::text).toList(), EXCERPT_MAX));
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
		var result = json.createObjectNode().put("type", TYPE).put("revisionId", input.revisionId().toString())
			.put("totalClaims", all.size());
		var items = result.putArray("claims");
		int answered = 0;
		for (Claim claim : claims) {
			var item = items.addObject().put("text", claim.text()).put("sourceUrl", claim.sourceUrl());
			if (excerpts.get(claim.sourceUrl()) == null) {
				item.put("verdict", "unreachable").put("note", "출처를 가져오지 못했어요.");
			}
			else {
				var verdict = verdicts.get(answered++);
				if (verdict.verdict().equals("unsupported") && partial.contains(claim.sourceUrl())) {
					// 일부만 본 출처에서 근거를 못 찾은 것은 출처에 없다는 뜻이 아니다
					item.put("verdict", "inconclusive").put("note", "출처가 길어 문장과 관련된 부분만 확인했고 그 안에서는 근거를 찾지 못했어요.");
				}
				else {
					item.put("verdict", verdict.verdict()).put("note", verdict.note());
				}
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
			collect(lines, start, Math.min(heading, lines.length), sources, claims);
			start = end;
		}
		return claims;
	}

	private static void collect(String[] lines, int from, int to, Map<String, String> sources, List<Claim> claims) {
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
					}
				}
			}
		}
	}

	// 차단 규칙은 수집기가 그대로 적용한다. 가져오지 못하면 null
	private String page(String url) {
		try {
			String text = fetcher.fetch(url).text();
			return text == null || text.isBlank() ? null : text.strip();
		}
		catch (RuntimeException ex) {
			return null;
		}
	}

	// 글자 하나씩 바꿔 길이가 원문과 같다. 구간 위치를 원문에 그대로 쓴다
	private static String lower(String text) {
		char[] chars = text.toCharArray();
		for (int i = 0; i < chars.length; i++) {
			chars[i] = Character.toLowerCase(chars[i]);
		}
		return new String(chars);
	}

	// 긴 출처는 문장마다 글자쌍이 가장 많이 겹치는 구간을 돌아가며 골라 원문 순서로 잇는다
	// ponytail: 글자쌍 겹침만 본다. 판정이 자주 어긋나면 문단 단위 검색이나 임베딩으로 바꾼다
	static String passages(String text, List<String> claims, int max) {
		if (text.length() <= max) {
			return text;
		}
		String lower = lower(text);
		int step = WINDOW / 2;
		int count = (text.length() - WINDOW) / step + 2;
		List<List<Integer>> orders = new ArrayList<>();
		for (String claim : claims) {
			Set<String> pairs = pairs(lower(claim));
			int[] prefix = new int[lower.length() + 1];
			for (int i = 0; i < lower.length(); i++) {
				prefix[i + 1] = prefix[i] + (i + 1 < lower.length() && pairs.contains(lower.substring(i, i + 2)) ? 1 : 0);
			}
			int[] score = new int[count];
			for (int w = 0; w < count; w++) {
				score[w] = prefix[Math.min(w * step + WINDOW, lower.length())] - prefix[Math.min(w * step, lower.length())];
			}
			orders.add(IntStream.range(0, count).filter(w -> score[w] > 0).boxed()
				.sorted((a, b) -> score[b] != score[a] ? score[b] - score[a] : a - b).toList());
		}
		boolean[] chosen = new boolean[count];
		int used = 0;
		for (int rank = 0; used + WINDOW <= max; rank++) {
			boolean any = false;
			for (List<Integer> order : orders) {
				if (rank < order.size() && used + WINDOW <= max) {
					any = true;
					if (!chosen[order.get(rank)]) {
						chosen[order.get(rank)] = true;
						used += WINDOW;
					}
				}
			}
			if (!any) {
				break;
			}
		}
		StringBuilder out = new StringBuilder();
		int last = -1;
		for (int w = 0; w < count; w++) {
			if (!chosen[w]) {
				continue;
			}
			int from = Math.min(w * step, text.length());
			int to = Math.min(from + WINDOW, text.length());
			if (from > last) {
				out.append(out.isEmpty() ? "" : "\n(중략)\n").append(text, from, to);
			}
			else if (to > last) {
				out.append(text, last, to);
			}
			last = Math.max(last, to);
		}
		// 겹치는 곳이 없으면 앞부분을 보낸다
		return out.isEmpty() ? text.substring(0, max) : out.toString();
	}

	private static Set<String> pairs(String text) {
		Set<String> pairs = new HashSet<>();
		for (int i = 0; i + 1 < text.length(); i++) {
			if (Character.isLetterOrDigit(text.charAt(i)) && Character.isLetterOrDigit(text.charAt(i + 1))) {
				pairs.add(text.substring(i, i + 2));
			}
		}
		return pairs;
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
