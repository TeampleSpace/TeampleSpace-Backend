package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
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
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.DocumentFixture;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 발표 전체의 키워드 대본을 만들고, 실패하면 이전 대본이 남고, 고친 슬라이드만 오래됨으로 바뀌는지 확인한다
@TestPropertySource(properties = "teamplespace.editor.sample-presentation-enabled=true")
class PresentationScriptHttpTests extends HttpIntegrationSupport {

	private static final ObjectMapper PROVIDER_JSON = new ObjectMapper();
	// 슬라이드마다 돌려줄 키워드 수. 3보다 작으면 잘못된 응답이다
	private static final AtomicInteger keywordCount = new AtomicInteger(4);
	private static final AtomicInteger calls = new AtomicInteger();
	// 전환 멘트 뒤에 붙일 글. 줄바꿈을 넣어 잘못된 응답을 만든다
	private static final AtomicReference<String> transitionTail = new AtomicReference<>("");
	private static final AtomicReference<JsonNode> providerRequest = new AtomicReference<>();
	private static final HttpServer provider = startProvider();

	@Autowired
	private JobQueue jobs;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.presentation.script.enabled", () -> true);
		properties.add("teamplespace.presentation.script.key", () -> "local-provider-test");
		properties.add("teamplespace.presentation.script.model", () -> "script-test-model");
		properties.add("teamplespace.presentation.script.endpoint",
				() -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/responses");
	}

	@BeforeEach
	void reset() {
		new DocumentFixture(jdbc).reset();
		keywordCount.set(4);
		transitionTail.set("");
		calls.set(0);
		providerRequest.set(null);
	}

	@AfterAll
	static void stopProvider() {
		provider.stop(0);
	}

