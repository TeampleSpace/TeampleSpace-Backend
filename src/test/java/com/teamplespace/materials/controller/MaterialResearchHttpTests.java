package com.teamplespace.materials.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.startsWith;
import static org.mockito.Mockito.doCallRealMethod;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;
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
import com.teamplespace.materials.infra.FileStorage;
import com.teamplespace.materials.infra.LinkFetcher;
import com.teamplespace.platform.cleanup.ExpiredDataCleanup;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class MaterialResearchHttpTests extends HttpIntegrationSupport {

	private static final ObjectMapper PROVIDER_JSON = new ObjectMapper();
	private static final AtomicInteger remainingFailures = new AtomicInteger();
	private static final AtomicInteger calls = new AtomicInteger();
	private static final AtomicBoolean searched = new AtomicBoolean();
	private static final AtomicReference<JsonNode> providerRequest = new AtomicReference<>();
	private static final AtomicInteger intentCalls = new AtomicInteger();
	private static final AtomicReference<JsonNode> intentRequest = new AtomicReference<>();
	private static final AtomicReference<String> intentReply = new AtomicReference<>();
	private static final AtomicBoolean withImages = new AtomicBoolean();
	private static final AtomicInteger secretHits = new AtomicInteger();
	private static final HttpServer provider = startProvider();

	@MockitoSpyBean
	private LinkFetcher fetcher;

	@MockitoSpyBean
	private FileStorage storage;

	@Autowired
	private JobQueue jobs;

	@Autowired
	private ExpiredDataCleanup cleanup;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.materials.research.enabled", () -> true);
		properties.add("teamplespace.materials.research.key", () -> "local-research-test");
		properties.add("teamplespace.materials.research.model", () -> "research-test-model");
		properties.add("teamplespace.materials.research.endpoint", () -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/responses");
	}

	@BeforeEach
	void resetProvider() {
		remainingFailures.set(0);
		calls.set(0);
		searched.set(true);
		providerRequest.set(null);
		intentCalls.set(0);
		intentRequest.set(null);
		intentReply.set(intent("research", "", ""));
		withImages.set(false);
		secretHits.set(0);
	}

	@Test
	void researchKeepsVerifiedImagesAndCopiesThemIntoTheSavedMemo() throws Exception {
		Browser owner = signup("이미지 조사 소유자");
		Browser member = signup("이미지 조사 팀원");
		Browser outsider = signup("이미지 조사 외부인");
		String project = createProject(owner, "조사 이미지");
		join(owner, member, project);
		var out = new java.io.ByteArrayOutputStream();
		javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(5, 3, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
		byte[] png = out.toByteArray();
		doReturn(new LinkFetcher.Image(png, "image/png")).when(fetcher).fetchImage("https://images.example/chart.png");
		doReturn(new LinkFetcher.Image("<html></html>".getBytes(), "image/png")).when(fetcher).fetchImage("https://images.example/page.png");
		withImages.set(true);

		String path = "/projects/" + project + "/research-jobs";
		JsonNode queued = member.request("POST", path, Map.of("topic", "대학생 AI 활용"), 202, UUID.randomUUID().toString());
		jobs.run(claim(queued));
		JsonNode result = member.get(jobPath(queued)).path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchResult",
				json.writeValueAsString(result))).isEmpty();
		// 실제 이미지만 남고 내부 주소로는 요청하지 않는다
		assertThat(result.path("images")).hasSize(1);
		assertThat(result.path("images").get(0).path("url").asString()).isEqualTo("https://images.example/chart.png");
		assertThat(result.path("images").get(0).path("sourceUrl").asString()).isEqualTo("https://example.com/survey");
		verify(fetcher).fetchImage(secretImage());
		assertThat(secretHits.get()).isZero();

		JsonNode saved = member.post(path + "/" + queued.path("id").asString() + "/apply", Map.of("title", "이미지 자료"), 200);
		String markdown = owner.get("/materials/" + saved.path("material").path("id").asString() + "/source").path("markdown").asString();
		var copied = java.util.regex.Pattern.compile("!\\[조사 \\\\\\[도표\\\\\\]\\]\\((/v1/projects/" + project + "/images/[0-9a-f-]{36})\\)\\n\\n이미지 출처: <https://example.com/survey>\\n\\n## 출처")
			.matcher(markdown);
		assertThat(copied.find()).as(markdown).isTrue();
		var image = owner.raw("GET", copied.group(1), null, Map.of());
		assertThat(image.statusCode()).isEqualTo(200);
		assertThat(image.body()).isEqualTo(png);
		assertThat(outsider.raw("GET", copied.group(1), null, Map.of()).statusCode()).isEqualTo(404);
	}

	// 받아 둔 원본이 정리된 뒤 조사 결과를 저장하면 그 이미지만 빠진다
	@Test
	void cleanedUpOriginalDropsOnlyThatImageAndKeepsTheMemo() throws Exception {
		Browser owner = signup("원본 정리 소유자");
		String project = createProject(owner, "원본 정리");
		var out = new java.io.ByteArrayOutputStream();
		javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(5, 3, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
		doReturn(new LinkFetcher.Image(out.toByteArray(), "image/png")).when(fetcher).fetchImage("https://images.example/chart.png");
		withImages.set(true);

		String path = "/projects/" + project + "/research-jobs";
		JsonNode queued = owner.request("POST", path, Map.of("topic", "대학생 AI 활용"), 202, UUID.randomUUID().toString());
		jobs.run(claim(queued));
		assertThat(owner.get(jobPath(queued)).path("resultRef").path("images")).hasSize(1);
		try (var originals = java.nio.file.Files.list(storage.path("research-images/" + project))) {
			for (var original : originals.toList()) {
				java.nio.file.Files.setLastModifiedTime(original,
						java.nio.file.attribute.FileTime.from(java.time.Instant.now().minus(java.time.Duration.ofDays(8))));
			}
		}
		for (int round = 0; cleanup.run() > 0 && round < 10000; round++) {
		}
		try (var originals = java.nio.file.Files.list(storage.path("research-images/" + project))) {
			assertThat(originals.toList()).isEmpty();
		}

		JsonNode saved = owner.post(path + "/" + queued.path("id").asString() + "/apply", Map.of("title", "원본 없는 자료"), 200);
		String markdown = owner.get("/materials/" + saved.path("material").path("id").asString() + "/source")
			.path("markdown").asString();
		assertThat(markdown).doesNotContain("![", "이미지 출처").contains("## 출처");
	}

	@Test
	void imageCopyFailureDropsOnlyThatImageAndKeepsTheMemo() throws Exception {
		Browser owner = signup("복사 실패 소유자");
		String project = createProject(owner, "복사 실패");
		var out = new java.io.ByteArrayOutputStream();
		javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(5, 3, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
		doReturn(new LinkFetcher.Image(out.toByteArray(), "image/png")).when(fetcher).fetchImage("https://images.example/chart.png");
		withImages.set(true);

		String path = "/projects/" + project + "/research-jobs";
		JsonNode queued = owner.request("POST", path, Map.of("topic", "대학생 AI 활용"), 202, UUID.randomUUID().toString());
		jobs.run(claim(queued));
		assertThat(owner.get(jobPath(queued)).path("resultRef").path("images")).hasSize(1);
		doThrow(new UncheckedIOException(new IOException("disk full"))).when(storage).promote(anyString(), startsWith("images/"));
		try {
			JsonNode saved = owner.post(path + "/" + queued.path("id").asString() + "/apply", Map.of("title", "이미지 없는 자료"), 200);
			String markdown = owner.get("/materials/" + saved.path("material").path("id").asString() + "/source")
				.path("markdown").asString();
			assertThat(markdown).doesNotContain("![", "이미지 출처").contains("## 출처");
			assertThat(jdbc.sql("SELECT COUNT(*) FROM file_objects WHERE project_id = UUID_TO_BIN(?) AND purpose = 'research_image'")
				.param(project).query(Integer.class).single()).isZero();
		}
		finally {
			doCallRealMethod().when(storage).promote(anyString(), anyString());
		}
	}

	private static String secretImage() {
		return "https://127.0.0.1:" + provider.getAddress().getPort() + "/secret.png";
	}

	@AfterAll
	static void stopProvider() {
		provider.stop(0);
	}

	@Test
	void researchKeepsOnlySourcesTheSearchActuallyOpened() throws Exception {
		Browser owner = signup("조사 소유자");
		Browser member = signup("조사 팀원");
		Browser outsider = signup("조사 외부인");
		String project = createProject(owner, "자료 조사");
		join(owner, member, project);
		assertThat(owner.get("/capabilities").path("featureFlags").path("materialResearch").asBoolean()).isTrue();

		String path = "/projects/" + project + "/research-jobs";
		var input = Map.of("topic", "  대학생 AI 활용  ");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest",
				json.writeValueAsString(input))).isEmpty();
		outsider.request("POST", path, input, 404, UUID.randomUUID().toString());
		member.request("POST", path, input, 400);
		assertThat(member.request("POST", path, Map.of("topic", " "), 422, UUID.randomUUID().toString())
				.path("error").path("fieldErrors").get(0).path("field").asString()).isEqualTo("topic");
		member.request("POST", path, Map.of("topic", "가".repeat(201)), 422, UUID.randomUUID().toString());
		assertThat(calls.get()).isZero();

		String key = UUID.randomUUID().toString();
		JsonNode queued = member.request("POST", path, input, 202, key);
		assertThat(queued.path("type").asString()).isEqualTo("material_research");
		assertThat(queued.path("targetType").asString()).isEqualTo("project");
		assertThat(queued.path("targetId").asString()).isEqualTo(project);
		assertThat(member.request("POST", path, input, 202, key)).isEqualTo(queued);

		remainingFailures.set(1);
		jobs.run(claim(queued));
		assertThat(owner.get(jobPath(queued)).path("status").asString()).isEqualTo("queued");
		jobs.run(claim(queued));
		assertThat(calls.get()).isEqualTo(2);
		JsonNode sent = providerRequest.get();
		assertThat(sent.path("store").asBoolean()).isFalse();
		assertThat(sent.path("model").asString()).isEqualTo("research-test-model");
		assertThat(sent.path("tools").get(0).path("type").asString()).isEqualTo("web_search");
		assertThat(sent.path("tool_choice").asString()).isEqualTo("required");
		assertThat(json.readTree(sent.path("input").asString()).path("topic").asString()).isEqualTo("대학생 AI 활용");

		JsonNode done = member.get(jobPath(queued));
		assertThat(done.path("status").asString()).isEqualTo("succeeded");
		JsonNode result = done.path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchResult",
				json.writeValueAsString(result))).isEmpty();
		assertThat(result.path("topic").asString()).isEqualTo("대학생 AI 활용");
		// 버린 출처의 인용은 지우고 남은 출처는 새 번호로 바꾼다
		assertThat(result.path("markdown").asString()).isEqualTo("## 현황\n- 과제 조사에 많이 쓴다 [1]\n- 가이드가 있다 [2]");
		assertThat(result.path("sources")).hasSize(2);
		assertThat(result.path("sources").get(0).path("url").asString()).isEqualTo("https://example.com/survey");
		assertThat(result.path("sources").get(1).path("url").asString()).isEqualTo("https://example.org/guide/");
		// 자료로 저장하지 않는다
		assertThat(owner.get("/projects/" + project + "/materials").path("items")).isEmpty();
	}

	@Test
	void resultWithoutSearchedSourcesFailsAndRevokedRequesterGetsNothing() throws Exception {
		Browser owner = signup("출처 확인 소유자");
		Browser member = signup("출처 확인 팀원");
		String project = createProject(owner, "출처 확인");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";

		searched.set(false);
		JsonNode unverified = member.request("POST", path, Map.of("topic", "주제"), 202, UUID.randomUUID().toString());
		jobs.run(claim(unverified));
		JsonNode failed = member.get(jobPath(unverified));
		assertThat(failed.path("status").asString()).isEqualTo("failed");
		assertThat(failed.path("error").path("code").asString()).isEqualTo("JOB_RESEARCH_INVALID_RESULT");

		searched.set(true);
		JsonNode revoked = member.request("POST", path, Map.of("topic", "주제"), 202, UUID.randomUUID().toString());
		var claim = claim(revoked);
		removeMember(owner, project, member.userId);
		jobs.run(claim);
		assertThat(owner.get(jobPath(revoked)).path("error").path("code").asString()).isEqualTo("JOB_RESEARCH_ACCESS_REVOKED");
		assertThat(calls.get()).isEqualTo(1);
	}

	@Test
	void membersReadQueuedResearchAndApplyItOnlyOnce() throws Exception {
		Browser owner = signup("자료 반영 소유자");
		Browser member = signup("자료 반영 팀원");
		String project = createProject(owner, "자료 반영");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		JsonNode job = member.post(path, Map.of("topic", "연결 리스트"), 202);
		String apply = path + "/" + job.get("id").asString() + "/apply";
		JsonNode history = owner.get("/projects/" + project + "/jobs?type=material_research").path("items").get(0);
		assertThat(history.path("research").path("topic").asString()).isEqualTo("연결 리스트");
		assertThat(history.path("research").path("requester").path("id").asString()).isEqualTo(member.userId);
		assertThat(history.path("research").path("requester").path("name").asString()).isEqualTo("자료 반영 팀원");
		member.post(apply, Map.of("title", "연결 리스트"), 409);
		jobs.run(claim(job));
		// 다른 팀원의 조사 결과는 읽기만 한다
		owner.post(apply, Map.of("title", "연결 리스트"), 403);
		JsonNode created = member.post(apply, Map.of("title", "연결 리스트"), 200).path("material");
		JsonNode again = member.post(apply, Map.of("title", "다른 이름"), 200).path("material");
		assertThat(again.path("id")).isEqualTo(created.path("id"));
		assertThat(owner.get(jobPath(job)).path("research").path("appliedMaterialId")).isEqualTo(created.path("id"));
		assertThat(owner.get("/projects/" + project + "/materials").path("items")).hasSize(1);
	}

	@Test
	void followUpSendsTheConversationAndListsByThread() throws Exception {
		Browser owner = signup("이어 묻기 소유자");
		Browser member = signup("이어 묻기 팀원");
		String project = createProject(owner, "이어 묻기");
		String other = createProject(owner, "다른 대화");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		JsonNode first = member.post(path, Map.of("topic", "연결 리스트"), 202);
		String firstId = first.path("id").asString();
		// 끝나지 않은 조사에는 이어 묻지 않는다
		assertThat(member.request("POST", path, Map.of("topic", "삽입 비용", "followUpJobId", firstId), 422,
				UUID.randomUUID().toString()).path("error").path("fieldErrors").get(0).path("field").asString()).isEqualTo("followUpJobId");
		jobs.run(claim(first));

		var input = Map.of("topic", "삽입 비용을 더 자세히", "followUpJobId", firstId);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest",
				json.writeValueAsString(input))).isEmpty();
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest", json.writeValueAsString(
				Map.of("topic", "주제", "followUpJobId", firstId, "materialId", firstId, "operation", "append")))).isNotEmpty();
		owner.request("POST", "/projects/" + other + "/research-jobs", input, 404, UUID.randomUUID().toString());
		member.request("POST", path, Map.of("topic", "주제", "followUpJobId", "x"), 422, UUID.randomUUID().toString());
		member.request("POST", path, Map.of("topic", "주제", "followUpJobId", firstId, "operation", "append"), 422,
				UUID.randomUUID().toString());

		owner.request("POST", path, input, 403, UUID.randomUUID().toString());
		JsonNode second = member.post(path, input, 202);
		assertThat(second.path("targetType").asString()).isEqualTo("research_thread");
		assertThat(second.path("targetId").asString()).isEqualTo(firstId);
		assertThat(second.path("research").path("threadId").asString()).isEqualTo(firstId);
		assertThat(second.path("research").path("followUpJobId").asString()).isEqualTo(firstId);
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/Job", json.writeValueAsString(second))).isEmpty();
		jobs.run(claim(second));
		JsonNode sent = json.readTree(providerRequest.get().path("input").asString());
		assertThat(sent.path("topic").asString()).isEqualTo("삽입 비용을 더 자세히");
		assertThat(sent.path("previous")).hasSize(1);
		assertThat(sent.path("previous").get(0).path("topic").asString()).isEqualTo("연결 리스트");
		assertThat(sent.path("previous").get(0).path("answer").asString()).contains("과제 조사에 많이 쓴다");
		assertThat(providerRequest.get().path("instructions").asString()).contains("previous");

		// 대화가 길어져도 같은 대화에 남고 최근 질문만 보낸다
		JsonNode last = second;
		for (int turn = 3; turn <= 5; turn++) {
			last = member.post(path, Map.of("topic", "질문 " + turn, "followUpJobId", last.path("id").asString()), 202);
			jobs.run(claim(last));
		}
		assertThat(last.path("research").path("threadId").asString()).isEqualTo(firstId);
		JsonNode previous = json.readTree(providerRequest.get().path("input").asString()).path("previous");
		assertThat(previous).hasSize(3);
		assertThat(previous.get(2).path("topic").asString()).isEqualTo("질문 4");

		String list = "/projects/" + project + "/jobs?type=material_research";
		assertThat(owner.get(list + "&targetType=project").path("items")).hasSize(1);
		assertThat(owner.get(list + "&targetType=research_thread&targetId=" + firstId).path("items")).hasSize(4);
		JsonNode saved = member.post(path + "/" + second.path("id").asString() + "/apply", Map.of("title", "삽입 비용"), 200);
		assertThat(saved.path("material").path("createdFrom").asString()).isEqualTo("research");
	}

	@Test
	void workerProtectsConcurrentEditsAndStartsANewMemoEpoch() throws Exception {
		Browser owner = signup("기존 자료 소유자");
		Browser member = signup("기존 자료 팀원");
		String project = createProject(owner, "기존 자료 반영");
		join(owner, member, project);
		String otherProject = createProject(owner, "별도 프로젝트");
		String path = "/projects/" + project + "/research-jobs";
		String material = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "스택", "markdown", "기존 본문"), 201).path("material").path("id").asString();
		var input = Map.of("topic", "스택 연산", "materialId", material, "operation", "append");
		owner.post("/projects/" + otherProject + "/research-jobs", input, 404);
		member.post(path, Map.of("topic", "시도", "materialId", material, "operation", "다른 작업"), 422);
		JsonNode job = member.post(path, input, 202);
		assertThat(job.path("research").path("materialKind").asString()).isEqualTo("memo");
		assertThat(job.path("research").has("editable")).isFalse();
		String changes = "/materials/" + material + "/memo-updates";
		owner.post(changes, Map.of("data", "AAA="), 201);
		jobs.run(claim(job));
		JsonNode context = json.readTree(providerRequest.get().get("input").asString()).get("material");
		assertThat(context.path("editable").asString()).isEqualTo("기존 본문");
		assertThat(owner.get(jobPath(job)).path("research").path("applicationConflict").asBoolean()).isTrue();
		assertThat(owner.get("/materials/" + material + "/source").path("markdown").asString()).isEqualTo("기존 본문");
		member.post(path, input, 409);
		var checked = Map.of("topic", "스택 연산", "materialId", material, "operation", "append",
				"expectedVersion", 1, "expectedMemoSeq", 1, "expectedMemoEpoch", 0);
		job = member.post(path, checked, 202);
		jobs.run(claim(job));
		assertThat(owner.get(jobPath(job)).path("research").path("appliedMaterialId").asString()).isEqualTo(material);
		String apply = path + "/" + job.get("id").asString() + "/apply";
		owner.post("/projects/" + otherProject + "/research-jobs/" + job.get("id").asString() + "/apply", Map.of(), 404);
		JsonNode saved = member.post(apply, Map.of(), 200).path("material");
		assertThat(member.post(apply, Map.of(), 200).path("material").path("version")).isEqualTo(saved.path("version"));
		assertThat(saved.path("memoEpoch").asLong()).isEqualTo(1);
		owner.request("PATCH", "/materials/" + material, Map.of("expectedVersion", saved.get("version").asLong(),
				"markdown", "예전 클라이언트의 내용"), 409);
		JsonNode fresh = owner.get(changes);
		assertThat(fresh.path("epoch").asLong()).isEqualTo(1);
		assertThat(fresh.path("updates")).isEmpty();
		assertThat(owner.post(changes, Map.of("epoch", 0, "data", "AAA="), 409)
			.path("error").path("currentVersions").path("memoEpoch").asLong()).isEqualTo(1);
		owner.post(changes, Map.of("data", "AAA="), 409);
		owner.post(changes + "/compaction", Map.of("epoch", 0, "upTo", 1, "data", "AAA="), 409);
		owner.post(changes, Map.of("epoch", 1, "initial", true, "data", "AAA="), 201);
		assertThat(owner.get(changes).path("updates")).hasSize(1);
		assertThat(owner.get("/materials/" + material + "/source").path("markdown").asString())
			.startsWith("기존 본문\n\n## 현황").contains("https://example.com/survey");
	}

	@Test
	void organizingALinkUpdatesItsNoteAndKeepsConcurrentEdits() throws Exception {
		Browser owner = signup("링크 조사 소유자");
		Browser member = signup("링크 조사 팀원");
		String project = createProject(owner, "링크 정리");
		join(owner, member, project);
		JsonNode memo = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "탐색 자료", "markdown", ""), 201).get("material");
		String id = memo.get("id").asString();
		String revision = memo.path("currentRevision").path("id").asString();
		// 외부 접속 없이 수집이 끝난 링크의 원문을 구성한다
		jdbc.sql("UPDATE materials SET kind = 'link', source_url = 'https://example.org' WHERE id = UUID_TO_BIN(?)")
			.param(id).update();
		jdbc.sql("UPDATE material_revisions SET markdown = NULL, extracted_text = '링크 원문' WHERE id = UUID_TO_BIN(?)")
			.param(revision).update();
		String path = "/projects/" + project + "/research-jobs";
		String note = "/materials/" + id + "/note";
		owner.request("PUT", note, Map.of("expectedVersion", 0, "markdown", "팀 메모 초안"), 200);
		var input = Map.of("topic", "근거 정리", "operation", "organize", "materialId", id);
		JsonNode job = member.post(path, input, 202);
		owner.request("PUT", note, Map.of("expectedVersion", 1, "markdown", "팀원이 고친 본문"), 200);
		jobs.run(claim(job));
		JsonNode context = json.readTree(providerRequest.get().get("input").asString()).get("material");
		assertThat(context.get("blocks").get(0).asString()).isEqualTo("팀 메모 초안");
		assertThat(context.get("source").asString()).isEqualTo("링크 원문");
		assertThat(owner.get(jobPath(job)).path("research").path("applicationConflict").asBoolean()).isTrue();
		assertThat(owner.get(note).get("markdown").asString()).isEqualTo("팀원이 고친 본문");
		job = member.post(path, input, 202);
		jobs.run(claim(job));
		member.post(path + "/" + job.get("id").asString() + "/apply", Map.of(), 200);
		assertThat(owner.get(note).get("markdown").asString()).contains("https://example.com/survey");
		assertThat(owner.get("/materials/" + id + "/source").path("link").path("text").asString()).isEqualTo("링크 원문");
	}

	@Test
	void revisingALongMemoPersistsTheEntireReconstructedDocument() throws Exception {
		Browser owner = signup("긴 메모 소유자");
		String project = createProject(owner, "긴 자료 수정");
		String original = "첫 문장 [7]\n".repeat(1700) + "마지막 사례";
		String id = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "발표 근거", "markdown", original), 201).path("material").get("id").asString();
		String path = "/projects/" + project + "/research-jobs";
		JsonNode job = owner.post(path, Map.of("topic", "근거 표시", "operation", "revise", "materialId", id), 202);
		jobs.run(claim(job));
		JsonNode updated = owner.get(jobPath(job));
		assertThat(updated.path("research").path("appliedMaterialId").asString()).isEqualTo(id);
		JsonNode result = updated.get("resultRef");
		assertThat(result.path("markdown").asString()).isEqualTo("## 조사한 근거 [1](<https://example.com/survey>)\n\n" + original);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchResult", result.toString())).isEmpty();
		assertThat(owner.get("/materials/" + id + "/source").path("markdown").asString()).contains(original);
		assertThat(providerRequest.get().path("max_output_tokens").asInt()).isEqualTo(12000);
	}

	@Test
	void savingFromTheConversationStoresThePreviousAnswerOnce() throws Exception {
		Browser owner = signup("대화 저장 소유자");
		Browser member = signup("대화 저장 팀원");
		String project = createProject(owner, "대화 저장");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		JsonNode first = member.post(path, Map.of("topic", "연결 리스트"), 202);
		jobs.run(claim(first));
		JsonNode answer = member.get(jobPath(first)).path("resultRef");
		calls.set(0);

		intentReply.set(intent("save", "", ""));
		JsonNode saved = followUp(member, path, first, "이 답변 저장해줘");
		// 저장 요청은 웹 검색 없이 분류만 한다
		assertThat(calls.get()).isZero();
		assertThat(intentCalls.get()).isEqualTo(1);
		assertThat(intentRequest.get().has("tools")).isFalse();
		assertThat(intentRequest.get().path("text").path("format").path("name").asString()).isEqualTo("material_research_intent");
		assertThat(saved.path("status").asString()).isEqualTo("succeeded");
		JsonNode result = saved.path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchResult",
				json.writeValueAsString(result))).isEmpty();
		assertThat(result.path("action").asString()).isEqualTo("save");
		assertThat(result.path("markdown")).isEqualTo(answer.path("markdown"));
		assertThat(result.path("sources")).isEqualTo(answer.path("sources"));
		String materialId = saved.path("research").path("appliedMaterialId").asString();
		assertThat(member.get(jobPath(first)).path("research").path("appliedMaterialId").asString()).isEqualTo(materialId);
		JsonNode items = owner.get("/projects/" + project + "/materials").path("items");
		assertThat(items).hasSize(1);
		assertThat(items.get(0).path("id").asString()).isEqualTo(materialId);
		// 제목을 말하지 않으면 가장 최근에 조사한 질문을 쓴다
		assertThat(items.get(0).path("title").asString()).isEqualTo("연결 리스트");
		assertThat(owner.get("/materials/" + materialId + "/source").path("markdown").asString()).contains("과제 조사에 많이 쓴다");

		// 이미 저장한 답변은 새로 만들지 않는다
		JsonNode again = followUp(member, path, first, "한 번 더 저장해줘");
		assertThat(again.path("resultRef").path("action").asString()).isEqualTo("save");
		assertThat(again.path("research").path("appliedMaterialId").asString()).isEqualTo(materialId);
		assertThat(member.post(path + "/" + saved.path("id").asString() + "/apply", Map.of(), 200)
				.path("material").path("id").asString()).isEqualTo(materialId);
		assertThat(owner.get("/projects/" + project + "/materials").path("items")).hasSize(1);
		assertThat(calls.get()).isZero();

		// 저장한 자료를 지우면 같은 답변을 추가 버튼과 대화로 다시 저장할 수 있다
		delete(member, materialId);
		String apply = path + "/" + first.path("id").asString() + "/apply";
		member.post(apply, Map.of(), 410);
		String reapplied = member.post(apply, Map.of("title", "다시 저장"), 200).path("material").path("id").asString();
		assertThat(reapplied).isNotEqualTo(materialId);
		assertThat(member.get(jobPath(first)).path("research").path("appliedMaterialId").asString()).isEqualTo(reapplied);
		delete(member, reapplied);
		JsonNode resaved = followUp(member, path, first, "다시 저장해줘");
		String resavedId = resaved.path("research").path("appliedMaterialId").asString();
		assertThat(resavedId).isNotIn(materialId, reapplied);
		assertThat(member.get(jobPath(first)).path("research").path("appliedMaterialId").asString()).isEqualTo(resavedId);
		assertThat(owner.get("/projects/" + project + "/materials").path("items")).hasSize(1);
	}

	private static void delete(Browser member, String materialId) throws Exception {
		long version = member.get("/materials/" + materialId).path("version").asLong();
		member.request("DELETE", "/materials/" + materialId, Map.of("expectedVersion", version), 200);
	}

	@Test
	void rewritingKeepsThePreviousSourcesAndSavesOnlyWhenAsked() throws Exception {
		Browser owner = signup("형태 변경 소유자");
		Browser member = signup("형태 변경 팀원");
		String project = createProject(owner, "형태 변경");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		String materials = "/projects/" + project + "/materials";
		JsonNode first = member.post(path, Map.of("topic", "연결 리스트"), 202);
		jobs.run(claim(first));
		JsonNode answer = member.get(jobPath(first)).path("resultRef");
		calls.set(0);

		// 앞선 출처는 두 개라 3번 인용은 지운다
		intentReply.set(intent("save", "표로 정리", "| 항목 | 내용 |\n| --- | --- |\n| 활용 | 과제 조사 [1] |\n| 근거 | 없는 출처 [3] |"));
		JsonNode table = followUp(member, path, first, "표로 바꿔서 표로 정리라는 제목으로 저장해줘");
		JsonNode result = table.path("resultRef");
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchResult",
				json.writeValueAsString(result))).isEmpty();
		assertThat(result.path("action").asString()).isEqualTo("save");
		assertThat(result.path("markdown").asString()).contains("| 활용 | 과제 조사 [1] |").doesNotContain("[3]");
		assertThat(result.path("sources")).isEqualTo(answer.path("sources"));
		String tableId = table.path("research").path("appliedMaterialId").asString();
		assertThat(owner.get(materials).path("items").get(0).path("title").asString()).isEqualTo("표로 정리");
		assertThat(owner.get("/materials/" + tableId + "/source").path("markdown").asString())
			.contains("| 활용 | 과제 조사 [1] |").contains("https://example.com/survey").doesNotContain("[3]");
		// 다시 쓴 본문을 저장했으므로 앞선 답변은 저장한 것으로 보지 않는다
		assertThat(member.get(jobPath(first)).path("research").has("appliedMaterialId")).isFalse();

		intentReply.set(intent("rewrite", "", "## 요약\n- 가이드가 있다 [2]"));
		JsonNode summary = followUp(member, path, first, "짧게 요약해줘");
		assertThat(summary.path("resultRef").path("action").asString()).isEqualTo("rewrite");
		assertThat(summary.path("resultRef").path("markdown").asString()).isEqualTo("## 요약\n- 가이드가 있다 [2]");
		assertThat(summary.path("resultRef").path("sources")).isEqualTo(answer.path("sources"));
		assertThat(summary.path("research").has("appliedMaterialId")).isFalse();
		assertThat(owner.get(materials).path("items")).hasSize(1);
		JsonNode applied = member.post(path + "/" + summary.path("id").asString() + "/apply", Map.of("title", "요약"), 200)
			.path("material");
		assertThat(owner.get("/materials/" + applied.path("id").asString() + "/source").path("markdown").asString())
			.contains("## 요약");
		assertThat(owner.get(materials).path("items")).hasSize(2);

		// 다시 쓴 본문이 비면 실패하고 자료를 만들지 않는다
		intentReply.set(intent("rewrite", "", " "));
		JsonNode empty = followUp(member, path, first, "더 짧게 바꿔줘");
		assertThat(empty.path("status").asString()).isEqualTo("failed");
		assertThat(empty.path("error").path("code").asString()).isEqualTo("JOB_RESEARCH_INVALID_RESULT");
		assertThat(owner.get(materials).path("items")).hasSize(2);
		assertThat(calls.get()).isZero();
	}

	// 자료에서 고른 글을 새 조사, 이어 묻기, 기존 자료 반영에 붙이면 제공자에게 자료로 가고 기록에 남는다
	@Test
	void quotesTravelWithEveryResearchKindAndStayInHistory() throws Exception {
		Browser owner = signup("인용 소유자");
		Browser member = signup("인용 팀원");
		String project = createProject(owner, "인용 조사");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		String material = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "스택", "markdown", "스택은 후입선출 구조다"), 201).path("material").path("id").asString();

		// 인용 없는 조사는 지금처럼 주제만 보낸다
		JsonNode plain = member.post(path, Map.of("topic", "큐"), 202);
		assertThat(plain.path("research").has("quote")).isFalse();
		jobs.run(claim(plain));
		assertThat(json.readTree(providerRequest.get().path("input").asString()).has("quote")).isFalse();
		assertThat(providerRequest.get().path("instructions").asString()).doesNotContain("quote");

		var input = Map.of("topic", "이 부분을 더 자세히", "quote", Map.of("materialId", material, "text", "  스택은 후입선출 구조다\n"));
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest",
				json.writeValueAsString(input))).isEmpty();
		JsonNode first = member.post(path, input, 202);
		assertThat(first.path("research").path("quote").path("materialId").asString()).isEqualTo(material);
		assertThat(first.path("research").path("quote").path("text").asString()).isEqualTo("스택은 후입선출 구조다");
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/Job", json.writeValueAsString(first))).isEmpty();
		jobs.run(claim(first));
		JsonNode sent = json.readTree(providerRequest.get().path("input").asString());
		assertThat(sent.path("topic").asString()).isEqualTo("이 부분을 더 자세히");
		assertThat(sent.path("quote").asString()).isEqualTo("스택은 후입선출 구조다");
		assertThat(providerRequest.get().path("instructions").asString()).contains("quote");
		assertThat(owner.get(jobPath(first)).path("research").path("quote").path("text").asString())
			.isEqualTo("스택은 후입선출 구조다");

		// 이어 묻기는 의도 분류와 조사 모두에 이번 인용을, 앞선 대화에는 그 차례의 인용을 보낸다
		var next = Map.of("topic", "예시도 찾아 줘", "followUpJobId", first.path("id").asString(),
				"quote", Map.of("materialId", material, "text", "후입선출"));
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest",
				json.writeValueAsString(next))).isEmpty();
		JsonNode second = member.post(path, next, 202);
		assertThat(second.path("research").path("quote").path("text").asString()).isEqualTo("후입선출");
		assertThat(second.path("research").path("followUpJobId").asString()).isEqualTo(first.path("id").asString());
		jobs.run(claim(second));
		JsonNode classified = json.readTree(intentRequest.get().path("input").asString());
		assertThat(classified.path("quote").asString()).isEqualTo("후입선출");
		assertThat(intentRequest.get().path("instructions").asString()).contains("quote");
		sent = json.readTree(providerRequest.get().path("input").asString());
		assertThat(sent.path("quote").asString()).isEqualTo("후입선출");
		assertThat(sent.path("previous").get(0).path("quote").asString()).isEqualTo("스택은 후입선출 구조다");

		// 인용 없이 이어 물으면 이번 인용은 없고 앞선 차례의 인용만 간다
		JsonNode third = member.post(path, Map.of("topic", "정리해 줘", "followUpJobId", second.path("id").asString()), 202);
		assertThat(third.path("research").has("quote")).isFalse();
		jobs.run(claim(third));
		assertThat(json.readTree(intentRequest.get().path("input").asString()).has("quote")).isFalse();
		sent = json.readTree(providerRequest.get().path("input").asString());
		assertThat(sent.has("quote")).isFalse();
		assertThat(sent.path("previous").get(1).path("quote").asString()).isEqualTo("후입선출");

		// 기존 자료에 반영하는 조사에도 붙는다
		JsonNode append = member.post(path, Map.of("topic", "보강해 줘", "materialId", material, "operation", "append",
				"quote", Map.of("materialId", material, "text", "후입선출 구조")), 202);
		assertThat(append.path("research").path("operation").asString()).isEqualTo("append");
		assertThat(append.path("research").path("quote").path("text").asString()).isEqualTo("후입선출 구조");
		jobs.run(claim(append));
		sent = json.readTree(providerRequest.get().path("input").asString());
		assertThat(sent.path("quote").asString()).isEqualTo("후입선출 구조");
		assertThat(sent.path("material").path("title").asString()).isEqualTo("스택");
	}

	// 인용은 이 프로젝트에서 지우지 않은 자료의 글만 받고 글은 3000자까지다
	@Test
	void quotesNeedALiveMaterialOfTheProjectAndBoundedText() throws Exception {
		Browser owner = signup("인용 거절 소유자");
		String project = createProject(owner, "인용 거절");
		String other = createProject(owner, "다른 프로젝트 자료");
		String path = "/projects/" + project + "/research-jobs";
		String material = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "인용 원문", "markdown", "본문"), 201).path("material").path("id").asString();
		String outside = owner.post("/projects/" + other + "/materials/memo",
				Map.of("title", "남의 자료", "markdown", "본문"), 201).path("material").path("id").asString();
		String gone = owner.post("/projects/" + project + "/materials/memo",
				Map.of("title", "지울 자료", "markdown", "본문"), 201).path("material").path("id").asString();
		delete(owner, gone);

		for (String id : new String[] { outside, gone, UUID.randomUUID().toString() }) {
			assertThat(owner.request("POST", path, Map.of("topic", "주제", "quote", Map.of("materialId", id, "text", "글")), 404,
					UUID.randomUUID().toString()).path("error").path("code").asString()).isEqualTo("NOT_FOUND");
		}
		for (Object quote : new Object[] { Map.of("materialId", material, "text", "   "),
				Map.of("materialId", material, "text", "가".repeat(3001)), Map.of("materialId", material),
				Map.of("materialId", material, "text", "글", "start", 0), Map.of("materialId", "x", "text", "글"),
				Map.of("materialId", material, "text", 3), "글" }) {
			owner.request("POST", path, Map.of("topic", "주제", "quote", quote), 422, UUID.randomUUID().toString());
		}
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/MaterialResearchJobRequest", json.writeValueAsString(
				Map.of("topic", "주제", "quote", Map.of("materialId", material, "text", "글", "start", 0))))).isNotEmpty();
		// 다른 키와 함께 이어 묻거나 기존 자료 반영 조건이 틀리면 인용이 있어도 지금처럼 거절한다
		owner.request("POST", path, Map.of("topic", "주제", "followUpJobId", UUID.randomUUID().toString(), "operation", "append",
				"quote", Map.of("materialId", material, "text", "글")), 422, UUID.randomUUID().toString());
		owner.request("POST", path, Map.of("topic", "주제", "materialId", material,
				"quote", Map.of("materialId", material, "text", "글")), 422, UUID.randomUUID().toString());

		// 길이는 코드 포인트로 센다
		JsonNode longest = owner.post(path, Map.of("topic", "주제", "quote", Map.of("materialId", material, "text", "😀".repeat(3000))), 202);
		assertThat(longest.path("research").path("quote").path("text").asString()).hasSize(6000);
	}

	@Test
	void researchIntentSearchesAndUnreadableIntentFails() throws Exception {
		Browser owner = signup("분류 실패 소유자");
		Browser member = signup("분류 실패 팀원");
		String project = createProject(owner, "분류 실패");
		join(owner, member, project);
		String path = "/projects/" + project + "/research-jobs";
		JsonNode first = member.post(path, Map.of("topic", "연결 리스트"), 202);
		jobs.run(claim(first));
		calls.set(0);

		JsonNode researched = followUp(member, path, first, "삽입 비용은 얼마야");
		assertThat(intentCalls.get()).isEqualTo(1);
		assertThat(calls.get()).isEqualTo(1);
		assertThat(researched.path("resultRef").path("action").asString()).isEqualTo("research");
		assertThat(json.readTree(providerRequest.get().path("input").asString()).path("previous")).hasSize(1);

		// 분류 결과를 읽지 못하거나 분류 요청이 실패하면 웹 검색 없이 끝난다
		intentReply.set("저장할게요");
		JsonNode broken = followUp(member, path, first, "이거 저장해줘");
		assertThat(broken.path("status").asString()).isEqualTo("failed");
		assertThat(broken.path("error").path("code").asString()).isEqualTo("JOB_RESEARCH_INVALID_RESULT");
		intentReply.set(null);
		JsonNode unavailable = followUp(member, path, first, "이거 저장해줘");
		assertThat(unavailable.path("status").asString()).isEqualTo("failed");
		assertThat(unavailable.path("error").path("code").asString()).isEqualTo("JOB_RESEARCH_PROVIDER_UNAVAILABLE");
		assertThat(intentCalls.get()).isEqualTo(3);
		assertThat(calls.get()).isEqualTo(1);
		assertThat(owner.get("/projects/" + project + "/materials").path("items")).isEmpty();
	}

	// 이어 묻는 조사를 등록하고 실행한 뒤 작업을 다시 읽는다
	private JsonNode followUp(Browser member, String path, JsonNode previous, String topic) throws Exception {
		JsonNode job = member.post(path, Map.of("topic", topic, "followUpJobId", previous.path("id").asString()), 202);
		jobs.run(claim(job));
		return member.get(jobPath(job));
	}

	private static String intent(String action, String title, String markdown) {
		return PROVIDER_JSON.createObjectNode().put("action", action).put("title", title).put("markdown", markdown).toString();
	}

	private JobQueue.Claim claim(JsonNode job) {
		jdbc.sql("UPDATE jobs SET priority = 1 WHERE id = UUID_TO_BIN(?)")
			.param(job.path("id").asString()).update();
		var claim = jobs.claim("research-test").orElseThrow();
		assertThat(claim.job().id().toString()).isEqualTo(job.path("id").asString());
		return claim;
	}

	private static String jobPath(JsonNode job) {
		return "/jobs/" + job.path("id").asString();
	}

	private static HttpServer startProvider() {
		try {
			HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
			server.createContext("/responses", MaterialResearchHttpTests::reply);
			// 내부 주소 이미지 요청이 나가면 여기서 센다
			server.createContext("/secret.png", http -> {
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

	// 검색 도구가 연 주소와 인용 주소만 출처로 남는지 보려고 확인하지 않은 주소를 섞어 돌려준다
	private static void reply(HttpExchange http) throws IOException {
		try (http) {
			JsonNode request = PROVIDER_JSON.readTree(http.getRequestBody());
			// 도구가 없는 요청은 이어 묻는 말의 의도 분류다
			if (!request.has("tools")) {
				intentCalls.incrementAndGet();
				intentRequest.set(request);
				if (intentReply.get() == null) {
					http.sendResponseHeaders(400, -1);
					return;
				}
				var response = PROVIDER_JSON.createObjectNode().put("status", "completed");
				response.putArray("output").addObject().put("type", "message").putArray("content").addObject()
					.put("type", "output_text").put("text", intentReply.get());
				send(http, response);
				return;
			}
			calls.incrementAndGet();
			providerRequest.set(request);
			if (remainingFailures.getAndUpdate(value -> Math.max(value - 1, 0)) > 0) {
				http.sendResponseHeaders(503, -1);
				return;
			}
			var output = PROVIDER_JSON.createObjectNode().put("markdown", "## 현황\n- 과제 조사에 많이 쓴다 [1] [2]\n- 가이드가 있다 [4] [6]");
			if (providerRequest.get().path("text").path("format").path("schema").path("properties").has("edits")) {
				output.remove("markdown");
				output.putArray("edits").addObject().put("block", 0).put("before", "").put("after", "## 조사한 근거 {{research:1}}\n\n");
				output.putArray("order");
			}
			if (withImages.get()) {
				var images = output.putArray("images");
				images.addObject().put("url", "https://images.example/chart.png").put("alt", "조사 [도표]").put("sourceUrl", "https://example.com/survey");
				images.addObject().put("url", "https://images.example/page.png").put("alt", "페이지").put("sourceUrl", "https://example.com/survey");
				images.addObject().put("url", secretImage()).put("alt", "내부").put("sourceUrl", "https://example.com/survey");
				images.addObject().put("url", "http://images.example/plain.png").put("alt", "암호화 안 됨").put("sourceUrl", "https://example.com/survey");
				images.addObject().put("url", "https://images.example/orphan.png").put("alt", "검색 안 한 페이지").put("sourceUrl", "https://invented.example/page");
			}
			var sources = output.putArray("sources");
			sources.addObject().put("title", "대학생 AI 이용 조사").put("url", "https://example.com/survey");
			sources.addObject().put("title", "만든 주소").put("url", "https://invented.example/page");
			sources.addObject().put("title", "중복").put("url", "https://example.com/survey/");
			sources.addObject().put("title", "가이드").put("url", "https://example.org/guide/");
			sources.addObject().put("title", "스크립트").put("url", "javascript:alert(1)");
			sources.addObject().put("title", "다른 포트").put("url", "https://example.com:8443/survey");
			sources.addObject().put("title", "다른 프로토콜").put("url", "http://example.org/guide");
			var response = PROVIDER_JSON.createObjectNode().put("status", "completed");
			var items = response.putArray("output");
			items.addObject().put("type", "message").put("phase", "commentary").putArray("content").addObject()
				.put("type", "output_text").put("text", "자료의 출처를 확인하겠습니다.");
			if (searched.get()) {
				items.addObject().put("type", "web_search_call").putObject("action").putArray("sources")
					.addObject().put("type", "url").put("url", "https://example.com/survey?utm_source=openai");
			}
			var content = items.addObject().put("type", "message").put("phase", "final_answer").putArray("content").addObject()
				.put("type", "output_text").put("text", PROVIDER_JSON.writeValueAsString(output));
			if (searched.get()) {
				content.putArray("annotations").addObject().put("type", "url_citation").put("url", "https://example.org/guide");
			}
			send(http, response);
		}
	}

	private static void send(HttpExchange http, JsonNode response) throws IOException {
		byte[] encoded = PROVIDER_JSON.writeValueAsString(response).getBytes(StandardCharsets.UTF_8);
		http.getResponseHeaders().add("Content-Type", "application/json");
		http.sendResponseHeaders(200, encoded.length);
		http.getResponseBody().write(encoded);
	}
}
