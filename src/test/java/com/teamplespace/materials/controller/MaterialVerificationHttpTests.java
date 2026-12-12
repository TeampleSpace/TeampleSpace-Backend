package com.teamplespace.materials.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.materials.infra.LinkFetcher;
import com.teamplespace.materials.infra.OpenAiVerificationClient;
import com.teamplespace.processing.service.JobFailure;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class MaterialVerificationHttpTests extends HttpIntegrationSupport {

	private static final ObjectMapper PROVIDER_JSON = new ObjectMapper();
	private static final AtomicInteger calls = new AtomicInteger();
	private static final AtomicInteger secretHits = new AtomicInteger();
	private static final AtomicReference<JsonNode> providerInput = new AtomicReference<>();
	// 켜면 발췌에 문장이 그대로 있을 때만 뒷받침된다고 답한다
	private static final java.util.concurrent.atomic.AtomicBoolean byExcerpt = new java.util.concurrent.atomic.AtomicBoolean();
	private static final HttpServer provider = startProvider();

	@Autowired
	private JobQueue jobs;

	@MockitoSpyBean
	private LinkFetcher fetcher;

	@MockitoSpyBean
	private OpenAiVerificationClient verificationAi;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.materials.verification.enabled", () -> true);
		properties.add("teamplespace.materials.verification.key", () -> "local-verification-test");
		properties.add("teamplespace.materials.verification.model", () -> "verification-test-model");
		properties.add("teamplespace.materials.verification.endpoint",
				() -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/responses");
	}

	@BeforeEach
	void reset() {
		calls.set(0);
		secretHits.set(0);
		providerInput.set(null);
		byExcerpt.set(false);
	}

	@Test
	void longSourcesUseRelevantPassagesAndResultTellsWhatWasLeftOut() throws Exception {
		Browser owner = signup("긴 출처 소유자");
		String project = createProject(owner, "긴 출처 대조");
		// 앞부분은 메뉴와 머리말이고 근거는 맨 뒤에 있다
		String front = "메뉴 홈 소식 로그인 ".repeat(400);
		doReturn(new LinkFetcher.Page("https://example.com/long", "긴 기사", front + "\n\n근거 문장은 맨 뒤에 있다"))
			.when(fetcher).fetch("https://example.com/long");
		doReturn(new LinkFetcher.Page("https://example.com/other", "다른 긴 기사", front + "\n\n관련 없는 마무리"))
			.when(fetcher).fetch("https://example.com/other");
		doReturn(new LinkFetcher.Page("https://example.com/short", "짧은 글", "짧은 글의 본문"))
			.when(fetcher).fetch("https://example.com/short");
		byExcerpt.set(true);
		StringBuilder markdown = new StringBuilder("- 근거 문장은 맨 뒤에 있다[1]\n- 긴 글 어디에도 없는 문장이다[2]\n");
		for (int i = 1; i <= 23; i++) {
			markdown.append("- 짧은 글에 없는 사실 ").append(i).append("이다[3]\n");
		}
		markdown.append("\n## 출처\n\n1. [긴 기사](<https://example.com/long>)\n2. [다른 긴 기사](<https://example.com/other>)\n")
			.append("3. [짧은 글](<https://example.com/short>)\n");
		JsonNode material = researchMemo(owner, project, markdown.toString());
		String id = material.path("id").asString();
		JsonNode queued = owner.request("POST", "/materials/" + id + "/verification-jobs",
				Map.of("expectedRevisionId", material.path("currentRevision").path("id").asString()), 202,
				UUID.randomUUID().toString());
		jobs.run(claim(queued));

		JsonNode excerpt = providerInput.get().path("sources").get(0).path("excerpt");
		assertThat(excerpt.asString()).contains("근거 문장은 맨 뒤에 있다").hasSizeLessThan(front.length());
		JsonNode result = owner.get("/jobs/" + queued.path("id").asString()).path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialVerificationResult",
				json.writeValueAsString(result))).isEmpty();
		JsonNode claims = result.path("claims");
		// 뒷부분의 근거를 찾아 판정하고, 일부만 본 긴 출처에서 근거를 못 찾으면 없다고 단정하지 않는다
		assertThat(claims.get(0).path("verdict").asString()).isEqualTo("supported");
		assertThat(claims.get(1).path("verdict").asString()).isEqualTo("inconclusive");
		assertThat(claims.get(2).path("verdict").asString()).isEqualTo("unsupported");
		// 20개를 넘는 인용은 대조하지 않았음을 알린다
		assertThat(claims).hasSize(20);
		assertThat(result.path("totalClaims").asInt()).isEqualTo(25);
	}

	@AfterAll
	static void stopProvider() {
		provider.stop(0);
	}

	@Test
	void crossCheckJudgesReachableSourcesAndNeverRequestsInternalAddresses() throws Exception {
		Browser owner = signup("대조 소유자");
		Browser member = signup("대조 팀원");
		Browser outsider = signup("대조 외부인");
		String project = createProject(owner, "출처 대조");
		join(owner, member, project);
		assertThat(owner.get("/capabilities").path("featureFlags").path("materialVerification").asBoolean()).isTrue();
		doReturn(new LinkFetcher.Page("https://example.com/survey", "설문", "대학생 70퍼센트가 과제에 AI를 쓴다"))
			.when(fetcher).fetch("https://example.com/survey");
		doReturn(new LinkFetcher.Page("https://example.org/guide", "가이드", "가이드 페이지"))
			.when(fetcher).fetch("https://example.org/guide");
		doThrow(new JobFailure("LINK_FETCH_FAILED", "가져오지 못했어요.", false))
			.when(fetcher).fetch("https://example.net/missing");

		String secret = "http://127.0.0.1:" + provider.getAddress().getPort() + "/secret";
		String markdown = """
				> AI 자료 조사로 정리한 내용이에요. 출처에서 사실을 확인해 주세요.

				## 현황
				- 대학생 다수가 과제에 AI를 쓴다[1]. 가이드를 둔 대학이 늘었다[2].
				- 내부 문서에 적혀 있다[3]
				- 메타데이터[4], 로컬 이름[5], 루프백[6], Teredo[7]
				- 사라진 페이지[8]
				- 출처가 없는 번호[9]

				## 출처

				1. [설문](<https://example.com/survey>)
				2. [가이드](<https://example.org/guide>)
				3. [내부](<%s>)
				4. [메타](<http://169.254.169.254/latest/meta-data/>)
				5. [로컬](<http://localhost/admin>)
				6. [루프백](<http://[::1]/x>)
				7. [Teredo](<http://[2001:0:4136:e378:8000:63bf:3fff:fdd2]/>)
				8. [없음](<https://example.net/missing>)
				""".formatted(secret);
		JsonNode material = researchMemo(member, project, markdown);
		String id = material.path("id").asString();
		String revision = material.path("currentRevision").path("id").asString();
		String path = "/materials/" + id + "/verification-jobs";
		var input = Map.of("expectedRevisionId", revision);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialVerificationJobRequest",
				json.writeValueAsString(input))).isEmpty();

		outsider.request("POST", path, input, 404, UUID.randomUUID().toString());
		assertThat(member.request("POST", path, input, 400).path("error").path("code").asString())
			.isEqualTo("IDEMPOTENCY_KEY_REQUIRED");
		String key = UUID.randomUUID().toString();
		JsonNode queued = member.request("POST", path, input, 202, key);
		assertThat(queued.path("type").asString()).isEqualTo("material_verification");
		assertThat(queued.path("targetType").asString()).isEqualTo("material");
		assertThat(queued.path("targetId").asString()).isEqualTo(id);
		assertThat(member.request("POST", path, input, 202, key)).isEqualTo(queued);
		// 자료 상세의 job은 분석 작업만 보여 준다
		assertThat(member.get("/materials/" + id).path("job").isNull()).isTrue();

		jobs.run(claim(queued));
		assertThat(secretHits.get()).isZero();
		assertThat(calls.get()).isEqualTo(1);
		JsonNode sent = providerInput.get();
		assertThat(sent.path("sources")).hasSize(2);
		assertThat(sent.path("claims")).hasSize(2);
		assertThat(sent.toString()).doesNotContain("secret");

		JsonNode done = member.get("/jobs/" + queued.path("id").asString());
		assertThat(done.path("status").asString()).isEqualTo("succeeded");
		JsonNode result = done.path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialVerificationResult",
				json.writeValueAsString(result))).isEmpty();
		assertThat(result.path("type").asString()).isEqualTo("material_verification");
		assertThat(result.path("revisionId").asString()).isEqualTo(revision);
		JsonNode claims = result.path("claims");
		assertThat(claims).hasSize(8);
		assertThat(claims.get(0).path("text").asString()).isEqualTo("대학생 다수가 과제에 AI를 쓴다.");
		assertThat(claims.get(0).path("sourceUrl").asString()).isEqualTo("https://example.com/survey");
		assertThat(claims.get(0).path("verdict").asString()).isEqualTo("supported");
		assertThat(claims.get(0).path("note").asString()).isNotBlank();
		assertThat(claims.get(1).path("verdict").asString()).isEqualTo("unsupported");
		for (int i = 2; i < 8; i++) {
			assertThat(claims.get(i).path("verdict").asString()).as(claims.get(i).path("sourceUrl").asString())
				.isEqualTo("unreachable");
		}
		assertThat(claims.get(2).path("sourceUrl").asString()).isEqualTo(secret);

		// 프론트는 작업 목록에서 최신 결과를 읽는다
		String list = "/projects/" + project + "/jobs?targetType=material&targetId=" + id;
		assertThat(owner.get(list).path("items").get(0).path("id").asString()).isEqualTo(queued.path("id").asString());
		assertThat(owner.get(list + "&type=material_verification").path("items")).hasSize(1);
		// 대조 결과는 확인 표시를 바꾸지 않는다
		assertThat(member.get("/materials/" + id).path("verification").path("status").asString())
			.isEqualTo("unverified");
	}

	@Test
	void memberMarksTheCurrentRevisionAndEditingClearsIt() throws Exception {
		Browser owner = signup("확인 소유자");
		Browser member = signup("확인 팀원");
		Browser outsider = signup("확인 외부인");
		String project = createProject(owner, "팀원 확인");
		join(owner, member, project);

		JsonNode direct = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "직접 메모", "markdown", "본문"), 201).path("material");
		assertThat(direct.path("verification").isNull()).isTrue();
		String directPath = "/materials/" + direct.path("id").asString();
		assertThat(owner.request("PUT", directPath + "/verification", Map.of("expectedVersion", 1, "verified", true), 409)
			.path("error").path("code").asString()).isEqualTo("MATERIAL_STATE_CONFLICT");
		assertThat(owner.post(directPath + "/verification-jobs",
				Map.of("expectedRevisionId", direct.path("currentRevision").path("id").asString()), 409)
			.path("error").path("code").asString()).isEqualTo("MATERIAL_STATE_CONFLICT");

		JsonNode material = researchMemo(owner, project, "- 사실이다[1]\n\n## 출처\n\n1. [출처](<https://example.com/a>)\n");
		String id = material.path("id").asString();
		String path = "/materials/" + id + "/verification";
		assertThat(material.path("verification").path("status").asString()).isEqualTo("unverified");
		assertThat(material.path("verification").path("verifiedBy").isNull()).isTrue();
		long version = material.path("version").asLong();

		var mark = Map.of("expectedVersion", version, "verified", true);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialVerificationRequest",
				json.writeValueAsString(mark))).isEmpty();
		outsider.request("PUT", path, mark, 404);
		assertThat(member.request("PUT", path, Map.of("expectedVersion", version + 1, "verified", true), 409)
			.path("error").path("code").asString()).isEqualTo("VERSION_CONFLICT");
		member.request("PUT", path, Map.of("expectedVersion", version), 422);

		JsonNode marked = member.request("PUT", path, mark, 200).path("material");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/Material", json.writeValueAsString(marked))).isEmpty();
		assertThat(marked.path("version").asLong()).isEqualTo(version + 1);
		JsonNode verification = marked.path("verification");
		assertThat(verification.path("status").asString()).isEqualTo("verified");
		assertThat(verification.path("verifiedBy").path("userId").asString()).isEqualTo(member.userId);
		assertThat(verification.path("verifiedBy").path("name").asString()).isEqualTo("확인 팀원");
		assertThat(verification.path("verifiedAt").isString()).isTrue();
		// 다시 들어와도 상세와 목록에 남는다
		assertThat(owner.get("/materials/" + id).path("verification")).isEqualTo(verification);
		JsonNode listed = owner.get("/projects/" + project + "/materials").path("items");
		for (JsonNode item : listed) {
			if (item.path("id").asString().equals(id)) {
				assertThat(item.path("verification")).isEqualTo(verification);
			}
		}

		JsonNode unmarked = owner.request("PUT", path, Map.of("expectedVersion", version + 1, "verified", false), 200)
			.path("material");
		assertThat(unmarked.path("verification").path("status").asString()).isEqualTo("unverified");
		assertThat(unmarked.path("verification").path("verifiedAt").isNull()).isTrue();
		member.request("PUT", path, Map.of("expectedVersion", version + 2, "verified", true), 200);

		// 본문을 고치면 확인 전으로 돌아가고 이전 개정으로는 대조할 수 없다
		JsonNode edited = owner.request("PATCH", "/materials/" + id,
				Map.of("expectedVersion", version + 3, "markdown", "- 바뀐 사실이다[1]\n\n## 출처\n\n1. [출처](<https://example.com/a>)\n"),
				200);
		assertThat(edited.path("verification").path("status").asString()).isEqualTo("unverified");
		assertThat(edited.path("verification").path("verifiedBy").isNull()).isTrue();
		assertThat(member.post(path + "-jobs", Map.of("expectedRevisionId", material.path("currentRevision").path("id").asString()), 409)
			.path("error").path("code").asString()).isEqualTo("MATERIAL_STATE_CONFLICT");

		// 출처가 없는 본문은 작업을 만들지 않는다
		JsonNode bare = researchMemo(owner, project, "출처 없이 적은 조사 메모");
		String barePath = "/materials/" + bare.path("id").asString() + "/verification-jobs";
		assertThat(member.post(barePath, Map.of("expectedRevisionId", bare.path("currentRevision").path("id").asString()), 422)
			.path("error").path("code").asString()).isEqualTo("VALIDATION_FAILED");
		assertThat(owner.get("/projects/" + project + "/jobs?targetType=material&targetId=" + bare.path("id").asString())
			.path("items")).isEmpty();

		// 대조가 꺼져 있어도 확인 표시는 동작한다
		doReturn(false).when(verificationAi).available();
		assertThat(owner.get("/capabilities").path("featureFlags").path("materialVerification").asBoolean()).isFalse();
		assertThat(member.post(path + "-jobs", Map.of("expectedRevisionId", edited.path("currentRevision").path("id").asString()), 503)
			.path("error").path("code").asString()).isEqualTo("SERVICE_UNAVAILABLE");
		member.request("PUT", path, Map.of("expectedVersion", edited.path("version").asLong(), "verified", true), 200);
		assertThat(calls.get()).isZero();
	}

	private JsonNode researchMemo(Browser browser, String project, String markdown) throws Exception {
		return browser.post("/projects/" + project + "/materials/memo",
				Map.of("title", "조사 메모", "markdown", markdown, "createdFrom", "research"), 201).path("material");
	}

	private JobQueue.Claim claim(JsonNode job) {
		jdbc.sql("UPDATE jobs SET priority = 1 WHERE id = UUID_TO_BIN(?)")
			.param(job.path("id").asString()).update();
		var claim = jobs.claim("verification-test").orElseThrow();
		assertThat(claim.job().id().toString()).isEqualTo(job.path("id").asString());
		return claim;
	}

	private static HttpServer startProvider() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/responses", MaterialVerificationHttpTests::reply);
			// 내부 주소 요청이 나가면 여기서 센다
			server.createContext("/secret", http -> {
				secretHits.incrementAndGet();
				try (http) {
					http.sendResponseHeaders(200, -1);
				}
			});
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	// 첫 출처의 문장은 뒷받침되고 나머지는 아니라고 답한다
	private static void reply(HttpExchange http) throws IOException {
		try (http) {
			calls.incrementAndGet();
			JsonNode request = PROVIDER_JSON.readTree(http.getRequestBody());
			JsonNode input = PROVIDER_JSON.readTree(request.path("input").asString());
			providerInput.set(input);
			var output = PROVIDER_JSON.createObjectNode();
			var verdicts = output.putArray("verdicts");
			for (JsonNode claim : input.path("claims")) {
				String excerpt = input.path("sources").get(claim.path("source").asInt()).path("excerpt").asString();
				boolean supported = byExcerpt.get() ? excerpt.contains(claim.path("text").asString().replaceAll("[.]$", ""))
						: claim.path("source").asInt() == 0;
				verdicts.addObject().put("index", claim.path("index").asInt())
					.put("verdict", supported ? "supported" : "unsupported")
					.put("note", "발췌와 비교한 근거");
			}
			var response = PROVIDER_JSON.createObjectNode().put("status", "completed");
			response.putArray("output").addObject().put("type", "message").putArray("content").addObject()
				.put("type", "output_text").put("text", PROVIDER_JSON.writeValueAsString(output));
			byte[] encoded = PROVIDER_JSON.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
			http.getResponseHeaders().add("Content-Type", "application/json");
			http.sendResponseHeaders(200, encoded.length);
			http.getResponseBody().write(encoded);
		}
	}
}