	@Test
	void generatesKeywordsKeepsThemOnFailureAndMarksOnlyEditedSlidesStale() throws Exception {
		Browser owner = signup("대본 소유자");
		Browser member = signup("대본 팀원");
		Browser outsider = signup("대본 외부인");
		String project = createProject(owner, "발표 대본");
		join(owner, member, project);
		assertThat(member.get("/capabilities").get("featureFlags").get("presentationScript").asBoolean()).isTrue();
		JsonNode presentation = presentation(owner, project);
		String id = presentation.get("id").asString();
		int slideCount = presentation.get("slides").size();
		// 마지막 슬라이드는 글이 없는 슬라이드로 만든다
		String empty = presentation.get("slides").get(slideCount - 1).get("id").asString();
		jdbc.sql("UPDATE slide_elements SET deleted_at = UTC_TIMESTAMP(6) WHERE slide_id = UUID_TO_BIN(?) AND type = 'text'")
			.param(empty).update();
		// 표와 차트만 있는 슬라이드도 글이 없는 슬라이드다. 둘의 글은 읽지 않는다
		owner.request("POST", "/slides/" + empty + "/elements", json.readTree("""
				{"generation":1,"clientMutationId":"%s","element":{"id":"%s","type":"table",
				 "geometry":{"x":80,"y":420,"width":600,"height":120,"rotation":0,"z":9},
				 "content":{"cells":[[{"text":"표 안의 글"}]]},
				 "style":{"fontFamily":"Pretendard","fontSize":20,"color":"#141820","borderColor":null,"borderWidth":1}}}
				""".formatted(UUID.randomUUID(), UUID.randomUUID())), 200, UUID.randomUUID().toString());
		owner.request("POST", "/slides/" + empty + "/elements", json.readTree("""
				{"generation":1,"clientMutationId":"%s","element":{"id":"%s","type":"chart",
				 "geometry":{"x":80,"y":100,"width":400,"height":300,"rotation":0,"z":10},
				 "content":{"kind":"line","title":"차트 제목","categories":["항목"],"series":[{"name":"계열","values":[3]}]},
				 "style":{"fontFamily":"Pretendard","fontSize":18,"color":"#141820","palette":["#285BDD"]}}}
				""".formatted(UUID.randomUUID(), UUID.randomUUID())), 200, UUID.randomUUID().toString());

		// 만든 적이 없으면 모든 슬라이드가 비어 있고 오래됨이다
		JsonNode before = member.get(script(id));
		assertValid("PresentationScript", before);
		assertThat(before.get("generation").isNull()).isTrue();
		assertThat(before.get("job").isNull()).isTrue();
		assertThat(before.get("slides")).hasSize(slideCount);
		assertThat(before.get("slides").valueStream().allMatch(slide -> slide.get("stale").asBoolean()
				&& slide.get("keywords").isEmpty() && slide.get("transition").isNull())).isTrue();

		outsider.request("POST", jobs(id), null, 404, UUID.randomUUID().toString());
		assertThat(outsider.raw("GET", "/v1" + script(id), null, java.util.Map.of()).statusCode()).isEqualTo(404);
		member.request("POST", jobs(id), null, 400, null);

		// 진행 중인 작업이 있으면 다른 요청도 그 작업을 돌려준다
		String key = UUID.randomUUID().toString();
		JsonNode queued = member.request("POST", jobs(id), null, 202, key);
		assertValid("Job", queued);
		assertThat(queued.get("type").asString()).isEqualTo("presentation_script");
		assertThat(member.request("POST", jobs(id), null, 202, key)).isEqualTo(queued);
		assertThat(owner.request("POST", jobs(id), null, 202, UUID.randomUUID().toString()).get("id"))
			.isEqualTo(queued.get("id"));
		runUntilDone(queued);
		assertThat(calls.get()).isEqualTo(1);
		// 글이 없는 슬라이드는 묻지 않는다
		JsonNode asked = PROVIDER_JSON.readTree(providerRequest.get().get("input").asString());
		assertThat(asked.get("slides")).hasSize(slideCount - 1);
		assertThat(asked.toString()).doesNotContain("표 안의 글").doesNotContain("차트 제목");
		assertThat(providerRequest.get().get("model").asString()).isEqualTo("script-test-model");
		JsonNode done = member.get("/jobs/" + queued.get("id").asString());
		assertThat(done.get("status").asString()).isEqualTo("succeeded");
		assertValid("PresentationScriptResult", done.get("resultRef"));

		JsonNode made = member.get(script(id));
		assertValid("PresentationScript", made);
		assertThat(made.get("generation").asLong()).isEqualTo(presentation.get("generation").asLong());
		assertThat(made.get("job").get("id")).isEqualTo(queued.get("id"));
		for (int index = 0; index < slideCount; index++) {
			JsonNode slide = made.get("slides").get(index);
			assertThat(slide.get("slideId").asString()).isEqualTo(presentation.get("slides").get(index).get("id").asString());
			assertThat(slide.get("stale").asBoolean()).isFalse();
			if (index == slideCount - 1) {
				assertThat(slide.get("keywords")).isEmpty();
				assertThat(slide.get("transition").isNull()).isTrue();
				continue;
			}
			assertThat(slide.get("keywords")).hasSize(4);
			assertThat(slide.get("keywords").get(0).asString()).isEqualTo("키워드 " + (index + 1) + "-1");
			assertThat(slide.get("transition").asString()).isEqualTo("다음으로 " + (index + 1));
		}

		// 첫 슬라이드의 글을 고치면 그 슬라이드만 오래됨이다
		JsonNode title = presentation.get("slides").get(0).get("elements").valueStream()
			.filter(element -> element.get("type").asString().equals("text")).findFirst().orElseThrow();
		ObjectNode patch = json.createObjectNode().put("generation", presentation.get("generation").asLong())
			.put("baseVersion", title.get("version").asLong()).put("editGroupId", UUID.randomUUID().toString())
			.put("clientMutationId", UUID.randomUUID().toString()).put("finalizeGroup", true);
		patch.putObject("patch").putObject("content").put("text", "고친 제목");
		owner.request("PATCH", "/slides/" + title.get("slideId").asString() + "/elements/" + title.get("id").asString(),
				patch, 200, UUID.randomUUID().toString());
		JsonNode edited = member.get(script(id));
		assertThat(edited.get("slides").get(0).get("stale").asBoolean()).isTrue();
		assertThat(edited.get("slides").valueStream().skip(1).noneMatch(slide -> slide.get("stale").asBoolean())).isTrue();

		// 실패하면 이전 대본이 그대로 남는다
		keywordCount.set(2);
		JsonNode failed = owner.request("POST", jobs(id), null, 202, UUID.randomUUID().toString());
		runUntilDone(failed);
		JsonNode failure = owner.get("/jobs/" + failed.get("id").asString());
		assertThat(failure.get("status").asString()).isEqualTo("failed");
		assertThat(failure.get("error").get("code").asString()).isEqualTo("JOB_SCRIPT_INVALID_RESULT");
		JsonNode kept = member.get(script(id));
		assertThat(kept.get("slides")).isEqualTo(edited.get("slides"));
		assertThat(kept.get("job").get("id")).isEqualTo(failed.get("id"));

		// 줄바꿈 문자가 \n이 아니어도 여러 줄인 전환 멘트는 받지 않는다
		keywordCount.set(4);
		for (String lineBreak : java.util.List.of("\r", "\u2028", "\u2029", "\u0085")) {
			transitionTail.set(lineBreak + "둘째 줄");
			JsonNode broken = owner.request("POST", jobs(id), null, 202, UUID.randomUUID().toString());
			runUntilDone(broken);
			assertThat(owner.get("/jobs/" + broken.get("id").asString()).get("error").get("code").asString())
				.isEqualTo("JOB_SCRIPT_INVALID_RESULT");
			assertThat(member.get(script(id)).get("slides")).isEqualTo(edited.get("slides"));
		}
		transitionTail.set("");

		// 다시 만들면 오래됨이 사라진다
		keywordCount.set(6);
		JsonNode again = owner.request("POST", jobs(id), null, 202, UUID.randomUUID().toString());
		runUntilDone(again);
		JsonNode remade = member.get(script(id));
		assertThat(remade.get("slides").valueStream().noneMatch(slide -> slide.get("stale").asBoolean())).isTrue();
		assertThat(remade.get("slides").get(0).get("keywords")).hasSize(6);
	}

