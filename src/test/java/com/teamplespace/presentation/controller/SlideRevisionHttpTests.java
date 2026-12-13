package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
import org.springframework.test.context.TestPropertySource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.presentation.service.SlideRevision;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.DocumentFixture;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 문장 요청으로 만든 수정 제안이 적용 전에는 문서를 바꾸지 않고, 적용은 모두 반영하거나 하나도 반영하지 않는지 확인한다
@TestPropertySource(properties = "teamplespace.editor.sample-presentation-enabled=true")
class SlideRevisionHttpTests extends HttpIntegrationSupport {

	private static final ObjectMapper PROVIDER_JSON = new ObjectMapper();
	// 제공자가 돌려줄 글상자 번호와 글
	private static final AtomicReference<Map<Integer, String>> answer = new AtomicReference<>();
	private static final AtomicReference<JsonNode> providerRequest = new AtomicReference<>();
	// 남은 횟수만큼 제공자가 503으로 답한다
	private static final AtomicInteger remainingFailures = new AtomicInteger();
	private static final HttpServer provider = startProvider();

	@Autowired
	private JobQueue jobs;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.presentation.ai.enabled", () -> true);
		properties.add("teamplespace.presentation.ai.key", () -> "local-provider-test");
		properties.add("teamplespace.presentation.ai.model", () -> "revision-test-model");
		properties.add("teamplespace.presentation.ai.endpoint",
				() -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/responses");
	}

	@BeforeEach
	void reset() {
		new DocumentFixture(jdbc).reset();
		providerRequest.set(null);
		remainingFailures.set(0);
	}

	@AfterAll
	static void stopProvider() {
		provider.stop(0);
	}

	@Test
	void proposalChangesNothingUntilTheRequesterAppliesIt() throws Exception {
		Browser owner = signup("수정 소유자");
		Browser member = signup("수정 팀원");
		Browser outsider = signup("수정 외부인");
		String project = createProject(owner, "AI 수정");
		join(owner, member, project);
		assertThat(member.get("/capabilities").get("featureFlags").get("aiRevision").asBoolean()).isTrue();
		JsonNode slide = slide(owner, project, 1);
		String url = "/slides/" + slide.get("id").asString() + "/ai-revision-jobs";

		outsider.request("POST", url, request("짧게"), 404, UUID.randomUUID().toString());
		member.request("POST", url, request("  "), 422, UUID.randomUUID().toString());
		JsonNode staleGeneration = member.request("POST", url, Map.of("generation", 2, "prompt", "짧게"), 409,
				UUID.randomUUID().toString());
		assertThat(staleGeneration.at("/error/currentVersions/generation").asLong()).isEqualTo(1);
		member.request("POST", url, request("짧게"), 400, null);

		String key = UUID.randomUUID().toString();
		JsonNode queued = member.request("POST", url, request("제목을 더 힘 있게"), 202, key);
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/Job", queued.toString())).isEmpty();
		assertThat(queued.get("type").asString()).isEqualTo("slide_revision");
		assertThat(member.request("POST", url, request("제목을 더 힘 있게"), 202, key)).isEqualTo(queued);

		answer.set(Map.of(1, "역할을 나눠 끝까지", 2, "자료 조사\n발표 구성\n슬라이드 제작"));
		jobs.run(claim(queued));
		JsonNode prompt = json.readTree(providerRequest.get().get("input").asString());
		assertThat(prompt.get("request").asString()).isEqualTo("제목을 더 힘 있게");
		assertThat(prompt.get("elements")).hasSize(2);
		assertThat(providerRequest.get().get("model").asString()).isEqualTo("revision-test-model");

		JsonNode done = member.get("/jobs/" + queued.get("id").asString());
		assertThat(done.get("status").asString()).isEqualTo("succeeded");
		JsonNode proposal = done.get("resultRef");
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/SlideRevisionResult", proposal.toString())).isEmpty();
		assertThat(proposal.get("targets")).hasSize(1);
		assertThat(proposal.get("targets").get(0).get("before").asString()).isEqualTo("역할 나누기");
		assertThat(proposal.get("targets").get(0).get("after").asString()).isEqualTo("역할을 나눠 끝까지");
		assertThat(texts(slide(owner, project, 1))).containsExactly("역할 나누기", "자료 조사\n발표 구성\n슬라이드 제작");

		String apply = "/ai-proposals/" + queued.get("id").asString() + "/apply";
		owner.request("POST", apply, null, 403, UUID.randomUUID().toString());
		outsider.request("POST", apply, null, 404, UUID.randomUUID().toString());
		String applyKey = UUID.randomUUID().toString();
		JsonNode applied = member.request("POST", apply, null, 200, applyKey);
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/SlideRevisionApplied", applied.toString())).isEmpty();
		// 서식 구간이 없던 글상자는 지금처럼 글만 바뀐다
		assertThat(applied.get("changes").get(0).get("resource").get("content"))
			.isEqualTo(json.readTree("{\"text\":\"역할을 나눠 끝까지\"}"));
		assertThat(member.request("POST", apply, null, 200, applyKey)).isEqualTo(applied);
		assertThat(texts(slide(owner, project, 1))).containsExactly("역할을 나눠 끝까지", "자료 조사\n발표 구성\n슬라이드 제작");
		JsonNode reapplied = member.request("POST", apply, null, 409, UUID.randomUUID().toString());
		assertThat(reapplied.get("error").get("code").asString()).isEqualTo("VERSION_CONFLICT");
		assertThat(reapplied.at("/error/currentVersions/elementVersion").asLong())
			.isEqualTo(applied.get("changes").get(0).get("elementVersion").asLong());
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/ErrorResponse", reapplied.toString())).isEmpty();
		assertThat(jdbc.sql("""
				SELECT COUNT(*) FROM project_events WHERE project_id = UUID_TO_BIN(?) AND type = 'element.updated'
				""").param(project).query(Integer.class).single()).isEqualTo(1);
	}

