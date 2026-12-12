package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;
import com.teamplespace.composition.service.ProjectFontTests;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.presentation.service.PresentationGeneration;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.DocumentFixture;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class PresentationGenerationHttpTests extends HttpIntegrationSupport {

	private static final ObjectMapper PROVIDER_JSON = new ObjectMapper();
	private static final AtomicInteger calls = new AtomicInteger();
	private static final AtomicInteger remainingFailures = new AtomicInteger();
	private static final AtomicInteger slideCount = new AtomicInteger(2);
	private static final AtomicReference<String> firstLayout = new AtomicReference<>("cards");
	private static final AtomicReference<String> slideFigure = new AtomicReference<>("");
	private static final AtomicReference<JsonNode> providerRequest = new AtomicReference<>();
	// 첫 항목 슬라이드가 고르는 출처 번호
	private static final AtomicInteger sourceNumber = new AtomicInteger(1);
	// 비어 있으면 항목 번호 없이 slideCount만큼 보낸다
	private static final AtomicReference<List<Integer>> itemNumbers = new AtomicReference<>(List.of());
	private static final HttpServer provider = startProvider();

	@Autowired
	private JobQueue jobs;

	@Autowired
	private PresentationGeneration generation;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.presentation.ai.enabled", () -> true);
		properties.add("teamplespace.presentation.ai.key", () -> "local-provider-test");
		properties.add("teamplespace.presentation.ai.model", () -> "presentation-test-model");
		properties.add("teamplespace.presentation.ai.endpoint",
				() -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/responses");
	}

	@BeforeEach
	void reset() {
		new DocumentFixture(jdbc).reset();
		calls.set(0);
		remainingFailures.set(0);
		slideCount.set(2);
		itemNumbers.set(List.of());
		slideFigure.set("");
		firstLayout.set("cards");
		providerRequest.set(null);
		sourceNumber.set(1);
	}

	@AfterAll
	static void stopProvider() {
		provider.stop(0);
	}

	@Test
	void queuedInputFromThePreviousVersionStopsBeforeReadingItsSources() throws Exception {
		Browser owner = signup("이전 구성 검증");
		String project = createProject(owner, "이전 작업");
		String source = memo(owner, project, "선택 자료");
		saveOutline(owner, project, 1, source);
		saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
		JsonNode job = owner.post("/projects/" + project + "/presentation-jobs", request(2, 2, source), 202);
		jdbc.sql("""
				UPDATE jobs SET input_snapshot = JSON_REMOVE(
				    JSON_SET(input_snapshot, '$.input.promptVersion', 'presentation-v6'), '$.input.snapshot.sources[0].noteVersion')
				WHERE id = UUID_TO_BIN(?)
				""").param(job.get("id").asString()).update();
		jobs.run(claim(job));
		assertFailure(owner, job, "JOB_INPUT_STALE");
		assertThat(calls.get()).isZero();
	}

	@Test
	void queuedPreviousPromptUsesItsOriginalSchemaAndPublishesOnce() throws Exception {
		Browser owner = signup("기존 발표 작업");
		String project = createProject(owner, "기존 입력 확인");
		String source = memo(owner, project, "선택 자료");
		saveOutline(owner, project, 1, source);
		saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
		JsonNode job = owner.post("/projects/" + project + "/presentation-jobs", request(2, 2, source), 202);
		jdbc.sql("UPDATE jobs SET input_snapshot = JSON_SET(input_snapshot, '$.input.promptVersion', 'presentation-v7') WHERE id = UUID_TO_BIN(?)")
			.param(job.get("id").asString()).update();
		runUntilDone(job);
		assertThat(owner.get(path(job)).get("status").asString()).isEqualTo("succeeded");
		assertThat(calls.get()).isOne();
		assertThat(presentations(project)).isOne();
		assertThat(providerRequest.get().at("/text/format/schema/$defs/slide/properties").has("stackTrace")).isFalse();
		assertThat(providerRequest.get().get("instructions").asString()).doesNotContain("stackTrace");
	}

	@Test
	void generatesOneDocumentFromPinnedOutlineDesignAndSources() throws Exception {
		Browser owner = signup("발표 생성 소유자");
		Browser member = signup("발표 생성 팀원");
		Browser outsider = signup("발표 생성 외부인");
		String project = createProject(owner, "발표 생성");
		join(owner, member, project);
		assertThat(member.get("/capabilities").get("featureFlags").get("presentationGeneration").asBoolean()).isTrue();
		String linked = memo(owner, project, "선택 원문");
		String unselected = memo(owner, project, "다른 원문");
		saveOutline(owner, project, 1, linked);
		JsonNode template = owner.get("/templates").get("items").valueStream()
			.filter(choice -> choice.path("key").asString().equals("pitch-dark"))
			.findFirst().orElseThrow();
		saveTemplate(owner, project, 1, template);

		String url = "/projects/" + project + "/presentation-jobs";
		var input = Map.of("outlineVersion", 2, "designVersion", 2, "sourceIds", List.of(linked));
		assertThat(ContractSchemas.validate("stage-3-generation.schema.json#/$defs/PresentationGenerationRequest",
				json.writeValueAsString(input))).isEmpty();
		outsider.request("POST", url, input, 404, UUID.randomUUID().toString());
		JsonNode conflict = member.request("POST", url, Map.of("outlineVersion", 1, "designVersion", 2,
				"sourceIds", List.of(linked)), 409, UUID.randomUUID().toString()).get("error").get("currentVersions");
		assertThat(conflict.get("outlineVersion").asLong()).isEqualTo(2);
		assertThat(conflict.get("designVersion").asLong()).isEqualTo(2);
		member.request("POST", url, Map.of("outlineVersion", 2, "designVersion", 2, "sourceIds", List.of(unselected)),
				422, UUID.randomUUID().toString());

		String key = UUID.randomUUID().toString();
		JsonNode queued = member.request("POST", url, input, 202, key);
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/Job", queued.toString())).isEmpty();
		assertThat(queued.get("type").asString()).isEqualTo("presentation_generation");
		assertThat(queued.get("inputVersions").get("outlineVersion").asLong()).isEqualTo(2);
		assertThat(queued.get("inputVersions").get("designVersion").asLong()).isEqualTo(2);
		assertThat(member.request("POST", url, input, 202, key)).isEqualTo(queued);
		assertThat(owner.request("POST", url, input, 409, UUID.randomUUID().toString()).get("error").get("code")
			.asString()).isEqualTo("REQUEST_IN_PROGRESS");
		String pinned = jdbc.sql("SELECT CAST(input_snapshot AS CHAR) FROM jobs WHERE id = UUID_TO_BIN(?)")
			.param(queued.get("id").asString()).query(String.class).single();
		assertThat(ContractSchemas.validate("stage-3-generation.schema.json#/$defs/PresentationJobInput",
				json.readTree(pinned).get("input").toString())).isEmpty();

		remainingFailures.set(1);
		jobs.run(claim(queued));
		assertThat(owner.get(path(queued)).get("status").asString()).isEqualTo("queued");
		jobs.run(claim(queued));
		assertThat(calls.get()).isEqualTo(2);
		JsonNode sent = providerRequest.get();
		assertThat(sent.at("/text/format/schema/$defs/slide/properties").has("stackTrace")).isTrue();
		assertThat(sent.get("store").asBoolean()).isFalse();
		assertThat(sent.get("model").asString()).isEqualTo("presentation-test-model");
		JsonNode prompt = json.readTree(sent.get("input").asString());
		assertThat(prompt.get("items")).hasSize(2);
		assertThat(prompt.get("items").get(0).get("sourceNumbers").get(0).asInt()).isEqualTo(1);
		assertThat(prompt.get("items").get(1).get("sourceNumbers")).isEmpty();
		assertThat(prompt.get("sources")).hasSize(1);
		assertThat(prompt.get("sources").get(0).get("text").asString()).isEqualTo("선택 원문");

		JsonNode done = member.get(path(queued));
		assertThat(done.get("status").asString()).isEqualTo("succeeded");
		assertThat(ContractSchemas.validate("stage-3-generation.schema.json#/$defs/PresentationJobResult",
				done.get("resultRef").toString())).isEmpty();
		JsonNode snapshot = member.get("/projects/" + project + "/sync-snapshot?scope=editor");
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/SyncSnapshot", snapshot.toString())).isEmpty();
		JsonNode document = snapshot.get("presentation");
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Presentation", document.toString())).isEmpty();
		assertThat(document.get("id").asString()).isEqualTo(done.get("resultRef").get("presentationId").asString());
		List<String> layouts = new ArrayList<>();
		document.get("slides").forEach(slide -> layouts.add(slide.get("layoutId").asString()));
		assertThat(layouts).containsExactly("title", "cards", "compare", "summary");
		JsonNode cover = document.get("slides").get(0).get("elements");
		assertThat(prompt.get("designReference")).isEqualTo(template.get("preview"));
		assertThat(cover.get(0).get("style").get("fill").asString()).isEqualTo("#FFFFFF");
		JsonNode previewCover = owner.get("/templates/" + template.get("id").asString() + "/preview").get("slides").get(0)
			.get("elements");
		assertThat(shapes(previewCover)).isNotEmpty().isNotEqualTo(shapes(cover));
		assertThat(texts(document.get("slides").get(0))).contains("생성한 발표 제목");
		assertThat(texts(document.get("slides").get(1))).contains("항목 1", "핵심 문장", "첫째 요점", "첫째 문장", "출처: 선택 원문");
		assertThat(texts(document.get("slides").get(2))).doesNotContain("출처: 선택 원문");
		assertThat(texts(document.get("slides").get(3))).contains("정리");

		JsonNode event = json.readTree(jdbc.sql("""
				SELECT CAST(payload AS CHAR) FROM project_events
				WHERE project_id = UUID_TO_BIN(?) AND type = 'presentation.replaced'
				""").param(project).query(String.class).single());
		assertThat(event.get("presentationVersion").asLong()).isEqualTo(1);
		assertThat(event.get("generation").asLong()).isEqualTo(1);
		assertThat(owner.request("POST", url, input, 409, UUID.randomUUID().toString()).get("error").get("code")
			.asString()).isEqualTo("REGENERATION_NOT_ENABLED");
	}

	@Test
	void usesEvidenceFromAcrossTheMaterialAndPinsTheNote() throws Exception {
		Browser owner = signup("긴 자료 검증");
		String project = createProject(owner, "긴 조사 자료");
		String projectPath = "/projects/" + project;
		String body = "첫 정의" + "앞".repeat(12_000) + "중간 비교" + "뒤".repeat(12_000) + "마지막 사례";
		String material = owner.post(projectPath + "/materials/memo", Map.of("title", "사례 연구", "markdown", body), 201)
			.path("material").path("id").asString();
		String note = "/materials/" + material + "/note";
		owner.request("PUT", note, Map.of("expectedVersion", 0, "markdown", "발표에 쓸 실제 사례"), 200, null);
		saveOutline(owner, project, 1, material);
		saveTemplate(owner, project, 1, owner.get("/templates").path("items").get(0));
		JsonNode job = owner.post(projectPath + "/presentation-jobs", request(2, 2, material), 202);
		var claim = claim(job);
		Object result = generation.execute(claim.job());
		JsonNode source = json.readTree(providerRequest.get().path("input").asString()).path("sources").get(0);
		assertThat(source.path("text").asString()).contains("첫 정의", "중간 비교", "마지막 사례").hasSizeLessThan(body.length());
		assertThat(source.path("note").asString()).isEqualTo("발표에 쓸 실제 사례");
		owner.request("PUT", note, Map.of("expectedVersion", 1, "markdown", "고친 사례"), 200, null);
		assertThat(jobs.succeed(claim, result)).isTrue();
		assertFailure(owner, job, "JOB_INPUT_STALE");
		assertThat(presentations(project)).isZero();
	}

	@Test
	void splitsOneOutlineItemIntoSeveralSlides() throws Exception {
		Browser owner = signup("여러 장 생성 소유자");
		String project = createProject(owner, "여러 장 생성");
		String source = memo(owner, project, "긴 원문");
		saveOutline(owner, project, 1, source);
		saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
		itemNumbers.set(List.of(1, 1, 1, 2));

		JsonNode queued = owner.request("POST", "/projects/" + project + "/presentation-jobs", request(2, 2, source), 202,
				UUID.randomUUID().toString());
		jobs.run(claim(queued));
		assertThat(owner.get(path(queued)).get("status").asString()).isEqualTo("succeeded");
		assertThat(json.readTree(providerRequest.get().get("input").asString()).get("maxSlides").asInt())
			.isEqualTo(PresentationGeneration.CONTENT_SLIDES_MAX);
		JsonNode slides = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides");
		// 표지, 첫 항목 세 장, 둘째 항목 한 장, 정리
		assertThat(slides).hasSize(6);
		for (int index = 1; index <= 3; index++) {
			assertThat(texts(slides.get(index))).contains("항목 " + index, "출처: 긴 원문");
		}
		assertThat(texts(slides.get(4))).contains("항목 4").doesNotContain("출처: 긴 원문");
		assertThat(slides.get(5).get("layoutId").asString()).isEqualTo("summary");
	}

	@Test
	void placesTheEvidenceImageOnItsSlideAndStillGeneratesWhenPlacementFails() throws Exception {
		// 문장 배치와 원래 빈 자리가 없던 카드 배치, 원본을 읽지 못한 경우
		for (String scenario : List.of("placed", "broken", "cards")) {
			boolean broken = scenario.equals("broken");
			firstLayout.set(scenario.equals("cards") ? "cards" : "statement");
			Browser owner = signup(scenario + " 소유자");
			String project = createProject(owner, scenario + " 근거 이미지");
			String material = picture(owner, project);
			String file = jdbc.sql("SELECT BIN_TO_UUID(source_file_id) FROM materials WHERE id = UUID_TO_BIN(?)")
				.param(material).query(String.class).single();
			if (broken) {
				// 원본을 읽지 못해도 이미지 없이 만든다
				jdbc.sql("UPDATE file_objects SET bucket_key = 'missing/picture.png' WHERE id = UUID_TO_BIN(?)").param(file)
					.update();
			}
			saveOutline(owner, project, 1, material);
			saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
			JsonNode queued = owner.request("POST", "/projects/" + project + "/presentation-jobs", request(2, 2, material),
					202, UUID.randomUUID().toString());
			jobs.run(claim(queued));
			assertThat(owner.get(path(queued)).get("status").asString()).isEqualTo("succeeded");
			JsonNode presentation = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation");
			assertThat(ContractSchemas.validate("document.schema.json", presentation.toString())).isEmpty();
			JsonNode slides = presentation.get("slides");
			List<JsonNode> images = slides.valueStream().flatMap(slide -> slide.get("elements").valueStream())
				.filter(element -> element.get("type").asString().equals("image")).toList();
			if (broken) {
				assertThat(images).isEmpty();
				continue;
			}
			// 근거로 쓴 첫 내용 슬라이드에만 놓는다
			assertThat(images).hasSize(1);
			assertThat(slides.get(1).get("elements").valueStream().anyMatch(images.get(0)::equals)).isTrue();
			JsonNode content = images.get(0).get("content");
			String url = "/v1/projects/" + project + "/images/" + file;
			assertThat(content.get("fileObjectId").asString()).isEqualTo(file);
			assertThat(content.get("materialId").asString()).isEqualTo(material);
			assertThat(content.get("alt").asString()).isEqualTo("근거 사진");
			assertThat(content.get("url").asString()).isEqualTo(url);
			JsonNode geometry = images.get(0).get("geometry");
			assertThat(geometry.get("width").asInt() * 3).isEqualTo(geometry.get("height").asInt() * 4);
			// 글 영역을 줄여 비운 오른쪽 칸 가운데에 놓인다
			assertThat(List.of(geometry.get("x").asInt(), geometry.get("y").asInt(), geometry.get("width").asInt(),
					geometry.get("height").asInt())).containsExactly(896, 240, 320, 240);
			assertThat(geometry.get("x").asInt() + geometry.get("width").asInt()).isLessThanOrEqualTo(1280);
			assertThat(geometry.get("y").asInt() + geometry.get("height").asInt()).isLessThanOrEqualTo(720);
			// 캔버스를 덮는 배경 말고는 같은 슬라이드의 어떤 요소와도 겹치지 않는다
			int x = geometry.get("x").asInt();
			int y = geometry.get("y").asInt();
			int width = geometry.get("width").asInt();
			int height = geometry.get("height").asInt();
			for (JsonNode other : slides.get(1).get("elements")) {
				JsonNode box = other.get("geometry");
				boolean background = box.get("width").asInt() >= 1280 && box.get("height").asInt() >= 720;
				if (other == images.get(0) || background) {
					continue;
				}
				assertThat(x < box.get("x").asInt() + box.get("width").asInt() && box.get("x").asInt() < x + width
						&& y < box.get("y").asInt() + box.get("height").asInt() && box.get("y").asInt() < y + height)
					.as(other.toString()).isFalse();
			}
			var image = owner.raw("GET", url, null, Map.of());
			assertThat(image.statusCode()).isEqualTo(200);
			assertThat(image.headers().firstValue("Content-Type")).hasValue("image/png");

			// 자료를 지우면 원본을 받지 못하고 슬라이드에 다시 놓을 수도 없다
			owner.request("DELETE", "/materials/" + material,
					Map.of("expectedVersion", owner.get("/materials/" + material).get("version").asLong()), 200);
			assertThat(owner.raw("GET", url, null, Map.of()).statusCode()).isEqualTo(410);
			var place = PROVIDER_JSON.createObjectNode().put("generation", presentation.get("generation").asLong())
				.put("clientMutationId", UUID.randomUUID().toString());
			var element = place.putObject("element").put("id", UUID.randomUUID().toString()).put("type", "image");
			element.putObject("geometry").put("x", 100).put("y", 100).put("width", 320).put("height", 240)
				.put("rotation", 0).put("z", 9);
			element.putObject("content").put("fileObjectId", file).put("alt", "설명");
			element.putObject("style");
			owner.request("POST", "/slides/" + slides.get(1).get("id").asString() + "/elements", place, 422,
					UUID.randomUUID().toString());
		}
	}

	// 이미지 파일 자료를 올리고 분석까지 마친다
	private String picture(Browser owner, String project) throws Exception {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(40, 30, BufferedImage.TYPE_INT_RGB), "png", out);
		byte[] bytes = out.toByteArray();
		var body = Map.<String, Object>of("kind", "material_file", "fileName", "근거 사진.png", "mimeType", "image/png",
				"sizeBytes", bytes.length,
				"checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
		JsonNode ticket = owner.request("POST", "/projects/" + project + "/uploads", body, 201);
		owner.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", "image/png"));
		JsonNode created = owner.post("/projects/" + project + "/materials/file",
				Map.of("uploadId", ticket.path("uploadId").asString(), "title", "근거 사진"), 201);
		jobs.run(claim(created.get("job")));
		return created.get("material").get("id").asString();
	}

	@Test
	void blanksOverlongOptionalFigure() throws Exception {
		Browser owner = signup("긴 수치 소유자");
		String project = createProject(owner, "긴 수치");
		String source = memo(owner, project, "참고 원문");
		saveOutline(owner, project, 1, source);
		saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
		slideFigure.set("2024년 3월부터 2025년 12월까지");

		JsonNode queued = owner.request("POST", "/projects/" + project + "/presentation-jobs", request(2, 2, source), 202,
				UUID.randomUUID().toString());
		jobs.run(claim(queued));
		assertThat(owner.get(path(queued)).get("status").asString()).isEqualTo("succeeded");
		JsonNode slides = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides");
		for (JsonNode slide : slides) {
			assertThat(texts(slide)).noneMatch(text -> text.contains("2025년 12월"));
		}
	}

	@Test
	void rejectsSourceNumbersOutsideTheEvidenceAsAnInvalidResult() throws Exception {
		Browser owner = signup("출처 번호 소유자");
		String project = createProject(owner, "출처 번호");
		String source = memo(owner, project, "참고 원문");
		saveOutline(owner, project, 1, source);
		saveTemplate(owner, project, 1, owner.get("/templates").get("items").get(0));
		String url = "/projects/" + project + "/presentation-jobs";

		for (int number : List.of(0, 2)) {
			sourceNumber.set(number);
			JsonNode job = owner.request("POST", url, request(2, 2, source), 202, UUID.randomUUID().toString());
			runUntilDone(job);
			assertFailure(owner, job, "JOB_PRESENTATION_INVALID_RESULT");
		}
		assertThat(presentations(project)).isZero();
	}

	@Test
	void keepsNothingWhenTheResultIsInvalidOrInputsChange() throws Exception {
		Browser owner = signup("생성 경합 소유자");
		Browser member = signup("생성 경합 팀원");
		String project = createProject(owner, "생성 경합");
		join(owner, member, project);
		String source = memo(owner, project, "참고 원문");
		saveOutline(owner, project, 1, source);
		JsonNode templates = owner.get("/templates").get("items");
		saveTemplate(owner, project, 1, templates.get(0));
		String url = "/projects/" + project + "/presentation-jobs";

		slideCount.set(3);
		JsonNode invalid = owner.request("POST", url, request(2, 2, source), 202, UUID.randomUUID().toString());
		jobs.run(claim(invalid));
		// 응답이 매번 달라 남은 시도 횟수 안에서 다시 만든다
		assertThat(owner.get(path(invalid)).get("status").asString()).isEqualTo("queued");
		runUntilDone(invalid);
		assertThat(calls.get()).isEqualTo(3);
		assertFailure(owner, invalid, "JOB_PRESENTATION_INVALID_RESULT");
		assertThat(owner.get(path(invalid)).get("error").get("retryable").asBoolean()).isTrue();
		assertThat(presentations(project)).isZero();
		slideCount.set(2);

		// 항목 순서가 어긋나거나 빠진 항목, 상한을 넘는 응답은 받지 않는다
		List<Integer> tooMany = new ArrayList<>(Collections.nCopies(PresentationGeneration.CONTENT_SLIDES_MAX, 1));
		tooMany.add(2);
		for (List<Integer> numbers : List.of(List.of(1, 2, 1), List.of(1, 1), List.of(2, 1), List.of(0, 1, 2), tooMany)) {
			itemNumbers.set(numbers);
			JsonNode rejected = owner.request("POST", url, request(2, 2, source), 202, UUID.randomUUID().toString());
			runUntilDone(rejected);
			assertFailure(owner, rejected, "JOB_PRESENTATION_INVALID_RESULT");
		}
		itemNumbers.set(List.of());
		assertThat(presentations(project)).isZero();

		JsonNode designChanged = member.request("POST", url, request(2, 2, source), 202, UUID.randomUUID().toString());
		var claim = claim(designChanged);
		Object result = generation.execute(claim.job());
		saveTemplate(owner, project, 2, templates.get(1));
		assertThat(jobs.succeed(claim, result)).isTrue();
		assertFailure(owner, designChanged, "JOB_INPUT_STALE");

		JsonNode revoked = member.request("POST", url, request(2, 3, source), 202, UUID.randomUUID().toString());
		claim = claim(revoked);
		result = generation.execute(claim.job());
		removeMember(owner, project, member.userId);
		assertThat(jobs.succeed(claim, result)).isTrue();
		assertFailure(owner, revoked, "JOB_PRESENTATION_ACCESS_REVOKED");

		JsonNode raced = owner.request("POST", url, request(2, 3, source), 202, UUID.randomUUID().toString());
		claim = claim(raced);
		result = generation.execute(claim.job());
		jdbc.sql("""
				INSERT INTO presentations (id, project_id, schema_version, canvas_width, canvas_height, canvas_unit)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 1, 1280, 720, 'px')
				""").params(UUID.randomUUID().toString(), project).update();
		assertThat(jobs.succeed(claim, result)).isTrue();
		assertFailure(owner, raced, "JOB_INPUT_STALE");
		assertThat(presentations(project)).isEqualTo(1);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM slides WHERE project_id = UUID_TO_BIN(?)").param(project)
			.query(Integer.class).single()).isZero();
	}

	@Test
	void customDesignKeepsProjectFontAndReadableHeadings() throws Exception {
		Browser owner = signup("직접 디자인 소유자");
		String project = createProject(owner, "직접 디자인 생성");
		String source = memo(owner, project, "첫 줄\n둘\n셋\n넷");
		saveOutline(owner, project, 1, source);
		String csrf = owner.bootstrap().get("csrfToken").asString();
		var uploaded = owner.raw("POST", "/v1/projects/" + project + "/design-fonts?fileName=team.ttf",
				ProjectFontTests.directory(false), Map.of("Origin", "http://localhost:5174", "X-CSRF-Token", csrf,
						"Content-Type", "application/octet-stream"));
		assertThat(uploaded.statusCode()).isEqualTo(200);
		String fontId = json.readTree(uploaded.body()).get("id").asString();
		owner.request("PUT", "/projects/" + project + "/design-settings", Map.of("mode", "custom", "expectedVersion", 1,
				"custom", Map.of("name", "흰 대표색", "font", "Pretendard", "fontAssetId", fontId,
						"primaryColor", "#FFFFFF")), 200, UUID.randomUUID().toString());

		JsonNode job = owner.request("POST", "/projects/" + project + "/presentation-jobs", request(2, 2, source), 202,
				UUID.randomUUID().toString());
		jobs.run(claim(job));
		JsonNode slides = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides");
		assertThat(texts(slides.get(1))).contains("출처: 첫 줄 둘 셋 넷");
		// 템플릿 없이 만들면 제공자가 고른 스위스 계열에 프로젝트 글꼴을 쓰고, 흰 대표색은 보이게 진하게 바꾼다
		JsonNode cover = slides.get(0).get("elements");
		assertThat(cover.get(0).get("style").get("fill").asString()).isEqualTo("#FFFFFF");
		assertThat(cover.get(1).get("style").get("fill").asString()).isNotEqualTo("#FFFFFF");
		slides.forEach(slide -> slide.get("elements").forEach(element -> {
			if (element.get("type").asString().equals("text")) {
				assertThat(element.get("style").get("fontFamily").asString()).isEqualTo("ProjectFont-" + fontId);
			}
		}));
	}

	private Map<String, Object> request(long outline, long design, String source) {
		return Map.of("outlineVersion", outline, "designVersion", design, "sourceIds", List.of(source));
	}

	private void saveOutline(Browser owner, String project, long version, String source) throws Exception {
		owner.request("PUT", "/projects/" + project + "/outline", Map.of("expectedVersion", version, "items", List.of(
				Map.of("title", "항목 1", "summary", "근거가 있는 항목", "sourceIds", List.of(source)),
				Map.of("title", "항목 2", "sourceIds", List.of()))), 200, UUID.randomUUID().toString());
	}

	private static List<String> shapes(JsonNode elements) {
		List<String> shapes = new ArrayList<>();
		elements.forEach(element -> {
			if (element.get("type").asString().equals("shape")) {
				shapes.add(element.get("geometry").toString() + element.get("style"));
			}
		});
		return shapes;
	}

	private void saveTemplate(Browser owner, String project, long version, JsonNode choice) throws Exception {
		owner.request("PUT", "/projects/" + project + "/design-settings", Map.of("mode", "template",
				"expectedVersion", version, "templateId", choice.get("id").asString(),
				"templateVersion", choice.get("version").asLong()), 200, UUID.randomUUID().toString());
	}

	private String memo(Browser browser, String project, String text) throws Exception {
		return browser.post("/projects/" + project + "/materials/memo", Map.of("title", text, "markdown", text), 201)
			.get("material").get("id").asString();
	}

	private List<String> texts(JsonNode slide) {
		List<String> texts = new ArrayList<>();
		slide.get("elements").forEach(element -> {
			if (element.get("type").asString().equals("text")) {
				texts.add(element.get("content").get("text").asString());
			}
		});
		return texts;
	}

	private int presentations(String project) {
		return jdbc.sql("SELECT COUNT(*) FROM presentations WHERE project_id = UUID_TO_BIN(?)").param(project)
			.query(Integer.class).single();
	}

	private void assertFailure(Browser actor, JsonNode job, String code) throws Exception {
		JsonNode failed = actor.get(path(job));
		assertThat(failed.get("status").asString()).isEqualTo("failed");
		assertThat(failed.get("error").get("code").asString()).isEqualTo(code);
	}

	// 테스트의 재시도 대기는 0초라 다시 대기열에 오른 작업을 바로 꺼낸다
	private void runUntilDone(JsonNode job) {
		for (var claim = jobs.claim("presentation-test"); claim.isPresent(); claim = jobs.claim("presentation-test")) {
			assertThat(claim.get().job().id().toString()).isEqualTo(job.get("id").asString());
			jobs.run(claim.get());
		}
	}

	private String path(JsonNode job) {
		return "/jobs/" + job.get("id").asString();
	}

	private JobQueue.Claim claim(JsonNode job) {
		var claim = jobs.claim("presentation-test").orElseThrow();
		assertThat(claim.job().id().toString()).isEqualTo(job.get("id").asString());
		return claim;
	}

	private static HttpServer startProvider() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/responses", PresentationGenerationHttpTests::reply);
			server.start();
			return server;
		}
		catch (IOException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static void reply(HttpExchange http) throws IOException {
		try (http) {
			calls.incrementAndGet();
			providerRequest.set(PROVIDER_JSON.readTree(http.getRequestBody()));
			if (remainingFailures.getAndUpdate(value -> Math.max(value - 1, 0)) > 0) {
				http.sendResponseHeaders(503, -1);
				return;
			}
			var deck = PROVIDER_JSON.createObjectNode().put("title", "생성한 발표 제목").put("subtitle", "생성한 소개 문장")
				.put("style", "swiss");
			var slides = deck.putArray("slides");
			List<Integer> numbered = itemNumbers.get();
			int count = numbered.isEmpty() ? slideCount.get() : numbered.size();
			for (int index = 1; index <= count; index++) {
				var slide = slides.addObject();
				var used = slide.putArray("sourceNumbers");
				if ((numbered.isEmpty() ? index : numbered.get(index - 1)) == 1) {
					used.add(sourceNumber.get());
				}
				if (!numbered.isEmpty()) {
					slide.put("item", numbered.get(index - 1));
				}
				slide.put("layout", index % 2 == 1 ? firstLayout.get() : "compare")
					.put("title", "항목 " + index).put("message", "핵심 문장").put("figure", slideFigure.get());
				var points = slide.putArray("points");
				points.addObject().put("head", "첫째 요점").put("body", "첫째 문장").put("figure", "312명");
				points.addObject().put("head", "둘째 요점").put("body", "둘째 문장").put("figure", "");
			}
			deck.putObject("closing").put("layout", "list").put("title", "정리").put("message", "").put("figure", "")
				.putArray("points").addObject().put("head", "마무리").put("body", "마무리 문장").put("figure", "");
			var response = PROVIDER_JSON.createObjectNode().put("status", "completed");
			response.putArray("output").addObject().put("type", "message").putArray("content")
				.addObject().put("type", "output_text").put("text", PROVIDER_JSON.writeValueAsString(deck));
			byte[] encoded = PROVIDER_JSON.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
			http.getResponseHeaders().add("Content-Type", "application/json");
			http.sendResponseHeaders(200, encoded.length);
			http.getResponseBody().write(encoded);
		}
	}
}