	private void assertValid(String definition, JsonNode node) {
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/" + definition, node.toString())).isEmpty();
	}

	private static String jobs(String presentationId) {
		return "/presentations/" + presentationId + "/script-jobs";
	}

	private static String script(String presentationId) {
		return "/presentations/" + presentationId + "/script";
	}

	private JsonNode presentation(Browser browser, String project) throws Exception {
		browser.post("/projects/" + project + "/sample-presentation", null, 204);
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation");
	}

	// 테스트의 재시도 대기는 0초라 다시 대기열에 오른 작업을 바로 꺼낸다
	private void runUntilDone(JsonNode job) {
		for (var claim = jobs.claim("script-test"); claim.isPresent(); claim = jobs.claim("script-test")) {
			assertThat(claim.get().job().id().toString()).isEqualTo(job.get("id").asString());
			jobs.run(claim.get());
		}
	}

	private static HttpServer startProvider() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/responses", PresentationScriptHttpTests::reply);
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	// 받은 슬라이드마다 번호를 붙인 키워드와 전환 멘트를 돌려준다
	private static void reply(HttpExchange http) throws IOException {
		try (http) {
			calls.incrementAndGet();
			JsonNode request = PROVIDER_JSON.readTree(http.getRequestBody());
			providerRequest.set(request);
			JsonNode input = PROVIDER_JSON.readTree(request.get("input").asString());
			var result = PROVIDER_JSON.createObjectNode();
			var slides = result.putArray("slides");
			for (JsonNode asked : input.get("slides")) {
				int number = asked.get("number").asInt();
				var slide = slides.addObject().put("number", number).put("transition", "다음으로 " + number + transitionTail.get());
				var keywords = slide.putArray("keywords");
				for (int index = 1; index <= keywordCount.get(); index++) {
					keywords.add("키워드 " + number + "-" + index);
				}
			}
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
