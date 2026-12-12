package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.teamplespace.billing.service.BillingProperties;
import com.teamplespace.billing.service.BillingService;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;

class BillingHttpTests extends HttpIntegrationSupport {

	@Autowired
	private JobQueue jobs;

	@Autowired
	private BillingService billing;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.billing.enabled", () -> true);
		properties.add("teamplespace.billing.toss.client-key", () -> "test_ck_billing_http_secret");
		properties.add("teamplespace.billing.toss.secret-key", () -> "test_sk_billing_http_secret");
	}

	@Test
	void plansNeedLoginAndHideTheKeys() throws Exception {
		new Browser().request("GET", "/billing/plans", null, 401);
		new Browser().request("GET", "/me/subscription", null, 401);
		Browser user = signup("요금제 조회");
		assertThat(user.get("/capabilities").path("featureFlags").path("billing").asBoolean()).isTrue();

		JsonNode plans = user.get("/billing/plans");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/BillingPlans", plans.toString())).isEmpty();
		assertThat(plans.path("testMode").asBoolean()).isTrue();
		assertThat(plans.path("checkoutEnabled").asBoolean()).isFalse();
		assertThat(plans.path("plans").get(0).path("planKey").asString()).isEqualTo("free");
		assertThat(plans.path("plans").get(1).path("planKey").asString()).isEqualTo("basic");
		assertThat(plans.path("plans").get(1).path("amountMinor").asLong()).isEqualTo(3500);
		assertThat(plans.path("plans").get(2).path("planKey").asString()).isEqualTo("pro");
		assertThat(plans.path("plans").get(0).path("limits").path("presentationGeneration").asLong()).isEqualTo(1);
		// 적지 않은 한도는 무제한이다
		assertThat(plans.path("plans").get(2).path("limits").path("ownedProjects").isNull()).isTrue();
		assertThat(plans.toString()).doesNotContain("billing_http_secret");
		assertThat(user.get("/me/subscription").toString()).doesNotContain("billing_http_secret");
	}

	@Test
	void usageCountsOnlyMyLiveJobsProjectsAndFiles() throws Exception {
		Browser user = signup("사용량 확인");
		Browser other = signup("다른 사용자");
		String project = createProject(user, "사용량 확인");
		String otherProject = createProject(other, "다른 사용자");
		UUID me = UUID.fromString(user.userId);
		register(project, me, "presentation_generation", "queued");
		register(project, me, "material_summary", "succeeded");
		register(project, me, "material_research", "running");
		register(project, me, "material_research", "failed");
		register(project, me, "material_summary", "canceled");
		register(project, me, "outline_generation", "succeeded");
		// 지난 기간의 작업은 세지 않는다
		String old = register(project, me, "material_research", "succeeded");
		jdbc.sql("UPDATE jobs SET created_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(LocalDateTime.ofInstant(billing.period().start(), ZoneOffset.UTC).minusSeconds(1), old).update();
		register(otherProject, UUID.fromString(other.userId), "presentation_generation", "succeeded");

		byte[] pdf = pdf();
		String uploads = "/projects/" + project + "/uploads";
		JsonNode ticket = user.request("POST", uploads, upload(pdf), 201);
		JsonNode expired = user.request("POST", uploads, upload(pdf), 201);
		jdbc.sql("UPDATE uploads SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = UUID_TO_BIN(?)")
			.param(expired.path("uploadId").asString()).update();

		JsonNode subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("planKey").asString()).isEqualTo("free");
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("currentPeriod").path("start").asString()).isEqualTo(billing.period().start().toString());
		assertThat(subscription.path("currentPeriod").path("end").asString()).isEqualTo(billing.period().end().toString());
		JsonNode usage = subscription.path("usage");
		assertUsage(usage, "presentationGeneration", 1, 1);
		assertUsage(usage, "materialAi", 2, 5);
		assertUsage(usage, "ownedProjects", 1, 1);
		assertUsage(usage, "uploadBytes", pdf.length, 104857600);

		// 자료로 등록한 파일은 그대로 세고 자료를 지우면 뺀다
		assertThat(user.raw("PUT", ticket.path("uploadUrl").asString(), pdf,
				Map.of("Content-Type", ticket.path("uploadHeaders").path("Content-Type").asString())).statusCode()).isEqualTo(204);
		String material = user.post("/projects/" + project + "/materials/file",
				Map.of("uploadId", ticket.path("uploadId").asString()), 201).path("material").path("id").asString();
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", pdf.length, 104857600);
		long version = user.get("/materials/" + material).path("version").asLong();
		user.request("DELETE", "/materials/" + material, Map.of("expectedVersion", version), 200);
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", 0, 104857600);

		JsonNode others = other.get("/me/subscription").path("usage");
		assertUsage(others, "presentationGeneration", 1, 1);
		assertUsage(others, "materialAi", 0, 5);
		assertUsage(others, "uploadBytes", 0, 104857600);
	}

	@Test
	void uploadedMemoImagesCountButResearchCopiesDoNot() throws Exception {
		Browser user = signup("이미지 용량");
		String project = createProject(user, "이미지 용량");
		var out = new java.io.ByteArrayOutputStream();
		javax.imageio.ImageIO.write(new java.awt.image.BufferedImage(7, 5, java.awt.image.BufferedImage.TYPE_INT_RGB), "png", out);
		byte[] png = out.toByteArray();
		var body = Map.<String, Object>of("kind", "image", "fileName", "그림.png", "mimeType", "image/png",
				"sizeBytes", png.length, "checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(png)));
		JsonNode ticket = user.request("POST", "/projects/" + project + "/uploads", body, 201);
		user.raw("PUT", ticket.path("uploadUrl").asString(), png, Map.of("Content-Type", "image/png"));
		user.post("/projects/" + project + "/images", Map.of("uploadId", ticket.path("uploadId").asString()), 201);
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", png.length, 104857600);

		// 조사 저장으로 복사한 이미지는 업로드 기록이 없어 더하지 않는다
		jdbc.sql("""
				INSERT INTO file_objects (id, project_id, purpose, bucket_key, checksum, mime_type, size_bytes, state)
				VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(?), 'research_image', CONCAT('images/', UUID()), ?, 'image/png', 999, 'ready')
				""").params(project, new byte[32]).update();
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", png.length, 104857600);
	}

	@Test
	void deletingAProjectReleasesItsPreparedUploads() throws Exception {
		Browser user = signup("프로젝트 삭제 용량");
		String project = createProject(user, "삭제할 프로젝트");
		byte[] pdf = pdf();
		user.request("POST", "/projects/" + project + "/uploads", upload(pdf), 201);
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", pdf.length, 104857600);

		long version = user.get("/projects/" + project).path("version").asLong();
		user.request("DELETE", "/projects/" + project, Map.of("expectedVersion", version, "confirmationName", "삭제할 프로젝트"), 204);
		assertUsage(user.get("/me/subscription").path("usage"), "uploadBytes", 0, 104857600);
	}

	@Test
	void mixedOrUnknownSettingsStopTheServerWithoutShowingKeys() {
		var plans = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAi", 5L)));
		var mixed = new BillingProperties(true, new BillingProperties.Toss("test_ck_hidden_value", "live_sk_hidden_value"), "v", plans);
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(), mixed))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageNotContaining("hidden_value");
		assertThat(mixed.toString()).doesNotContain("hidden_value");
		var typo = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAI", 5L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", ""), "v", typo)))
			.isInstanceOf(IllegalStateException.class);
		var negativeLimit = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAi", -1L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", ""), "v", negativeLimit)))
			.isInstanceOf(IllegalStateException.class);
		var negativeAmount = Map.of("free", new BillingProperties.Plan(-1, Map.of("materialAi", 5L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", ""), "v", negativeAmount)))
			.isInstanceOf(IllegalStateException.class);
		// 키가 하나뿐이면 시작하지만 꺼진 상태다
		assertThat(new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(true, new BillingProperties.Toss("live_ck_value", ""), "v", plans)).enabled()).isFalse();
	}

	private static void assertUsage(JsonNode usage, String metric, long used, long limit) {
		assertThat(usage.path(metric).path("used").asLong()).as(metric).isEqualTo(used);
		assertThat(usage.path(metric).path("limit").asLong()).as(metric).isEqualTo(limit);
	}

	// 다른 테스트의 실행자가 가져가지 않게 실행 시각을 미룬다
	private String register(String project, UUID requester, String type, String status) {
		UUID id = jobs.register(UUID.fromString(project), requester, type, "project", UUID.fromString(project),
				json.createObjectNode());
		jdbc.sql("UPDATE jobs SET status = ?, available_at = '2999-01-01' WHERE id = UUID_TO_BIN(?)")
			.params(status, id.toString()).update();
		return id.toString();
	}

	private static Map<String, Object> upload(byte[] bytes) throws Exception {
		return Map.of("kind", "material_pdf", "fileName", "usage.pdf", "mimeType", "application/pdf", "sizeBytes",
				bytes.length, "checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
	}

	private static byte[] pdf() throws Exception {
		try (PDDocument document = new PDDocument(); ByteArrayOutputStream output = new ByteArrayOutputStream()) {
			document.addPage(new PDPage());
			document.save(output);
			return output.toByteArray();
		}
	}
}