	@Test
	void laterEditRejectsTheWholeProposal() throws Exception {
		Browser owner = signup("충돌 소유자");
		String project = createProject(owner, "AI 수정 충돌");
		JsonNode slide = slide(owner, project, 1);
		String url = "/slides/" + slide.get("id").asString() + "/ai-revision-jobs";

		JsonNode queued = owner.request("POST", url, request("모두 바꿔"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(1, "새 제목", 2, "새 본문"));
		jobs.run(claim(queued));

		// 제안을 만든 뒤 본문을 직접 고친다
		JsonNode body = slide.get("elements").get(1);
		ObjectNode patch = json.createObjectNode().put("generation", 1).put("baseVersion", body.get("version").asLong())
			.put("editGroupId", UUID.randomUUID().toString()).put("clientMutationId", UUID.randomUUID().toString())
			.put("finalizeGroup", true);
		patch.putObject("patch").putObject("content").put("text", "직접 고친 본문");
		owner.request("PATCH", "/slides/" + slide.get("id").asString() + "/elements/" + body.get("id").asString(), patch,
				200, UUID.randomUUID().toString());

		owner.request("POST", "/ai-proposals/" + queued.get("id").asString() + "/apply", null, 409,
				UUID.randomUUID().toString());
		assertThat(texts(slide(owner, project, 1))).containsExactly("역할 나누기", "직접 고친 본문");
	}

	@Test
	void unchangedOrInvalidAnswersFailWithoutProposal() throws Exception {
		Browser owner = signup("실패 소유자");
		String project = createProject(owner, "AI 수정 실패");
		JsonNode slide = slide(owner, project, 1);
		String url = "/slides/" + slide.get("id").asString() + "/ai-revision-jobs";

		JsonNode same = owner.request("POST", url, request("그대로"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(1, "역할 나누기"));
		jobs.run(claim(same));
		assertFailure(owner, same, "JOB_REVISION_NO_CHANGE");

		JsonNode invalid = owner.request("POST", url, request("이상하게"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(9, "없는 글상자"));
		jobs.run(claim(invalid));
		assertFailure(owner, invalid, "JOB_REVISION_INVALID_RESULT");
		owner.request("POST", "/ai-proposals/" + invalid.get("id").asString() + "/apply", null, 422,
				UUID.randomUUID().toString());
	}

	@Test
	void providerFailureRetriesAndFinallyFailsWithoutTouchingTheSlide() throws Exception {
		Browser owner = signup("재시도 소유자");
		String project = createProject(owner, "AI 수정 재시도");
		JsonNode slide = slide(owner, project, 1);
		String url = "/slides/" + slide.get("id").asString() + "/ai-revision-jobs";
		answer.set(Map.of(1, "다시 만든 제목"));

		// 제공자 오류는 다시 시도해 제안을 만든다
		remainingFailures.set(1);
		JsonNode retried = owner.request("POST", url, request("다시"), 202, UUID.randomUUID().toString());
		jobs.run(claim(retried));
		assertThat(owner.get("/jobs/" + retried.get("id").asString()).get("status").asString()).isEqualTo("queued");
		runUntilDone(retried);
		assertThat(owner.get("/jobs/" + retried.get("id").asString()).get("status").asString()).isEqualTo("succeeded");

		// 계속 실패하면 다시 시도할 수 있는 실패로 끝나고 문서는 그대로다
		remainingFailures.set(99);
		JsonNode failed = owner.request("POST", url, request("다시"), 202, UUID.randomUUID().toString());
		runUntilDone(failed);
		assertFailure(owner, failed, "JOB_REVISION_PROVIDER_UNAVAILABLE");
		assertThat(owner.get("/jobs/" + failed.get("id").asString()).get("error").get("retryable").asBoolean()).isTrue();
		owner.request("POST", "/ai-proposals/" + failed.get("id").asString() + "/apply", null, 422,
				UUID.randomUUID().toString());
		assertThat(texts(slide(owner, project, 1))).containsExactly("역할 나누기", "자료 조사\n발표 구성\n슬라이드 제작");

		// 같은 요청을 다시 보내면 새로 만든다
		remainingFailures.set(0);
		JsonNode again = owner.request("POST", url, request("다시"), 202, UUID.randomUUID().toString());
		runUntilDone(again);
		assertThat(owner.get("/jobs/" + again.get("id").asString()).get("status").asString()).isEqualTo("succeeded");
	}

	@Test
	void sameSlideWaitsForTheRunningRequestAndRequestsAreLimitedPerHour() throws Exception {
		Browser owner = signup("제한 소유자");
		Browser member = signup("제한 팀원");
		String project = createProject(owner, "AI 수정 제한");
		join(owner, member, project);
		JsonNode slide = slide(owner, project, 1);
		String url = "/slides/" + slide.get("id").asString() + "/ai-revision-jobs";
		answer.set(Map.of(1, "바꾼 제목"));

		// 같은 슬라이드에 진행 중인 수정이 있으면 다른 팀원의 요청도 새 작업을 만들지 않는다
		JsonNode first = owner.request("POST", url, request("짧게"), 202, UUID.randomUUID().toString());
		assertThat(member.request("POST", url, request("길게"), 409, UUID.randomUUID().toString()).get("error").get("code")
			.asString()).isEqualTo("REQUEST_IN_PROGRESS");
		runUntilDone(first);

		// 사용자마다 한 시간에 정한 수까지만 새 작업을 만든다
		for (int count = 1; count < SlideRevision.HOURLY_LIMIT; count++) {
			runUntilDone(owner.request("POST", url, request("짧게 " + count), 202, UUID.randomUUID().toString()));
		}
		assertThat(owner.request("POST", url, request("한 번 더"), 429, UUID.randomUUID().toString()).get("error").get("code")
			.asString()).isEqualTo("RATE_LIMITED");
		// 다른 팀원은 따로 센다
		member.request("POST", url, request("다른 사람"), 202, UUID.randomUUID().toString());
	}

	// 테스트의 재시도 대기는 0초라 다시 대기열에 오른 작업을 바로 꺼낸다
	// 글만 바꾸는 AI 수정은 요소의 공통 속성을 지우지 않는다
	@Test
	void appliedRevisionKeepsTheCommonStyle() throws Exception {
		Browser owner = signup("공통 속성 수정");
		String project = createProject(owner, "AI 수정 공통 속성");
		JsonNode slide = slide(owner, project, 1);
		JsonNode title = slide.get("elements").valueStream()
			.filter(e -> e.get("type").asString().equals("text") && e.get("content").get("text").asString().equals("역할 나누기"))
			.findFirst().orElseThrow();
		ObjectNode style = ((ObjectNode) title.get("style")).deepCopy().put("opacity", 0.6).put("locked", true)
			.put("groupId", UUID.randomUUID().toString()).put("flipX", true);
		style.putObject("shadow").put("color", "#111111").put("blur", 8).put("offsetX", 2).put("offsetY", 4).put("opacity", 0.4);
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", title.get("version").asLong());
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").set("style", style);
		String path = "/slides/" + slide.get("id").asString() + "/elements/" + title.get("id").asString();
		owner.request("PATCH", path, patch, 200, UUID.randomUUID().toString());

		JsonNode queued = owner.request("POST", "/slides/" + slide.get("id").asString() + "/ai-revision-jobs",
				request("제목을 더 힘 있게"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(1, "역할을 나눠 끝까지", 2, "자료 조사\n발표 구성\n슬라이드 제작"));
		jobs.run(claim(queued));
		owner.request("POST", "/ai-proposals/" + queued.get("id").asString() + "/apply", null, 200,
				UUID.randomUUID().toString());
		JsonNode after = slide(owner, project, 1).get("elements").valueStream()
			.filter(e -> e.get("id").equals(title.get("id"))).findFirst().orElseThrow();
		assertThat(after.get("content").get("text").asString()).isEqualTo("역할을 나눠 끝까지");
		assertThat(after.get("style")).isEqualTo(style);
	}

	// AI 수정이 글을 바꾸면 새 글에 그대로 있는 글의 구간만 남고, 변경 기록의 전 상태를 다시 보내면 모두 돌아온다
	@Test
	void appliedRevisionCarriesTextRangesAndTheBeforeStateRestoresThem() throws Exception {
		Browser owner = signup("구간 수정");
		String project = createProject(owner, "AI 수정 서식 구간");
		JsonNode slide = slide(owner, project, 1);
		JsonNode title = slide.get("elements").valueStream()
			.filter(e -> e.get("type").asString().equals("text") && e.get("content").get("text").asString().equals("역할 나누기"))
			.findFirst().orElseThrow();
		JsonNode formatted = json.readTree("""
				{"text":"역할 나누기","ranges":[{"start":0,"end":2,"bold":true},{"start":3,"end":6,"color":"#E8611F"}]}""");
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", title.get("version").asLong());
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").set("content", formatted);
		String path = "/slides/" + slide.get("id").asString() + "/elements/" + title.get("id").asString();
		owner.request("PATCH", path, patch, 200, UUID.randomUUID().toString());

		JsonNode queued = owner.request("POST", "/slides/" + slide.get("id").asString() + "/ai-revision-jobs",
				request("제목을 더 힘 있게"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(1, "역할을 나눠 끝까지", 2, "자료 조사\n발표 구성\n슬라이드 제작"));
		jobs.run(claim(queued));
		JsonNode applied = owner.request("POST", "/ai-proposals/" + queued.get("id").asString() + "/apply", null, 200,
				UUID.randomUUID().toString());
		JsonNode change = applied.get("changes").get(0);
		// 역할은 새 글에 그대로 있어 굵게가 남고 나누기는 새 글에 없어 색 구간이 지워진다
		JsonNode carried = json.readTree("""
				{"text":"역할을 나눠 끝까지","ranges":[{"start":0,"end":2,"bold":true}]}""");
		assertThat(change.get("resource").get("content")).isEqualTo(carried);
		JsonNode after = slide(owner, project, 1).get("elements").valueStream()
			.filter(e -> e.get("id").equals(title.get("id"))).findFirst().orElseThrow();
		assertThat(after.get("content")).isEqualTo(carried);

		// 변경 기록의 전 상태에는 구간이 남아 있고 그 내용을 다시 보내면 구간이 살아난다
		JsonNode before = json.readTree(jdbc.sql("SELECT CAST(before_state AS CHAR) FROM change_targets WHERE change_id = UUID_TO_BIN(?)")
			.param(change.get("changeId").asString()).query(String.class).single());
		assertThat(before.get("content")).isEqualTo(formatted);
		patch.put("baseVersion", change.get("elementVersion").asLong());
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").set("content", before.get("content"));
		JsonNode restored = owner.request("PATCH", path, patch, 200, UUID.randomUUID().toString());
		assertThat(restored.get("resource").get("content")).isEqualTo(formatted);
	}

	// 표와 차트가 있는 슬라이드도 AI 수정 대상을 고르고 적용한다. 둘의 글은 읽지 않고 그대로 둔다
	@Test
	void revisionLeavesTablesAndChartsAlone() throws Exception {
		Browser owner = signup("표 수정");
		String project = createProject(owner, "AI 수정 표");
		JsonNode slide = slide(owner, project, 1);
		ObjectNode create = json.createObjectNode();
		create.put("generation", 1);
		create.put("clientMutationId", UUID.randomUUID().toString());
		create.set("element", json.readTree("""
				{"id":"%s","type":"table","geometry":{"x":80,"y":420,"width":600,"height":120,"rotation":0,"z":9},
				 "content":{"cells":[[{"text":"표 안의 글"}]]},
				 "style":{"fontFamily":"Pretendard","fontSize":20,"color":"#141820","borderColor":null,"borderWidth":1}}
				""".formatted(UUID.randomUUID())));
		JsonNode table = owner.request("POST", "/slides/" + slide.get("id").asString() + "/elements", create, 200,
				UUID.randomUUID().toString()).get("resource");
		create.put("clientMutationId", UUID.randomUUID().toString());
		create.set("element", json.readTree("""
				{"id":"%s","type":"chart","geometry":{"x":80,"y":100,"width":400,"height":300,"rotation":0,"z":10},
				 "content":{"kind":"bar","title":"차트 제목","categories":["항목"],"series":[{"name":"계열","values":[3]}]},
				 "style":{"fontFamily":"Pretendard","fontSize":18,"color":"#141820","palette":["#285BDD"]}}
				""".formatted(UUID.randomUUID())));
		JsonNode chart = owner.request("POST", "/slides/" + slide.get("id").asString() + "/elements", create, 200,
				UUID.randomUUID().toString()).get("resource");

		JsonNode queued = owner.request("POST", "/slides/" + slide.get("id").asString() + "/ai-revision-jobs",
				request("제목을 더 힘 있게"), 202, UUID.randomUUID().toString());
		answer.set(Map.of(1, "역할을 나눠 끝까지", 2, "자료 조사\n발표 구성\n슬라이드 제작"));
		jobs.run(claim(queued));
		JsonNode applied = owner.request("POST", "/ai-proposals/" + queued.get("id").asString() + "/apply", null, 200,
				UUID.randomUUID().toString());
		assertThat(applied.get("changes").valueStream().map(c -> c.get("resource").get("id")))
			.doesNotContain(table.get("id"), chart.get("id"));
		JsonNode elements = slide(owner, project, 1).get("elements");
		assertThat(elements.valueStream().filter(e -> e.get("id").equals(table.get("id")))).containsExactly(table);
		assertThat(elements.valueStream().filter(e -> e.get("id").equals(chart.get("id")))).containsExactly(chart);
	}

	private void runUntilDone(JsonNode job) {
		for (var claim = jobs.claim("revision-test"); claim.isPresent(); claim = jobs.claim("revision-test")) {
			assertThat(claim.get().job().id().toString()).isEqualTo(job.get("id").asString());
			jobs.run(claim.get());
		}
	}

	private Map<String, Object> request(String prompt) {
		return Map.of("generation", 1, "prompt", prompt);
	}

	private JsonNode slide(Browser browser, String project, int index) throws Exception {
		browser.post("/projects/" + project + "/sample-presentation", null, 204);
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation").get("slides")
			.get(index);
	}

	private java.util.List<String> texts(JsonNode slide) {
		var texts = new java.util.ArrayList<String>();
		slide.get("elements").forEach(element -> {
			if (element.get("type").asString().equals("text")) {
				texts.add(element.get("content").get("text").asString());
			}
		});
		return texts;
	}

	private void assertFailure(Browser actor, JsonNode job, String code) throws Exception {
		JsonNode failed = actor.get("/jobs/" + job.get("id").asString());
		assertThat(failed.get("status").asString()).isEqualTo("failed");
		assertThat(failed.get("error").get("code").asString()).isEqualTo(code);
		assertThat(failed.get("resultRef").isNull()).isTrue();
	}

	private JobQueue.Claim claim(JsonNode job) {
		var claim = jobs.claim("revision-test").orElseThrow();
		assertThat(claim.job().id().toString()).isEqualTo(job.get("id").asString());
		return claim;
	}

	private static HttpServer startProvider() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/responses", SlideRevisionHttpTests::reply);
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void reply(HttpExchange http) throws IOException {
		try (http) {
			providerRequest.set(PROVIDER_JSON.readTree(http.getRequestBody()));
			if (remainingFailures.getAndUpdate(value -> Math.max(value - 1, 0)) > 0) {
				http.sendResponseHeaders(503, -1);
				return;
			}
			var result = PROVIDER_JSON.createObjectNode();
			var elements = result.putArray("elements");
			answer.get().entrySet().stream().sorted(Map.Entry.comparingByKey())
				.forEach(entry -> elements.addObject().put("number", entry.getKey()).put("text", entry.getValue()));
			var response = PROVIDER_JSON.createObjectNode().put("status", "completed");
			response.putArray("output").addObject().put("type", "message").putArray("content")
				.addObject().put("type", "output_text").put("text", PROVIDER_JSON.writeValueAsString(result));
			byte[] encoded = PROVIDER_JSON.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
			http.getResponseHeaders().add("Content-Type", "application/json");
			http.sendResponseHeaders(200, encoded.length);
			http.getResponseBody().write(encoded);
		}
	}

}
