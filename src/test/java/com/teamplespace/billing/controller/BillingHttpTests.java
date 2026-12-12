package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.temporal.ChronoUnit;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.time.Instant;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.transaction.support.TransactionTemplate;

import com.teamplespace.billing.TossFake;
import com.teamplespace.billing.service.BillingProperties;
import com.teamplespace.billing.service.BillingService;
import com.teamplespace.billing.service.BillingWebhookService;
import com.teamplespace.billing.service.RenewalService;
import com.teamplespace.billing.infra.TossClient;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;
import com.teamplespace.billing.service.CheckoutService;

import tools.jackson.databind.JsonNode;

@ExtendWith(OutputCaptureExtension.class)
class BillingHttpTests extends HttpIntegrationSupport {

	private static final String SECRET_KEY = "test_sk_billing_http_secret";

	private static final String SECURITY_KEY = "billing_http_webhook_security_key";

	private static final String ENCRYPTION_KEY = Base64.getEncoder()
		.encodeToString("billing-http-encryption-key-32by".getBytes(StandardCharsets.UTF_8));

	private static final TossFake toss = startToss();

	@Autowired
	private JobQueue jobs;

	@Autowired
	private BillingService billing;

	@Autowired
	private TaskScheduler scheduler;

	@Autowired
	private TossClient tossClient;

	@Autowired
	private TransactionTemplate transactions;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.billing.enabled", () -> true);
		properties.add("teamplespace.billing.toss.client-key", () -> "test_ck_billing_http_secret");
		properties.add("teamplespace.billing.toss.secret-key", () -> SECRET_KEY);
		properties.add("teamplespace.billing.toss.security-key", () -> SECURITY_KEY);
		properties.add("teamplespace.billing.encryption-key", () -> ENCRYPTION_KEY);
		properties.add("teamplespace.billing.toss.api-base", toss::base);
		properties.add("teamplespace.billing.toss.fake-auth-url", () -> toss.base() + "/auth");
		properties.add("teamplespace.billing.toss.timeout", () -> "2s");
		properties.add("teamplespace.billing.retry-delay", () -> "300ms");
		properties.add("teamplespace.billing.poll-interval", () -> "100ms");
	}

	@AfterAll
	static void stopToss() {
		toss.stop();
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
		assertThat(plans.path("checkoutEnabled").asBoolean()).isTrue();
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
	void checkoutChargesOnceStartsTheSubscriptionAndHidesTheKeys(CapturedOutput output) throws Exception {
		Browser user = signup("카드 등록");
		Browser other = signup("남의 결제");
		JsonNode plans = user.get("/billing/plans");
		assertThat(plans.path("termsVersion").asString()).isEqualTo("billing-2026-12-draft");
		Map<String, Object> start = subscribe("basic");
		String key = UUID.randomUUID().toString();
		JsonNode started = user.request("POST", "/billing/checkouts", start, 201, key);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStart", started.toString())).isEmpty();
		JsonNode checkout = started.path("checkout");
		String id = checkout.path("id").asString();
		assertThat(checkout.path("status").asString()).isEqualTo("pending");
		assertThat(checkout.path("kind").asString()).isEqualTo("subscribe");
		assertThat(checkout.path("amountMinor").asLong()).isEqualTo(3500);
		assertThat(started.path("toss").path("clientKey").asString()).isEqualTo("test_ck_billing_http_secret");
		assertThat(started.path("toss").path("authUrl").asString()).isEqualTo(toss.base() + "/auth");
		String customerKey = started.path("toss").path("customerKey").asString();
		// 같은 멱등키는 같은 응답이고 다른 탭에서 다시 시작해도 같은 결제다
		assertThat(user.request("POST", "/billing/checkouts", start, 201, key)).isEqualTo(started);
		assertThat(user.post("/billing/checkouts", start, 200).path("checkout").path("id").asString()).isEqualTo(id);

		Map<String, String> back = register(started, "success");
		String authKey = back.get("authKey");
		assertThat(back.get("customerKey")).isEqualTo(customerKey);
		String confirm = "/billing/checkouts/" + id + "/confirm";
		other.request("POST", confirm, back, 404);
		// 처리 중에 다시 보내는 경우를 보려고 발급을 늦춘다
		toss.delayNext(Duration.ofMillis(1500));
		JsonNode confirmed = user.request("POST", confirm, back, 202);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStatus", confirmed.toString())).isEmpty();
		assertThat(confirmed.path("checkout").path("status").asString()).isEqualTo("processing");
		// 다시 보내거나 다른 탭의 인증 키가 와도 바꾸지 않는다
		assertThat(user.request("POST", confirm, back, 200).path("checkout").path("status").asString()).isEqualTo("processing");
		assertThat(user.request("POST", confirm, Map.of("authKey", "fake_ak_other_tab", "customerKey", customerKey), 200)
			.path("checkout").path("status").asString()).isEqualTo("processing");
		assertCode(user.post("/billing/checkouts", subscribe("pro"), 409), "BILLING_CHECKOUT_IN_PROGRESS");

		JsonNode status = awaitStatus(user, id, "succeeded");
		assertThat(toss.issued(customerKey)).isEqualTo(1);
		String billingKey = toss.billingKey(customerKey);
		var stored = jdbc.sql("""
				SELECT b.billing_key_ciphertext, b.billing_key_hash, b.card_issuer_code, b.card_last4, c.auth_key_ciphertext
				FROM checkout_sessions c JOIN billing_customers b ON b.id = c.customer_id WHERE c.id = UUID_TO_BIN(?)
				""").param(id).query((rs, n) -> new Object[] { rs.getBytes(1), rs.getBytes(2), rs.getString(3), rs.getString(4),
						rs.getBytes(5) }).single();
		assertThat(new String((byte[]) stored[0], StandardCharsets.ISO_8859_1)).doesNotContain(billingKey);
		assertThat((byte[]) stored[1]).isEqualTo(MessageDigest.getInstance("SHA-256").digest(billingKey.getBytes(StandardCharsets.UTF_8)));
		assertThat(stored[2]).isEqualTo("61");
		assertThat(stored[3]).isEqualTo("123*");
		assertThat(stored[4]).as("인증 키는 빌링키를 저장하면 지운다").isNull();

		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStatus", status.toString())).isEmpty();
		JsonNode subscription = status.path("subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(subscription.path("paymentMethod").path("cardCompany").asString()).isEqualTo("현대");
		assertThat(subscription.path("paymentMethod").path("last4").asString()).isEqualTo("123*");
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("currentPeriod").path("end").asString());
		JsonNode mine = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", mine.toString())).isEmpty();
		assertThat(mine).isEqualTo(subscription);
		assertUsage(mine.path("usage"), "ownedProjects", 0, 3);
		String orderId = jdbc.sql("SELECT order_id FROM checkout_sessions WHERE id = UUID_TO_BIN(?)").param(id)
			.query(String.class).single();
		assertThat(toss.approved(orderId)).isTrue();
		assertThat(jdbc.sql("""
				SELECT CONCAT(state, ' ', amount_minor, ' ', payment_key IS NOT NULL) FROM billing_transactions
				WHERE user_id = UUID_TO_BIN(?)
				""").param(user.userId).query(String.class).list()).containsExactly("done 3500 1");
		// 끝난 결제를 다시 확인해도 승인은 한 번이고 구독 중에는 새 결제를 열지 않는다
		assertThat(user.request("POST", confirm, back, 200).path("checkout").path("status").asString()).isEqualTo("succeeded");
		assertCode(user.post("/billing/checkouts", subscribe("pro"), 409), "BILLING_SUBSCRIPTION_EXISTS");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM subscriptions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isEqualTo(1);
		other.request("GET", "/billing/checkouts/" + id, null, 404);
		assertThat(other.get("/me/subscription").path("planKey").asString()).isEqualTo("free");
		// 키와 빌링키, 인증 키는 응답과 로그에 나오지 않는다
		for (JsonNode body : List.of(started, confirmed, status, plans, mine)) {
			assertThat(body.toString()).doesNotContain(SECRET_KEY, billingKey, authKey, ENCRYPTION_KEY);
		}
		assertThat(output.getAll()).doesNotContain(SECRET_KEY, billingKey, authKey, ENCRYPTION_KEY)
			.contains("빌링키를 저장했습니다", "구독을 시작했습니다");
	}

	@Test
	void checkoutRequestsAreCheckedBeforeAnythingOpens() throws Exception {
		Browser user = signup("결제 시작 확인");
		Map<String, Object> basic = subscribe("basic");
		assertCode(user.request("POST", "/billing/checkouts", basic, 400), "IDEMPOTENCY_KEY_REQUIRED");
		assertCode(user.post("/billing/checkouts", subscribe("free"), 422), "VALIDATION_FAILED");
		assertCode(user.post("/billing/checkouts", with(basic, "kind", "refund"), 422), "VALIDATION_FAILED");
		assertCode(user.post("/billing/checkouts", Map.of("kind", "card_change"), 409), "BILLING_SUBSCRIPTION_NOT_ACTIVE");
		assertCode(user.post("/billing/checkouts", upgrade("pro", 1), 409), "BILLING_SUBSCRIPTION_NOT_ACTIVE");
		assertCode(user.post("/billing/checkouts", with(basic, "termsAccepted", false), 422), "REQUIRED_CONSENT");
		assertCode(user.post("/billing/checkouts", with(basic, "planVersion", "old"), 409), "VERSION_CONFLICT");
		assertCode(user.post("/billing/checkouts", with(basic, "termsVersion", "old"), 409), "VERSION_CONFLICT");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isZero();

		JsonNode first = user.post("/billing/checkouts", basic, 201);
		String firstId = first.path("checkout").path("id").asString();
		// 다른 요금제로 다시 시작하면 앞의 결제는 만료된다
		JsonNode second = user.post("/billing/checkouts", subscribe("pro"), 201);
		String secondId = second.path("checkout").path("id").asString();
		assertThat(secondId).isNotEqualTo(firstId);
		assertThat(second.path("checkout").path("amountMinor").asLong()).isEqualTo(7500);
		assertThat(user.get("/billing/checkouts/" + firstId).path("checkout").path("status").asString()).isEqualTo("expired");
		Map<String, String> back = register(first, "success");
		assertCode(user.request("POST", "/billing/checkouts/" + firstId + "/confirm", back, 409), "BILLING_CHECKOUT_EXPIRED");

		String confirm = "/billing/checkouts/" + secondId + "/confirm";
		assertCode(user.request("POST", confirm, Map.of("authKey", back.get("authKey"), "customerKey", "x".repeat(30)), 422),
				"VALIDATION_FAILED");
		assertCode(user.request("POST", confirm, Map.of("customerKey", back.get("customerKey")), 422), "VALIDATION_FAILED");
		// 카드 등록 시간이 지나면 확인을 받지 않는다
		jdbc.sql("UPDATE checkout_sessions SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = UUID_TO_BIN(?)")
			.param(secondId).update();
		assertThat(user.get("/billing/checkouts/" + secondId).path("checkout").path("status").asString()).isEqualTo("expired");
		assertCode(user.request("POST", confirm, back, 409), "BILLING_CHECKOUT_EXPIRED");
		user.request("GET", "/billing/checkouts/" + UUID.randomUUID(), null, 404);
	}

	@Test
	void issueFailuresEndTheCheckoutWithOurCodes() throws Exception {
		Browser user = signup("발급 실패");
		toss.failNext(403, "REJECT_CARD_COMPANY");
		assertFailure(user, "success", "BILLING_CARD_DECLINED");
		// 실패한 결제는 열린 결제가 아니라서 다시 시작할 수 있다
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String id = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + id + "/confirm",
				Map.of("authKey", "fake_ak_not_from_the_page", "customerKey", started.path("toss").path("customerKey").asString()), 202);
		JsonNode failed = awaitStatus(user, id, "failed");
		assertThat(failed.path("checkout").path("failure").path("code").asString()).isEqualTo("BILLING_CARD_REGISTRATION_FAILED");
		toss.failNext(401, "UNAUTHORIZED_KEY");
		assertFailure(user, "success", "BILLING_PROVIDER_UNAVAILABLE");
	}

	@Test
	void checkoutStartsAreLimitedPerHour() throws Exception {
		Browser user = signup("결제 시작 제한");
		for (int i = 0; i < CheckoutService.HOURLY_STARTS; i++) {
			user.post("/billing/checkouts", subscribe(i % 2 == 0 ? "basic" : "pro"), 201);
		}
		// 대기 중인 같은 결제를 돌려받는 것은 토스를 부르지 않아 세지 않는다
		user.post("/billing/checkouts", subscribe("pro"), 200);
		assertCode(user.post("/billing/checkouts", subscribe("basic"), 429), "RATE_LIMITED");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isEqualTo(CheckoutService.HOURLY_STARTS);
	}

	@Test
	void brokenIssueInputsEndTheCheckoutAndSlowCallsLeaveTheSchedulerFree() throws Exception {
		Browser user = signup("발급 입력 오류");
		toss.failNext(403, null);
		assertFailure(user, "success", "BILLING_PROVIDER_UNAVAILABLE");

		// 복호화할 수 없는 인증 키는 임대가 끝날 때마다 다시 잡지 않고 실패로 끝낸다
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String id = started.path("checkout").path("id").asString();
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'processing', step = 'issue', auth_key_ciphertext = ?, auth_key_iv = ?,
				       next_attempt_at = UTC_TIMESTAMP(6)
				WHERE id = UUID_TO_BIN(?)
				""").params(new byte[40], new byte[12], id).update();
		JsonNode failed = awaitStatus(user, id, "failed");
		assertThat(failed.path("checkout").path("failure").path("code").asString()).isEqualTo("BILLING_CARD_REGISTRATION_FAILED");
		assertThat(toss.issued(started.path("toss").path("customerKey").asString())).isZero();
		assertThat(jdbc.sql("SELECT attempts FROM checkout_sessions WHERE id = UUID_TO_BIN(?)").param(id)
			.query(Integer.class).single()).isEqualTo(1);

		// 토스 호출이 늦어도 공용 스케줄러의 다른 일은 바로 돈다
		Browser slow = signup("느린 발급");
		toss.delayNext(Duration.ofSeconds(3));
		JsonNode slowStarted = slow.post("/billing/checkouts", subscribe("basic"), 201);
		String slowId = slowStarted.path("checkout").path("id").asString();
		slow.request("POST", "/billing/checkouts/" + slowId + "/confirm", register(slowStarted, "success"), 202);
		long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (jdbc.sql("SELECT lease_expires_at IS NULL FROM checkout_sessions WHERE id = UUID_TO_BIN(?)").param(slowId)
			.query(Boolean.class).single() && System.nanoTime() < until) {
			Thread.sleep(50);
		}
		CompletableFuture<Void> ran = new CompletableFuture<>();
		scheduler.schedule(() -> ran.complete(null), Instant.now());
		ran.get(1, TimeUnit.SECONDS);
		awaitStatus(slow, slowId, "succeeded");
	}

	@Test
	void lostOrSlowIssueResponsesAreRetriedWithTheSameKey() throws Exception {
		Browser dropped = signup("응답 유실");
		toss.dropNext();
		String customer = confirmed(dropped);
		assertThat(toss.issued(customer)).isEqualTo(1);

		Browser slow = signup("응답 지연");
		toss.delayNext(Duration.ofSeconds(3));
		customer = confirmed(slow);
		assertThat(toss.issued(customer)).isEqualTo(1);
	}

	@Test
	void lostApproveResponsesAreFoundByOrderAndChargedOnce() throws Exception {
		int before = toss.approved();
		Browser user = signup("승인 응답 유실");
		toss.dropNextApprove();
		confirmed(user);
		String orderId = jdbc.sql("SELECT order_id FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		assertThat(toss.approved(orderId)).isTrue();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(user.userId).query(Long.class).single()).isEqualTo(1);
		assertThat(user.get("/me/subscription").path("status").asString()).isEqualTo("active");

		// 200이지만 해석할 수 없는 승인 응답도 실패로 끝내지 않고 주문 조회로 확인한다
		Browser garbled = signup("승인 응답 오류");
		toss.garbleNextApprove();
		confirmed(garbled);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(garbled.userId).query(Long.class).single()).isEqualTo(1);
		assertThat(toss.approved()).isEqualTo(before + 2);
	}

	@Test
	void declinedOrUnansweredPaymentsStartNoSubscription() throws Exception {
		Browser user = signup("결제 거절");
		assertFailure(user, "decline", "BILLING_CARD_DECLINED");
		assertThat(user.get("/me/subscription").path("status").asString()).isEqualTo("free");
		assertThat(jdbc.sql("SELECT state FROM billing_transactions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).list()).containsExactly("failed");

		// 주문이 없다고 확인한 뒤에도 오류만 오면 몇 번 뒤 실패로 끝내고 다시 시작할 수 있다
		toss.failNextApprove(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		assertFailure(user, "success", "BILLING_PROVIDER_UNAVAILABLE");
		assertThat(toss.approved(jdbc.sql("""
				SELECT order_id FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?) ORDER BY created_at DESC LIMIT 1
				""").param(user.userId).query(String.class).single())).isFalse();
		assertThat(jdbc.sql("""
				SELECT provider_failure_code FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?) ORDER BY created_at DESC LIMIT 1
				""").param(user.userId).query(String.class).single()).isEqualTo("NOT_FOUND_PAYMENT");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM subscriptions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isZero();
		user.post("/billing/checkouts", subscribe("basic"), 201);
	}

	@Test
	void subscribedPlanLimitsApplyFromTheStart() throws Exception {
		Browser user = signup("구독 한도");
		user.post("/projects", Map.of("name", "첫 프로젝트"), 201);
		assertError(user.post("/projects", Map.of("name", "둘째 프로젝트"), 403).path("error"), "ownedProjects", 1, 1, "free");
		confirmed(user);
		user.post("/projects", Map.of("name", "둘째 프로젝트"), 201);
		user.post("/projects", Map.of("name", "셋째 프로젝트"), 201);
		assertError(user.post("/projects", Map.of("name", "넷째 프로젝트"), 403).path("error"), "ownedProjects", 3, 3, "basic");

		// 카드사 코드가 없으면 카드로 보여 준다
		jdbc.sql("UPDATE billing_customers SET card_issuer_code = NULL WHERE user_id = UUID_TO_BIN(?)").param(user.userId).update();
		assertThat(user.get("/me/subscription").path("paymentMethod").path("cardCompany").asString()).isEqualTo("카드");
	}

	@Test
	void jobLimitsRefuseUntilAJobFailsOrIsCanceled() throws Exception {
		Browser user = signup("작업 한도");
		Browser other = signup("다른 팀원");
		String project = createProject(user, "작업 한도");
		join(user, other, project);
		UUID me = UUID.fromString(user.userId);
		String first = register(project, me, "presentation_generation", "queued");
		assertRefused(() -> register(project, me, "presentation_generation", "queued"), "presentationGeneration", 1);
		assertThat(jobCount(me, "presentation_generation")).isEqualTo(1);

		// 다른 팀원의 요청은 내 사용량에 들어가지 않고 세지 않는 작업은 그대로 등록된다
		register(project, UUID.fromString(other.userId), "presentation_generation", "queued");
		register(project, me, "outline_generation", "queued");
		register(project, me, "slide_revision", "queued");
		assertUsage(user.get("/me/subscription").path("usage"), "presentationGeneration", 1, 1);

		// 실패와 취소는 빠지므로 다시 요청할 수 있다
		setStatus(first, "failed");
		setStatus(register(project, me, "presentation_generation", "queued"), "canceled");
		register(project, me, "presentation_generation", "succeeded");
		assertRefused(() -> register(project, me, "presentation_generation", "queued"), "presentationGeneration", 1);

		// 출처 대조와 발표 대본도 자료 요약과 조사 한도에서 센다
		for (String type : List.of("material_summary", "material_research", "material_research", "material_verification",
				"presentation_script")) {
			register(project, me, type, "succeeded");
		}
		assertRefused(() -> register(project, me, "material_summary", "queued"), "materialAi", 5);
		assertThat(jobCount(me, "material_summary")).isEqualTo(1);
	}

	@Test
	void projectAndUploadLimitsRefuseWithoutCreating() throws Exception {
		Browser user = signup("프로젝트 한도");
		String key = UUID.randomUUID().toString();
		String project = user.request("POST", "/projects", Map.of("name", "첫 프로젝트"), 201, key).path("id").asString();
		// 같은 멱등키로 다시 보낸 요청은 다시 세지 않는다
		assertThat(user.request("POST", "/projects", Map.of("name", "첫 프로젝트"), 201, key).path("id").asString())
			.isEqualTo(project);
		JsonNode refused = user.post("/projects", Map.of("name", "둘째 프로젝트"), 403);
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/ErrorResponse", refused.toString())).isEmpty();
		assertError(refused.path("error"), "ownedProjects", 1, 1);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM projects WHERE owner_user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isEqualTo(1);

		String uploads = "/projects/" + project + "/uploads";
		long fileMax = 20971520;
		List<String> prepared = new ArrayList<>();
		for (int i = 0; i < 5; i++) {
			prepared.add(user.request("POST", uploads, sized(fileMax), 201).path("uploadId").asString());
		}
		assertError(user.request("POST", uploads, sized(1), 403).path("error"), "uploadBytes", 104857600, 104857600);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM uploads WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isEqualTo(5);
		// 만료된 업로드는 빠지므로 다시 올릴 수 있다
		jdbc.sql("UPDATE uploads SET expires_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = UUID_TO_BIN(?)")
			.param(prepared.get(0)).update();
		user.request("POST", uploads, sized(1), 201);

		// 프로젝트를 지우면 다시 만들 수 있다
		long version = user.get("/projects/" + project).path("version").asLong();
		user.request("DELETE", "/projects/" + project, Map.of("expectedVersion", version, "confirmationName", "첫 프로젝트"), 204);
		user.post("/projects", Map.of("name", "둘째 프로젝트"), 201);
	}

	@Test
	void mixedOrUnknownSettingsStopTheServerWithoutShowingKeys() {
		var plans = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAi", 5L)));
		var mixed = new BillingProperties(true, new BillingProperties.Toss("test_ck_hidden_value", "live_sk_hidden_value", "https://api.tosspayments.com", null, null), "v", plans, "t", null);
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(), mixed))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageNotContaining("hidden_value");
		assertThat(mixed.toString()).doesNotContain("hidden_value");
		var typo = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAI", 5L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", "", null, null, null), "v", typo, "t", null)))
			.isInstanceOf(IllegalStateException.class);
		var negativeLimit = Map.of("free", new BillingProperties.Plan(0, Map.of("materialAi", -1L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", "", null, null, null), "v", negativeLimit, "t", null)))
			.isInstanceOf(IllegalStateException.class);
		var negativeAmount = Map.of("free", new BillingProperties.Plan(-1, Map.of("materialAi", 5L)));
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(false, new BillingProperties.Toss("", "", null, null, null), "v", negativeAmount, "t", null)))
			.isInstanceOf(IllegalStateException.class);
		// 구독을 켜면 암호화 키가 32바이트여야 하고 대역 화면은 테스트 키와만 쓴다
		var testKeys = new BillingProperties.Toss("test_ck_hidden_value", "test_sk_hidden_value", "https://api.tosspayments.com", null, null);
		for (String key : Arrays.asList(null, "", "c2hvcnQ=", "not base64 hidden_value")) {
			assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(), new BillingProperties(true, testKeys, "v", plans, "t", key)))
				.isInstanceOf(IllegalStateException.class)
				.hasMessageNotContaining("hidden_value");
		}
		var liveFake = new BillingProperties.Toss("live_ck_hidden_value", "live_sk_hidden_value", "https://api.tosspayments.com",
				"http://127.0.0.1:1/auth", null);
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(), new BillingProperties(true, liveFake, "v", plans, "t", ENCRYPTION_KEY)))
			.isInstanceOf(IllegalStateException.class)
			.hasMessageNotContaining("hidden_value");
		var plainHttp = new BillingProperties.Toss("test_ck_hidden_value", "test_sk_hidden_value", "http://example.com", null, null);
		assertThatThrownBy(() -> new BillingService(jdbc, Clock.systemUTC(), new BillingProperties(true, plainHttp, "v", plans, "t", ENCRYPTION_KEY)))
			.isInstanceOf(IllegalStateException.class);
		assertThat(new BillingProperties(true, testKeys, "v", plans, "t", ENCRYPTION_KEY).toString()).doesNotContain(ENCRYPTION_KEY);
		// 키가 하나뿐이면 시작하지만 꺼진 상태다
		assertThat(new BillingService(jdbc, Clock.systemUTC(),
				new BillingProperties(true, new BillingProperties.Toss("live_ck_value", "", null, null, null), "v", plans, "t", null)).enabled()).isFalse();
	}

	private static Map<String, Object> subscribe(String planKey) {
		Map<String, Object> body = new HashMap<>();
		body.put("kind", "subscribe");
		body.put("planKey", planKey);
		body.put("planVersion", "2026-12-draft");
		body.put("termsVersion", "billing-2026-12-draft");
		body.put("termsAccepted", true);
		return body;
	}

	private static Map<String, Object> with(Map<String, Object> body, String field, Object value) {
		Map<String, Object> changed = new HashMap<>(body);
		changed.put(field, value);
		return changed;
	}

	private static void assertCode(JsonNode response, String code) {
		assertThat(response.path("error").path("code").asString()).isEqualTo(code);
	}

	// 대역의 카드 등록 화면에서 고른 버튼의 돌아오는 주소 값을 읽는다
	private static Map<String, String> register(JsonNode started, String choice) throws Exception {
		String url = started.path("toss").path("authUrl").asString() + "?customerKey="
				+ URLEncoder.encode(started.path("toss").path("customerKey").asString(), StandardCharsets.UTF_8)
				+ "&successUrl=" + URLEncoder.encode("http://localhost:5174/billing/return?checkoutId=x", StandardCharsets.UTF_8)
				+ "&failUrl=" + URLEncoder.encode("http://localhost:5174/billing/fail", StandardCharsets.UTF_8);
		String page = HttpClient.newHttpClient()
			.send(HttpRequest.newBuilder(URI.create(url)).build(), HttpResponse.BodyHandlers.ofString()).body();
		Matcher link = Pattern.compile("id=\"" + choice + "\" href=\"([^\"]+)\"").matcher(page);
		assertThat(link.find()).as(page).isTrue();
		Map<String, String> values = new HashMap<>();
		for (String pair : URI.create(link.group(1).replace("&amp;", "&")).getRawQuery().split("&")) {
			String[] parts = pair.split("=", 2);
			values.put(URLDecoder.decode(parts[0], StandardCharsets.UTF_8), URLDecoder.decode(parts[1], StandardCharsets.UTF_8));
		}
		values.remove("checkoutId");
		return values;
	}

	private void assertFailure(Browser user, String choice, String code) throws Exception {
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String id = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + id + "/confirm", register(started, choice), 202);
		JsonNode failed = awaitStatus(user, id, "failed");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStatus", failed.toString())).isEmpty();
		assertThat(failed.path("checkout").path("failure").path("code").asString()).isEqualTo(code);
		assertThat(failed.path("checkout").path("failure").path("retryable").asBoolean()).isTrue();
	}

	// 결제를 시작하고 카드 등록을 확인한 뒤 구독이 시작될 때까지 기다린다
	@Test
	void renewalsChargeOncePerPeriodCountedFromTheStart() throws Exception {
		Browser user = signup("정기 결제");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		// 처음 시작이 두 달 넘게 전의 31일이고 서버가 그동안 멈춰 결제일을 지났다
		ZoneId seoul = ZoneId.of("Asia/Seoul");
		// DB는 마이크로초까지 두므로 비교할 시각은 초 단위로 둔다
		ZonedDateTime now = ZonedDateTime.now(seoul).withNano(0);
		ZonedDateTime anchor = now.minusMonths(2);
		while (anchor.toLocalDate().lengthOfMonth() != 31) {
			anchor = anchor.minusMonths(1);
		}
		anchor = anchor.withDayOfMonth(31);
		int index = 1;
		while (!anchor.plusMonths(index + 1).isAfter(now)) {
			index++;
		}
		jdbc.sql("""
				UPDATE subscriptions SET billing_anchor = :anchor, period_index = 0, current_period_start = :anchor,
				       current_period_end = :end, next_charge_at = :end
				WHERE id = UUID_TO_BIN(:id)
				""").param("anchor", utc(anchor)).param("end", utc(anchor.plusMonths(1))).param("id", id).update();
		int before = toss.approved();
		// 여러 서버가 한꺼번에 깨어나도 한 번만 결제한다
		List<RenewalService> servers = List.of(renewal(), renewal(), renewal());
		CompletableFuture.allOf(servers.stream().map(server -> CompletableFuture.runAsync(server::poll))
			.toArray(CompletableFuture[]::new)).get(10, TimeUnit.SECONDS);
		String order = "r" + id.replace("-", "") + "-" + index + "-1";
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", order, "done");
		Thread.sleep(1000);
		servers.forEach(RenewalService::stop);
		assertThat(toss.approved()).isEqualTo(before + 1);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?)").param(id)
			.query(Long.class).single()).isEqualTo(2);
		// 지난 기간은 건너뛰고 처음 시작한 날에서 센 기간으로 갱신한다
		JsonNode subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(Instant.parse(subscription.path("currentPeriod").path("start").asString()))
			.isEqualTo(anchor.plusMonths(index).toInstant());
		assertThat(Instant.parse(subscription.path("currentPeriod").path("end").asString()))
			.isEqualTo(anchor.plusMonths(index + 1).toInstant());
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("currentPeriod").path("end").asString());

		// 승인 응답을 잃어도 같은 주문 번호로 찾아 다음 기간을 한 번만 결제한다
		toss.dropNextApprove();
		due(id);
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", "r" + id.replace("-", "") + "-" + (index + 1) + "-1",
				"done");
		assertThat(toss.approved()).isEqualTo(before + 2);
	}

	@Test
	void failedRenewalsRetryEveryThreeDaysThenEndOnFree() throws Exception {
		Browser user = signup("정기 결제 실패");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		toss.failNextApprove(403, "REJECT_CARD_PAYMENT");
		due(id);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "past_due");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("retry").path("attempt").asInt()).isEqualTo(1);
		assertThat(subscription.path("retry").path("maxAttempts").asInt()).isEqualTo(3);
		Instant next = Instant.parse(subscription.path("retry").path("nextAttemptAt").asString());
		assertThat(next).isBetween(Instant.now().plus(Duration.ofDays(3)).minusSeconds(60),
				Instant.now().plus(Duration.ofDays(3)));
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("retry").path("nextAttemptAt").asString());
		// 재시도 중에는 유료 한도를 쓴다
		assertUsage(subscription.path("usage"), "ownedProjects", 0, 3);

		for (int retry = 2; retry <= 4; retry++) {
			toss.failNextApprove(403, "REJECT_CARD_PAYMENT");
			due(id);
			awaitValue("SELECT CAST(retry_count AS CHAR) FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, String.valueOf(retry));
		}
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "expired");
		assertThat(jdbc.sql("""
				SELECT order_id FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND state = 'failed' ORDER BY order_id
				""").param(id).query(String.class).list())
			.containsExactly("r" + id.replace("-", "") + "-1-1", "r" + id.replace("-", "") + "-1-2",
					"r" + id.replace("-", "") + "-1-3", "r" + id.replace("-", "") + "-1-4");
		subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("retry").isNull()).isTrue();
		assertThat(subscription.path("lastEnded").path("reason").asString()).isEqualTo("payment_failed");
		assertUsage(subscription.path("usage"), "ownedProjects", 0, 1);
		user.post("/billing/checkouts", subscribe("basic"), 201);

		// 한 번 실패한 뒤 재시도에서 성공하면 같은 기간으로 active가 된다
		Browser recovered = signup("재시도 성공");
		confirmed(recovered);
		onlyRenew(recovered);
		String second = subscriptionId(recovered);
		toss.failNextApprove(403, "REJECT_CARD_PAYMENT");
		due(second);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", second, "past_due");
		due(second);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", second, "active");
		subscription = recovered.get("/me/subscription");
		assertThat(subscription.path("retry").isNull()).isTrue();
		assertThat(subscription.path("lastEnded").isNull()).isTrue();
		assertThat(jdbc.sql("SELECT period_index FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(second).query(Integer.class)
			.single()).isEqualTo(1);
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("currentPeriod").path("end").asString());

		// 재시도 중에 서버가 그 기간을 넘겨 멈췄으면 지난 기간은 결제하지 않고 지금이 든 기간을 한 번 결제한다
		Browser stalled = signup("재시도 중 중단");
		confirmed(stalled);
		onlyRenew(stalled);
		String third = subscriptionId(stalled);
		toss.failNextApprove(403, "REJECT_CARD_PAYMENT");
		due(third);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", third, "past_due");
		ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0);
		ZonedDateTime anchor = now.minusMonths(2).minusDays(5);
		int index = 1;
		while (!anchor.plusMonths(index + 1).isAfter(now)) {
			index++;
		}
		jdbc.sql("UPDATE subscriptions SET billing_anchor = ? WHERE id = UUID_TO_BIN(?)").params(utc(anchor), third).update();
		int before = toss.approved();
		due(third);
		String order = "r" + third.replace("-", "") + "-" + index + "-1";
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", order, "done");
		Thread.sleep(1000);
		assertThat(toss.approved()).isEqualTo(before + 1);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE order_id = ?")
			.param("r" + third.replace("-", "") + "-1-2").query(Long.class).single()).isZero();
		subscription = stalled.get("/me/subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(subscription.path("retry").isNull()).isTrue();
		assertThat(Instant.parse(subscription.path("currentPeriod").path("end").asString()))
			.isEqualTo(anchor.plusMonths(index + 1).toInstant());
	}

	@Test
	void pendingRenewalsFromAnEndedPeriodAreSkipped() throws Exception {
		// 결제 기록을 만든 뒤 승인 전에 서버가 멈추고 그 기간이 지나 다시 올라온 경우
		Browser user = signup("승인 전 중단");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		ZonedDateTime now = ZonedDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0);
		ZonedDateTime anchor = now.minusMonths(2).minusDays(5);
		int index = 1;
		while (!anchor.plusMonths(index + 1).isAfter(now)) {
			index++;
		}
		String stale = "r" + id.replace("-", "") + "-1-1";
		jdbc.sql("""
				UPDATE subscriptions SET billing_anchor = :anchor, period_index = 1, current_period_start = :start,
				       current_period_end = :end, next_charge_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("anchor", utc(anchor)).param("start", utc(anchor.plusMonths(1))).param("end", utc(anchor.plusMonths(2)))
			.param("id", id).update();
		int before = toss.approved();
		jdbc.sql("""
				INSERT INTO billing_transactions (id, user_id, subscription_id, provider, order_id, kind, state, amount_minor,
				                                  currency, occurred_at, next_attempt_at, attempts, lease_expires_at, test_mode)
				SELECT UUID_TO_BIN(UUID()), user_id, id, 'toss', ?, 'charge', 'pending', amount_minor, 'KRW',
				       UTC_TIMESTAMP(6), UTC_TIMESTAMP(6), 1, UTC_TIMESTAMP(6) - INTERVAL 1 MINUTE, TRUE
				FROM subscriptions WHERE id = UUID_TO_BIN(?)
				""").params(stale, id).update();
		String order = "r" + id.replace("-", "") + "-" + index + "-1";
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", order, "done");
		Thread.sleep(1000);
		assertThat(toss.approved()).isEqualTo(before + 1);
		assertThat(toss.approved(stale)).isFalse();
		assertThat(jdbc.sql("SELECT CONCAT(state, ' ', failure_code) FROM billing_transactions WHERE order_id = ?").param(stale)
			.query(String.class).single()).isEqualTo("failed BILLING_PERIOD_ENDED");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(Instant.parse(subscription.path("currentPeriod").path("end").asString()))
			.isEqualTo(anchor.plusMonths(index + 1).toInstant());
	}

	@Test
	void canceledSubscriptionsKeepThePlanUntilThePeriodEndsWithoutCharging() throws Exception {
		Browser user = signup("해지 예약");
		assertCode(user.request("POST", "/me/subscription/cancel", null, 409, UUID.randomUUID().toString()),
				"BILLING_SUBSCRIPTION_NOT_ACTIVE");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		int before = toss.approved();
		assertCode(user.request("POST", "/me/subscription/cancel", null, 400), "IDEMPOTENCY_KEY_REQUIRED");

		String key = UUID.randomUUID().toString();
		JsonNode canceled = user.request("POST", "/me/subscription/cancel", null, 200, key);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/SubscriptionReply", canceled.toString())).isEmpty();
		JsonNode subscription = canceled.path("subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("cancelAtPeriodEnd").asBoolean()).isTrue();
		assertThat(subscription.path("nextChargeAt").isNull()).isTrue();
		assertUsage(subscription.path("usage"), "ownedProjects", 0, 3);
		// 같은 키는 저장한 응답이다
		assertThat(user.request("POST", "/me/subscription/cancel", null, 200, key)).isEqualTo(canceled);

		subscription = user.request("POST", "/me/subscription/resume", null, 200, UUID.randomUUID().toString()).path("subscription");
		assertThat(subscription.path("cancelAtPeriodEnd").asBoolean()).isFalse();
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("currentPeriod").path("end").asString());

		user.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString());
		due(id);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "canceled");
		assertThat(toss.approved()).isEqualTo(before);
		subscription = user.get("/me/subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("lastEnded").path("reason").asString()).isEqualTo("canceled");
		assertCode(user.request("POST", "/me/subscription/resume", null, 409, UUID.randomUUID().toString()),
				"BILLING_SUBSCRIPTION_NOT_ACTIVE");

		// 기간이 끝났는데 작업기가 아직 끝내지 않은 해지 예약도 되돌리지 않는다
		Browser late = signup("늦은 되돌리기");
		confirmed(late);
		onlyRenew(late);
		String lateId = subscriptionId(late);
		late.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString());
		jdbc.sql("""
				UPDATE subscriptions SET current_period_end = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND, next_charge_at = NULL
				WHERE id = UUID_TO_BIN(?)
				""").param(lateId).update();
		assertCode(late.request("POST", "/me/subscription/resume", null, 409, UUID.randomUUID().toString()),
				"BILLING_SUBSCRIPTION_NOT_ACTIVE");
		assertThat(jdbc.sql("SELECT cancel_at_period_end FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(lateId)
			.query(Boolean.class).single()).isTrue();
	}

	@Test
	void cancelingWhileRetryingEndsNow() throws Exception {
		// 대역의 정기 결제 거절 카드는 첫 결제는 승인하고 정기 결제만 거절한다
		Browser user = signup("재시도 중 해지");
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String checkout = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "renewal-decline"), 202);
		awaitStatus(user, checkout, "succeeded");
		onlyRenew(user);
		String id = subscriptionId(user);
		due(id);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "past_due");
		assertThat(jdbc.sql("SELECT failure_code FROM billing_transactions WHERE order_id = ?")
			.param("r" + id.replace("-", "") + "-1-1").query(String.class).single()).isEqualTo("BILLING_CARD_DECLINED");
		int before = toss.approved();
		Instant asked = Instant.now();
		JsonNode subscription = user.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString())
			.path("subscription");
		// 결제되지 않은 새 기간이라 기간 끝까지 두지 않고 바로 끝낸다
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("lastEnded").path("reason").asString()).isEqualTo("canceled");
		Instant ended = Instant.parse(subscription.path("lastEnded").path("at").asString());
		assertThat(ended).isBetween(asked.minusSeconds(5), Instant.now());
		assertThat(jdbc.sql("SELECT current_period_end > ended_at FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id)
			.query(Boolean.class).single()).isTrue();
		Thread.sleep(1000);
		assertThat(toss.approved()).isEqualTo(before);
	}

	@Test
	void upgradesChargeTheProratedDifferenceOnce() throws Exception {
		Browser user = signup("상위 변경");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		// 기간 중간으로 옮겨 남은 일수를 정한다
		ZonedDateTime start = ZonedDateTime.now(ZoneId.of("Asia/Seoul")).withNano(0).minusDays(10).minusHours(1);
		ZonedDateTime end = start.plusMonths(1);
		jdbc.sql("""
				UPDATE subscriptions SET billing_anchor = :start, current_period_start = :start, current_period_end = :end,
				       next_charge_at = :end
				WHERE id = UUID_TO_BIN(:id)
				""").param("start", utc(start)).param("end", utc(end)).param("id", id).update();
		long periodDays = ChronoUnit.DAYS.between(start, end);
		long remainingDays = ChronoUnit.DAYS.between(ZonedDateTime.now(ZoneId.of("Asia/Seoul")), end) + 1;
		long due = 4000 * remainingDays / periodDays;

		JsonNode quote = user.get("/billing/upgrade-quote?planKey=pro");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/UpgradeQuote", quote.toString())).isEmpty();
		assertThat(quote.path("amountDiffMinor").asLong()).isEqualTo(4000);
		assertThat(quote.path("periodDays").asLong()).isEqualTo(periodDays);
		assertThat(quote.path("remainingDays").asLong()).isEqualTo(remainingDays);
		assertThat(quote.path("amountDueMinor").asLong()).isEqualTo(due);
		assertThat(quote.path("usageAfter").path("ownedProjects").path("limit").isNull()).isTrue();
		assertCode(user.request("GET", "/billing/upgrade-quote?planKey=basic", null, 422), "VALIDATION_FAILED");
		assertCode(user.post("/billing/checkouts", upgrade("pro", due + 1), 409), "VERSION_CONFLICT");
		assertCode(user.post("/billing/checkouts", with(upgrade("pro", due), "planVersion", "old"), 409), "VERSION_CONFLICT");

		// 승인이 늦어도 연달아 누른 요청은 결제를 새로 열지 않는다
		int before = toss.approved();
		toss.delayNextApprove(Duration.ofSeconds(2), false);
		String key = UUID.randomUUID().toString();
		JsonNode started = user.request("POST", "/billing/checkouts", upgrade("pro", due), 202, key);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStatus", started.toString())).isEmpty();
		assertThat(started.path("checkout").path("kind").asString()).isEqualTo("upgrade");
		assertThat(started.path("checkout").path("amountMinor").asLong()).isEqualTo(due);
		assertThat(user.request("POST", "/billing/checkouts", upgrade("pro", due), 202, key)).isEqualTo(started);
		assertCode(user.post("/billing/checkouts", upgrade("pro", due), 409), "BILLING_CHECKOUT_IN_PROGRESS");
		// 결제가 확인되기 전에는 요금제가 그대로다
		assertThat(user.get("/me/subscription").path("planKey").asString()).isEqualTo("basic");

		JsonNode done = awaitStatus(user, started.path("checkout").path("id").asString(), "succeeded");
		assertThat(toss.approved()).isEqualTo(before + 1);
		JsonNode subscription = done.path("subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("pro");
		assertThat(Instant.parse(subscription.path("currentPeriod").path("end").asString())).isEqualTo(end.toInstant());
		assertThat(Instant.parse(subscription.path("nextChargeAt").asString())).isEqualTo(end.toInstant());
		assertThat(jdbc.sql("SELECT CONCAT(amount_minor, ' ', state) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)")
			.param(started.path("checkout").path("id").asString()).query(String.class).single()).isEqualTo(due + " done");
		assertThat(jdbc.sql("SELECT amount_minor FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id).query(Long.class)
			.single()).isEqualTo(7500);
		assertCode(user.post("/billing/checkouts", upgrade("pro", due), 422), "VALIDATION_FAILED");
	}

	@Test
	void upgradeQuotesCountAPartOfADayAsAWholeDay() throws Exception {
		Browser user = signup("상위 견적 올림");
		confirmed(user);
		onlyRenew(user);
		// 하루와 1초 미만이 남으면 이틀로 센다
		Instant end = Instant.now().truncatedTo(ChronoUnit.MICROS).plus(Duration.ofDays(1)).plusMillis(800);
		ZonedDateTime start = end.atZone(ZoneId.of("Asia/Seoul")).minusMonths(1);
		jdbc.sql("""
				UPDATE subscriptions SET billing_anchor = :start, current_period_start = :start, current_period_end = :end,
				       next_charge_at = :end
				WHERE id = UUID_TO_BIN(:id)
				""").param("start", utc(start)).param("end", utc(end.atZone(ZoneId.of("Asia/Seoul"))))
			.param("id", subscriptionId(user)).update();
		JsonNode quote = user.get("/billing/upgrade-quote?planKey=pro");
		long periodDays = ChronoUnit.DAYS.between(start, end.atZone(ZoneId.of("Asia/Seoul")));
		// 요청이 늦어 하루 경계를 넘겼으면 하루로 센다
		long expected = Instant.now().isBefore(end.minus(Duration.ofDays(1))) ? 2 : 1;
		assertThat(quote.path("remainingDays").asLong()).isEqualTo(expected);
		assertThat(quote.path("amountDueMinor").asLong()).isEqualTo(4000 * expected / periodDays);
	}

	@Test
	void renewalsWaitForAnUpgradeInProgress() throws Exception {
		// 상위 변경 승인이 늦어지는 사이 결제일이 지나도 정기 결제는 그 결과를 기다려 새 요금제 금액으로 결제한다
		Browser user = signup("상위 변경 중 결제일");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		long due = user.get("/billing/upgrade-quote?planKey=pro").path("amountDueMinor").asLong();
		int before = toss.approved();
		toss.delayNextApprove(Duration.ofSeconds(3), false);
		JsonNode started = user.post("/billing/checkouts", upgrade("pro", due), 202);
		due(id);
		String renewal = "r" + id.replace("-", "") + "-1-1";
		Thread.sleep(1500);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE order_id = ?").param(renewal).query(Long.class)
			.single()).isZero();
		awaitStatus(user, started.path("checkout").path("id").asString(), "succeeded");
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", renewal, "done");
		assertThat(jdbc.sql("SELECT amount_minor FROM billing_transactions WHERE order_id = ?").param(renewal)
			.query(Long.class).single()).isEqualTo(7500);
		assertThat(toss.approved()).isEqualTo(before + 2);
		assertThat(user.get("/me/subscription").path("planKey").asString()).isEqualTo("pro");
	}

	@Test
	void declinedUpgradesKeepThePlan() throws Exception {
		Browser user = signup("상위 변경 거절");
		confirmed(user);
		onlyRenew(user);
		long due = user.get("/billing/upgrade-quote?planKey=pro").path("amountDueMinor").asLong();
		toss.failNextApprove(403, "REJECT_CARD_PAYMENT");
		JsonNode started = user.post("/billing/checkouts", upgrade("pro", due), 202);
		JsonNode failed = awaitStatus(user, started.path("checkout").path("id").asString(), "failed");
		assertThat(failed.path("checkout").path("failure").path("code").asString()).isEqualTo("BILLING_CARD_DECLINED");
		assertThat(user.get("/me/subscription").path("planKey").asString()).isEqualTo("basic");

		// 토스에서 빌링키가 지워졌으면 결제하지 않는다
		jdbc.sql("UPDATE billing_customers SET billing_key_hash = NULL, billing_key_ciphertext = NULL WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).update();
		assertCode(user.post("/billing/checkouts", upgrade("pro", due), 409), "BILLING_PAYMENT_METHOD_REQUIRED");
	}

	@Test
	void downgradesApplyFromTheNextRenewal() throws Exception {
		Browser user = signup("하위 변경");
		confirmed(user, "pro");
		onlyRenew(user);
		String id = subscriptionId(user);
		assertCode(user.post("/me/subscription/downgrade", downgrade("free"), 422), "VALIDATION_FAILED");
		assertCode(user.post("/me/subscription/downgrade", downgrade("pro"), 422), "VALIDATION_FAILED");
		assertCode(user.post("/me/subscription/downgrade", with(downgrade("basic"), "planVersion", "old"), 409),
				"VERSION_CONFLICT");

		JsonNode scheduled = user.post("/me/subscription/downgrade", downgrade("basic"), 200);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/SubscriptionReply", scheduled.toString())).isEmpty();
		JsonNode subscription = scheduled.path("subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("pro");
		assertThat(subscription.path("pendingPlan").path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("pendingPlan").path("effectiveAt").asString())
			.isEqualTo(subscription.path("currentPeriod").path("end").asString());
		assertThat(user.request("DELETE", "/me/subscription/downgrade", null, 200, UUID.randomUUID().toString())
			.path("subscription").path("pendingPlan").isNull()).isTrue();

		// 해지를 예약하면 하위 예약은 적용되지 않고 되돌리면 다시 보인다
		user.post("/me/subscription/downgrade", downgrade("basic"), 200);
		assertThat(user.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString())
			.path("subscription").path("pendingPlan").isNull()).isTrue();
		assertThat(user.request("POST", "/me/subscription/resume", null, 200, UUID.randomUUID().toString())
			.path("subscription").path("pendingPlan").path("planKey").asString()).isEqualTo("basic");

		due(id);
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", "r" + id.replace("-", "") + "-1-1", "done");
		assertThat(jdbc.sql("SELECT amount_minor FROM billing_transactions WHERE order_id = ?")
			.param("r" + id.replace("-", "") + "-1-1").query(Long.class).single()).isEqualTo(3500);
		subscription = user.get("/me/subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("pendingPlan").isNull()).isTrue();
		assertUsage(subscription.path("usage"), "ownedProjects", 0, 3);
		assertThat(jdbc.sql("SELECT amount_minor FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id).query(Long.class)
			.single()).isEqualTo(3500);
	}

	private static Map<String, Object> upgrade(String planKey, long expected) {
		Map<String, Object> body = new HashMap<>();
		body.put("kind", "upgrade");
		body.put("planKey", planKey);
		body.put("planVersion", "2026-12-draft");
		body.put("expectedAmountMinor", expected);
		return body;
	}

	private static Map<String, Object> downgrade(String planKey) {
		Map<String, Object> body = new HashMap<>();
		body.put("planKey", planKey);
		body.put("planVersion", "2026-12-draft");
		return body;
	}

	@Test
	void abortedPaymentsFoundByOrderFailTheCheckout() throws Exception {
		// 승인 응답을 잃은 사이 토스에서 결제가 중단으로 끝나면 기다리지 않고 실패로 끝낸다
		Browser user = signup("승인 중단");
		toss.delayNextApprove(Duration.ofMillis(1500), true);
		String orderId = confirmAsync(user);
		toss.changeStatus(orderId, "ABORTED");
		String checkout = jdbc.sql("SELECT BIN_TO_UUID(id) FROM checkout_sessions WHERE order_id = ?").param(orderId)
			.query(String.class).single();
		JsonNode status = awaitStatus(user, checkout, "failed");
		assertThat(status.path("checkout").path("failure").path("code").asString()).isEqualTo("BILLING_PAYMENT_FAILED");
		assertThat(user.get("/me/subscription").path("status").asString()).isEqualTo("free");
	}

	private RenewalService renewal() {
		return new RenewalService(jdbc, Clock.systemUTC(), billing, tossClient, transactions, Duration.ofMillis(300));
	}

	// 다른 테스트와 이전 실행이 남긴 구독이 결제 대역의 다음 응답을 쓰지 않게 한다
	private void onlyRenew(Browser user) {
		jdbc.sql("UPDATE subscriptions SET next_charge_at = NULL WHERE user_id <> UUID_TO_BIN(?)").param(user.userId).update();
	}

	private String subscriptionId(Browser user) {
		return jdbc.sql("SELECT BIN_TO_UUID(id) FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
	}

	// 결제일이 지난 것처럼 다음 결제 시각을 당긴다
	private void due(String subscription) {
		jdbc.sql("UPDATE subscriptions SET next_charge_at = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = UUID_TO_BIN(?)")
			.param(subscription).update();
	}

	private static LocalDateTime utc(ZonedDateTime time) {
		return LocalDateTime.ofInstant(time.toInstant(), ZoneOffset.UTC);
	}

	@Test
	void webhooksNeedARecentTossSignature() throws Exception {
		String body = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\"fake_bk_none\"}}";
		String now = now(Duration.ZERO);
		assertThat(webhook(body, now, null).statusCode()).isEqualTo(401);
		assertThat(webhook(body, now, "v1:" + Base64.getEncoder().encodeToString(new byte[32])).statusCode()).isEqualTo(401);
		assertThat(webhook(body.replace("none", "other"), now, sign(body, now)).statusCode()).isEqualTo(401);
		String old = now(Duration.ofMinutes(-6));
		assertThat(webhook(body, old, sign(body, old)).statusCode()).isEqualTo(401);
		assertThat(webhook(body, null, sign(body, now)).statusCode()).isEqualTo(401);
		// 서명이 여러 개면 하나만 맞으면 된다
		assertThat(webhook(body, now, "v1:" + Base64.getEncoder().encodeToString(new byte[32]) + "," + sign(body, now))
			.statusCode()).isEqualTo(200);
		assertThat(webhook("{", now, sign("{", now)).statusCode()).isEqualTo(400);
		String large = " ".repeat(BillingWebhookService.MAX_BODY + 1);
		assertThat(webhook(large, now, sign(large, now)).statusCode()).isEqualTo(413);
		// 보안 키가 없으면 받지 않는다
		var keyless = new BillingWebhookService(jdbc, json, Clock.systemUTC(), billing, null, null, Duration.ZERO, "");
		assertThatThrownBy(() -> keyless.receive(sign(body, now), now, body.getBytes(StandardCharsets.UTF_8)))
			.isInstanceOfSatisfying(ApiException.class, ex -> assertThat(ex.code()).isEqualTo(ErrorCode.SERVICE_UNAVAILABLE));
	}

	@Test
	void deletedBillingKeysRemoveThePaymentMethodOnce() throws Exception {
		Browser user = signup("빌링키 삭제");
		String customerKey = confirmed(user);
		assertThat(user.get("/me/subscription").path("paymentMethod").isNull()).isFalse();
		String body = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\""
				+ toss.billingKey(customerKey) + "\"}}";
		assertThat(signed(body).statusCode()).isEqualTo(200);
		assertThat(signed(body).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + body), "processed");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(subscription.path("paymentMethod").isNull()).isTrue();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_webhook_inbox WHERE event_key = ?").param(sha256("body:" + body))
			.query(Long.class).single()).isEqualTo(1);
	}

	@Test
	void deletionsBeforeTheKeyIsStoredAreAppliedLater() throws Exception {
		Browser user = signup("발급 전 삭제");
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String customerKey = started.path("toss").path("customerKey").asString();
		// 토스는 발급을 마쳤지만 응답이 늦어 아직 저장하지 않은 사이에 삭제 웹훅이 온다
		toss.delayNext(Duration.ofSeconds(3));
		user.request("POST", "/billing/checkouts/" + started.path("checkout").path("id").asString() + "/confirm",
				register(started, "success"), 202);
		long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (toss.billingKey(customerKey) == null && System.nanoTime() < until) {
			Thread.sleep(50);
		}
		String body = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\""
				+ toss.billingKey(customerKey) + "\"}}";
		assertThat(signed(body).statusCode()).isEqualTo(200);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_customers WHERE customer_key = ? AND billing_key_hash IS NOT NULL")
			.param(customerKey).query(Long.class).single()).isZero();
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + body), "processed");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_customers WHERE customer_key = ? AND billing_key_hash IS NOT NULL")
			.param(customerKey).query(Long.class).single()).isZero();
		assertThat(user.get("/me/subscription").path("paymentMethod").isNull()).isTrue();
	}

	@Test
	void paymentWebhooksFollowTheCurrentTossState() throws Exception {
		Browser user = signup("결제 상태 변경");
		confirmed(user);
		String orderId = jdbc.sql("SELECT order_id FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		String paymentKey = toss.changeStatus(orderId, "PARTIAL_CANCELED");
		String partial = paymentEvent(paymentKey, "PARTIAL_CANCELED");
		assertThat(signed(partial).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + partial), "processed");
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ?", paymentKey, "partial_canceled");

		// 늦게 온 앞 상태 웹훅도 토스의 지금 상태로 맞추고 뒤로 돌아가지 않는다
		toss.changeStatus(orderId, "CANCELED");
		String done = paymentEvent(paymentKey, "DONE");
		assertThat(signed(done).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + done), "processed");
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ?", paymentKey, "canceled");
		assertThat(signed(partial).statusCode()).isEqualTo(200);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_webhook_inbox WHERE payment_key = ?").param(paymentKey)
			.query(Long.class).single()).isEqualTo(2);

		// 결제 기록이 없으면 토스를 부르지 않고 한동안 다시 찾는다
		String unknown = paymentEvent("fake_pk_unknown_" + UUID.randomUUID(), "DONE");
		assertThat(signed(unknown).statusCode()).isEqualTo(200);
		awaitValue("SELECT error_code FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + unknown),
				"TRANSACTION_NOT_FOUND");
		assertThat(jdbc.sql("SELECT state FROM billing_webhook_inbox WHERE event_key = ?").param(sha256("body:" + unknown))
			.query(String.class).single()).isEqualTo("received");
	}

	@Test
	void webhooksBeforeTheApprovalIsStoredAreAppliedLater() throws Exception {
		// 승인 응답이 늦는 사이 토스에서 결제가 취소되고 그 웹훅이 먼저 온다
		Browser canceled = signup("저장 전 취소");
		toss.delayNextApprove(Duration.ofMillis(1500), false);
		String orderId = confirmAsync(canceled);
		String paymentKey = toss.changeStatus(orderId, "CANCELED");
		String event = paymentEvent(paymentKey, "CANCELED");
		assertThat(signed(event).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + event), "processed");
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ?", paymentKey, "canceled");

		// 승인 응답을 잃고 결과를 확인하는 사이 빌링키가 지워져도 주문 조회로 결제를 찾아 구독을 시작한다
		Browser deleted = signup("확인 중 삭제");
		toss.delayNextApprove(Duration.ofMillis(1500), true);
		confirmAsync(deleted);
		String customerKey = jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)")
			.param(deleted.userId).query(String.class).single();
		String body = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\""
				+ toss.billingKey(customerKey) + "\"}}";
		assertThat(signed(body).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + body), "processed");
		String checkout = jdbc.sql("SELECT BIN_TO_UUID(id) FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)")
			.param(deleted.userId).query(String.class).single();
		JsonNode status = awaitStatus(deleted, checkout, "succeeded");
		assertThat(status.path("subscription").path("status").asString()).isEqualTo("active");
		assertThat(status.path("subscription").path("paymentMethod").isNull()).isTrue();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(deleted.userId).query(Long.class).single()).isEqualTo(1);
	}

	// 확인을 보내고 토스가 승인을 처리할 때까지만 기다린다. 승인 응답은 아직 저장되지 않았다
	private String confirmAsync(Browser user) throws Exception {
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		user.request("POST", "/billing/checkouts/" + started.path("checkout").path("id").asString() + "/confirm",
				register(started, "success"), 202);
		String orderId = jdbc.sql("SELECT order_id FROM checkout_sessions WHERE id = UUID_TO_BIN(?)")
			.param(started.path("checkout").path("id").asString()).query(String.class).single();
		long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
		while (!toss.approved(orderId) && System.nanoTime() < until) {
			Thread.sleep(20);
		}
		assertThat(toss.approved(orderId)).isTrue();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE order_id = ?").param(orderId).query(Long.class)
			.single()).isZero();
		return orderId;
	}

	private static String paymentEvent(String paymentKey, String status) {
		return "{\"eventType\":\"PAYMENT_STATUS_CHANGED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"paymentKey\":\""
				+ paymentKey + "\",\"status\":\"" + status + "\",\"totalAmount\":3500}}";
	}

	private HttpResponse<byte[]> signed(String body) throws Exception {
		String now = now(Duration.ZERO);
		return webhook(body, now, sign(body, now));
	}

	private HttpResponse<byte[]> webhook(String body, String time, String signature) throws Exception {
		Map<String, String> headers = new HashMap<>();
		headers.put("Content-Type", "application/json");
		if (time != null) {
			headers.put("tosspayments-webhook-transmission-time", time);
		}
		if (signature != null) {
			headers.put("tosspayments-webhook-signature", signature);
		}
		return new Browser().raw("POST", "/v1/billing/webhooks/toss", body.getBytes(StandardCharsets.UTF_8), headers);
	}

	private static String now(Duration shift) {
		return OffsetDateTime.now(ZoneOffset.ofHours(9)).plus(shift).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
	}

	private static String sign(String body, String time) throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(SECURITY_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		return "v1:" + Base64.getEncoder().encodeToString(mac.doFinal((body + ":" + time).getBytes(StandardCharsets.UTF_8)));
	}

	private static byte[] sha256(String value) throws Exception {
		return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
	}

	private void awaitValue(String sql, Object param, String expected) throws Exception {
		long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		String value = jdbc.sql(sql).param(param).query(String.class).optional().orElse(null);
		while (!expected.equals(value) && System.nanoTime() < until) {
			Thread.sleep(100);
			value = jdbc.sql(sql).param(param).query(String.class).optional().orElse(null);
		}
		assertThat(value).isEqualTo(expected);
	}

	private String confirmed(Browser user) throws Exception {
		return confirmed(user, "basic");
	}

	private String confirmed(Browser user, String planKey) throws Exception {
		JsonNode started = user.post("/billing/checkouts", subscribe(planKey), 201);
		String id = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + id + "/confirm", register(started, "success"), 202);
		awaitStatus(user, id, "succeeded");
		return started.path("toss").path("customerKey").asString();
	}

	private JsonNode awaitStatus(Browser user, String id, String status) throws Exception {
		long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		JsonNode current = user.get("/billing/checkouts/" + id);
		while (!current.path("checkout").path("status").asString().equals(status) && System.nanoTime() < until) {
			Thread.sleep(100);
			current = user.get("/billing/checkouts/" + id);
		}
		assertThat(current.path("checkout").path("status").asString()).isEqualTo(status);
		return current;
	}

	private static TossFake startToss() {
		try {
			return TossFake.start(0, SECRET_KEY);
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}

	private void assertRefused(Runnable request, String metric, long limit) {
		assertThatThrownBy(request::run).isInstanceOfSatisfying(ApiException.class, ex -> {
			assertThat(ex.code()).isEqualTo(ErrorCode.USAGE_LIMIT_EXCEEDED);
			assertThat(ex.details()).containsEntry("metric", metric).containsEntry("limit", limit)
				.containsEntry("used", limit).containsEntry("resetsAt", billing.period().end())
				.containsEntry("planKey", "free");
		});
	}

	// 프로젝트 수와 용량은 다시 채워지지 않아 resetsAt이 null이다
	private static void assertError(JsonNode error, String metric, long limit, long used) {
		assertError(error, metric, limit, used, "free");
	}

	private static void assertError(JsonNode error, String metric, long limit, long used, String planKey) {
		assertThat(error.path("code").asString()).isEqualTo("USAGE_LIMIT_EXCEEDED");
		assertThat(error.path("metric").asString()).isEqualTo(metric);
		assertThat(error.path("limit").asLong()).isEqualTo(limit);
		assertThat(error.path("used").asLong()).isEqualTo(used);
		assertThat(error.path("resetsAt").isNull()).isTrue();
		assertThat(error.path("planKey").asString()).isEqualTo(planKey);
	}

	private long jobCount(UUID requester, String type) {
		return jdbc.sql("SELECT COUNT(*) FROM jobs WHERE requester_id = UUID_TO_BIN(?) AND type = ?")
			.params(requester.toString(), type).query(Long.class).single();
	}

	private void setStatus(String job, String status) {
		jdbc.sql("UPDATE jobs SET status = ? WHERE id = UUID_TO_BIN(?)").params(status, job).update();
	}

	@Test
	void cardChangesReplaceTheKeyOnlyAfterIssuingAndDeleteTheOldOne() throws Exception {
		Browser user = signup("결제 수단 변경");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		String customerKey = jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		String oldKey = toss.billingKey(customerKey);
		byte[] oldHash = hash(user);

		// 새 카드 등록이 실패하면 이전 카드를 그대로 쓴다
		JsonNode refused = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String refusedId = refused.path("checkout").path("id").asString();
		toss.failNext(403, "REJECT_CARD_COMPANY");
		user.request("POST", "/billing/checkouts/" + refusedId + "/confirm", register(refused, "success"), 202);
		awaitStatus(user, refusedId, "failed");
		assertThat(hash(user)).isEqualTo(oldHash);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_key_deletions WHERE billing_key_hash = ?").param(oldHash)
			.query(Long.class).single()).isZero();

		String key = UUID.randomUUID().toString();
		JsonNode started = user.request("POST", "/billing/checkouts", Map.of("kind", "card_change"), 201, key);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStart", started.toString())).isEmpty();
		assertThat(started.path("checkout").path("kind").asString()).isEqualTo("card_change");
		assertThat(started.path("checkout").path("amountMinor").asLong()).isZero();
		assertThat(user.request("POST", "/billing/checkouts", Map.of("kind", "card_change"), 201, key)).isEqualTo(started);
		String checkout = started.path("checkout").path("id").asString();
		assertThat(user.post("/billing/checkouts", Map.of("kind", "card_change"), 200).path("checkout").path("id").asString())
			.isEqualTo(checkout);
		// 지우기가 한 번 실패해도 다시 시도한다
		toss.failNextDelete(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		int approved = toss.approved();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/CheckoutStatus", done.toString())).isEmpty();
		assertThat(done.path("checkout").path("failure").isNull()).isTrue();
		assertThat(done.path("subscription").path("status").asString()).isEqualTo("active");
		assertThat(done.path("subscription").path("paymentMethod").isNull()).isFalse();
		assertThat(toss.approved()).isEqualTo(approved);
		assertThat(hash(user)).isNotEqualTo(oldHash).isEqualTo(sha256(toss.billingKey(customerKey)));
		awaitValue("SELECT state FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)", user.userId, "done");
		assertThat(toss.deleted(oldKey)).isTrue();
		assertThat(jdbc.sql("SELECT CONCAT(attempts, ' ', billing_key_ciphertext IS NULL) FROM billing_key_deletions WHERE billing_key_hash = ?")
			.param(oldHash).query(String.class).single()).isEqualTo("2 1");

		// 토스가 보낸 이전 빌링키 삭제 웹훅은 다시 찾지 않고 끝난다
		String event = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\""
				+ oldKey + "\"}}";
		assertThat(signed(event).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + event), "processed");
		assertThat(hash(user)).isEqualTo(sha256(toss.billingKey(customerKey)));

		// 다음 정기 결제는 새 빌링키로 나간다
		due(id);
		String order = "r" + id.replace("-", "") + "-1-1";
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", order, "done");
		assertThat(toss.chargedWith(order)).isEqualTo(toss.billingKey(customerKey)).isNotEqualTo(oldKey);
	}

	@Test
	void renewalsUseTheNewCardEvenIfTheOldKeyCannotBeDeleted() throws Exception {
		Browser user = signup("이전 빌링키 삭제 실패");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		String customerKey = jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		String oldKey = toss.billingKey(customerKey);
		toss.failNextDelete(403, "FORBIDDEN_REQUEST");
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		awaitStatus(user, checkout, "succeeded");
		awaitValue("SELECT CONCAT(state, ' ', failure_code) FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)", user.userId,
				"failed FORBIDDEN_REQUEST");
		assertThat(toss.deleted(oldKey)).isFalse();
		// 이전 빌링키가 토스에 남아 있어도 정기 결제는 새 빌링키로 나간다
		due(id);
		String order = "r" + id.replace("-", "") + "-1-1";
		awaitValue("SELECT state FROM billing_transactions WHERE order_id = ?", order, "done");
		assertThat(toss.chargedWith(order)).isEqualTo(toss.billingKey(customerKey)).isNotEqualTo(oldKey);
	}

	@Test
	void retriesWaitForACardChargeInProgress() throws Exception {
		Browser user = signup("카드 변경 중 재시도 시각");
		String id = retrying(user);
		int approved = toss.approved();
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		// 새 카드로 바로 하는 결제의 응답이 늦는 동안 재시도 시각이 된다
		toss.delayNextApprove(Duration.ofSeconds(2), false);
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		awaitValue("SELECT step FROM checkout_sessions WHERE id = UUID_TO_BIN(?)", checkout, "approve");
		jdbc.sql("UPDATE subscriptions SET next_charge_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?)").param(id).update();
		awaitStatus(user, checkout, "succeeded");
		assertThat(toss.approved()).isEqualTo(approved + 1);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge' AND order_id LIKE 'r%'")
			.param(id).query(Long.class).single()).isEqualTo(1);
		assertThat(jdbc.sql("SELECT CONCAT(status, ' ', retry_count, ' ', next_charge_at = current_period_end) FROM subscriptions WHERE id = UUID_TO_BIN(?)")
			.param(id).query(String.class).single()).isEqualTo("active 0 1");
	}

	@Test
	void cardChangesDoNotChargeWhileARetryIsInProgress() throws Exception {
		Browser user = signup("재시도 중 카드 변경 겹침");
		String id = retrying(user);
		int approved = toss.approved();
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		// 정기 결제 재시도의 응답이 늦는 동안 카드를 바꾼다
		toss.delayNextApprove(Duration.ofSeconds(2), false);
		jdbc.sql("UPDATE subscriptions SET next_charge_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?)").param(id).update();
		awaitValue("SELECT state FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge' AND state = 'pending'",
				id, "pending");
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		// 처리 중인 재시도에 맡기고 바로 결제하지 않는다. 그 재시도는 먼저 읽은 이전 카드라 거절된다
		assertThat(done.path("checkout").path("amountMinor").asLong()).isZero();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)").param(checkout)
			.query(Long.class).single()).isZero();
		String retried = "SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge' AND state = 'failed'";
		awaitValue("SELECT CAST((" + retried + ") AS CHAR)", id, "2");
		assertThat(toss.approved()).isEqualTo(approved);
		assertThat(jdbc.sql("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id).query(String.class).single())
			.isEqualTo("past_due");

		// 다음 재시도는 새 카드로 한 번 결제된다
		jdbc.sql("UPDATE subscriptions SET next_charge_at = UTC_TIMESTAMP(6) WHERE id = UUID_TO_BIN(?)").param(id).update();
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "active");
		assertThat(toss.approved()).isEqualTo(approved + 1);
		String customerKey = jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		String order = jdbc.sql("SELECT order_id FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge' AND state = 'done' AND order_id LIKE 'r%'")
			.param(id).query(String.class).single();
		assertThat(toss.chargedWith(order)).isEqualTo(toss.billingKey(customerKey));
	}

	@Test
	void cancelingWhileTheNewCardIsChargedWaitsForTheResult() throws Exception {
		// 승인되면 결제한 기간은 쓰고 기간 끝에 끝난다
		Browser user = signup("카드 결제 중 해지");
		String id = retrying(user);
		int approved = toss.approved();
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		toss.delayNextApprove(Duration.ofSeconds(2), false);
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		awaitValue("SELECT step FROM checkout_sessions WHERE id = UUID_TO_BIN(?)", checkout, "approve");
		user.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString());
		assertThat(jdbc.sql("SELECT CONCAT(status, ' ', cancel_at_period_end) FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id)
			.query(String.class).single()).isEqualTo("past_due 1");
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		assertThat(toss.approved()).isEqualTo(approved + 1);
		assertThat(done.path("subscription").path("status").asString()).isEqualTo("active");
		assertThat(done.path("subscription").path("cancelAtPeriodEnd").asBoolean()).isTrue();
		assertThat(jdbc.sql("SELECT CONCAT(subscription_id = UUID_TO_BIN(?), ' ', state) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)")
			.params(id, checkout).query(String.class).single()).isEqualTo("1 done");

		// 거절되면 재시도를 기다리지 않고 바로 끝난다
		Browser declined = signup("카드 결제 거절 중 해지");
		String other = retrying(declined);
		JsonNode again = declined.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String second = again.path("checkout").path("id").asString();
		toss.delayNextApprove(Duration.ofSeconds(2), false);
		declined.request("POST", "/billing/checkouts/" + second + "/confirm", register(again, "decline"), 202);
		awaitValue("SELECT step FROM checkout_sessions WHERE id = UUID_TO_BIN(?)", second, "approve");
		declined.request("POST", "/me/subscription/cancel", null, 200, UUID.randomUUID().toString());
		awaitStatus(declined, second, "succeeded");
		awaitValue("SELECT ended_reason FROM subscriptions WHERE id = UUID_TO_BIN(?)", other, "canceled");
		assertThat(declined.get("/me/subscription").path("status").asString()).isEqualTo("free");
	}

	@Test
	void cardChangesDoNotChargeAnEndedPeriod() throws Exception {
		Browser user = signup("기간이 지난 카드 결제");
		String id = retrying(user);
		int approved = toss.approved();
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		// 첫 승인이 결과 불명으로 끝나 다시 시도하기 전에 서버가 멈춰 기간이 지난 경우다
		toss.failNextApprove(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		awaitValue("SELECT step FROM checkout_sessions WHERE id = UUID_TO_BIN(?) AND attempts >= 1", checkout, "approve");
		jdbc.sql("""
				UPDATE subscriptions SET current_period_start = UTC_TIMESTAMP(6) - INTERVAL 1 MONTH,
				       current_period_end = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND
				WHERE id = UUID_TO_BIN(?)
				""").param(id).update();
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		assertThat(done.path("checkout").path("amountMinor").asLong()).isZero();
		assertThat(done.path("checkout").path("failure").isNull()).isTrue();
		assertThat(toss.approved()).isEqualTo(approved);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)").param(checkout)
			.query(Long.class).single()).isZero();
	}

	@Test
	void cardChangesAreRefusedWhileRefunding() throws Exception {
		Browser user = signup("환불 중 카드 변경");
		confirmed(user);
		String paymentKey = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'charge'")
			.param(user.userId).query(String.class).single();
		toss.refuseCancel(paymentKey, 500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		user.post("/me/subscription/refund", null, 202);
		assertCode(user.post("/billing/checkouts", Map.of("kind", "card_change"), 409), "BILLING_SUBSCRIPTION_NOT_ACTIVE");
	}

	@Test
	void cardChangesChargeARetryingSubscriptionRightAway() throws Exception {
		Browser user = signup("재시도 중 카드 변경");
		String id = retrying(user);
		int approved = toss.approved();
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 202);
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		assertThat(toss.approved()).isEqualTo(approved + 1);
		// 다시 확인해도 결제는 한 번이다
		assertThat(user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "success"), 200)
			.path("checkout").path("status").asString()).isEqualTo("succeeded");
		assertThat(toss.approved()).isEqualTo(approved + 1);
		assertThat(done.path("checkout").path("amountMinor").asLong()).isEqualTo(3500);
		// 결제 내역에는 새 카드로 한 밀린 결제가 승인된 결제로 나온다
		JsonNode history = user.get("/billing/transactions");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/BillingTransactionList", history.toString())).isEmpty();
		JsonNode paid = history.path("items").get(0);
		assertThat(paid.path("kind").asString()).isEqualTo("payment");
		assertThat(paid.path("status").asString()).isEqualTo("done");
		assertThat(paid.path("amountMinor").asLong()).isEqualTo(3500);
		assertThat(paid.path("description").asString()).isEqualTo("TeampleSpace basic 요금제 1개월");
		assertThat(paid.path("receiptUrl").asString()).startsWith("https://");
		assertThat(paid.path("testMode").asBoolean()).isTrue();
		assertThat(done.path("checkout").path("failure").isNull()).isTrue();
		JsonNode subscription = done.path("subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(subscription.path("retry").isNull()).isTrue();
		assertThat(subscription.path("nextChargeAt").asString()).isEqualTo(subscription.path("currentPeriod").path("end").asString());
		assertThat(jdbc.sql("SELECT CONCAT(retry_count, ' ', next_charge_at = current_period_end) FROM subscriptions WHERE id = UUID_TO_BIN(?)")
			.param(id).query(String.class).single()).isEqualTo("0 1");
		assertThat(jdbc.sql("SELECT CONCAT(amount_minor, ' ', state) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)")
			.param(checkout).query(String.class).single()).isEqualTo("3500 done");
	}

	@Test
	void declinedChargesAfterACardChangeKeepTheRetrySchedule() throws Exception {
		Browser user = signup("재시도 중 카드 변경 거절");
		String id = retrying(user);
		String before = jdbc.sql("SELECT CONCAT(retry_count, ' ', next_charge_at) FROM subscriptions WHERE id = UUID_TO_BIN(?)")
			.param(id).query(String.class).single();
		byte[] oldHash = hash(user);
		JsonNode started = user.post("/billing/checkouts", Map.of("kind", "card_change"), 201);
		String checkout = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "decline"), 202);
		JsonNode done = awaitStatus(user, checkout, "succeeded");
		// 카드는 바뀌고 밀린 결제만 거절된다. 재시도 횟수와 일정은 그대로다
		assertThat(done.path("checkout").path("failure").path("code").asString()).isEqualTo("BILLING_CARD_DECLINED");
		assertThat(done.path("subscription").path("status").asString()).isEqualTo("past_due");
		assertThat(done.path("subscription").path("retry").path("attempt").asInt()).isEqualTo(1);
		assertThat(hash(user)).isNotEqualTo(oldHash);
		assertThat(jdbc.sql("SELECT CONCAT(retry_count, ' ', next_charge_at) FROM subscriptions WHERE id = UUID_TO_BIN(?)")
			.param(id).query(String.class).single()).isEqualTo(before);
		assertThat(jdbc.sql("SELECT CONCAT(state, ' ', failure_code, ' ', subscription_id = UUID_TO_BIN(?)) FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)")
			.params(id, checkout).query(String.class).single()).isEqualTo("failed BILLING_CARD_DECLINED 1");
		// 결제 내역에는 거절된 밀린 결제가 실패한 결제로 나온다
		JsonNode history = user.get("/billing/transactions");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/BillingTransactionList", history.toString())).isEmpty();
		JsonNode failed = history.path("items").get(0);
		assertThat(failed.path("kind").asString()).isEqualTo("payment");
		assertThat(failed.path("status").asString()).isEqualTo("failed");
		assertThat(failed.path("amountMinor").asLong()).isEqualTo(3500);
		assertThat(failed.path("description").asString()).isEqualTo("TeampleSpace basic 요금제 1개월");
		assertThat(failed.path("receiptUrl").isNull()).isTrue();
		assertThat(failed.path("testMode").asBoolean()).isTrue();
	}

	// 첫 결제는 되고 정기 결제가 거절되는 카드로 구독해 재시도 중으로 만든다
	private String retrying(Browser user) throws Exception {
		JsonNode started = user.post("/billing/checkouts", subscribe("basic"), 201);
		String checkout = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + checkout + "/confirm", register(started, "renewal-decline"), 202);
		awaitStatus(user, checkout, "succeeded");
		onlyRenew(user);
		String id = subscriptionId(user);
		due(id);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "past_due");
		return id;
	}

	private byte[] hash(Browser user) {
		return jdbc.sql("SELECT billing_key_hash FROM billing_customers WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(byte[].class).single();
	}

	@Test
	void tossCancelsAPaymentOnceForTheSameKey() throws Exception {
		Browser user = signup("결제 취소 호출");
		confirmed(user);
		String paymentKey = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(user.userId).query(String.class).single();
		int before = toss.canceled();
		String key = UUID.randomUUID().toString();
		TossClient.Result first = tossClient.cancel(paymentKey, "구독 환불", key);
		assertThat(first).isInstanceOfSatisfying(TossClient.Paid.class,
				paid -> assertThat(paid.status()).isEqualTo("CANCELED"));
		// 같은 키는 처음 결과이고 다른 키는 이미 취소됐다고 답한다
		assertThat(tossClient.cancel(paymentKey, "구독 환불", key)).isEqualTo(first);
		assertThat(tossClient.cancel(paymentKey, "구독 환불", UUID.randomUUID().toString()))
			.isEqualTo(new TossClient.Failure(400, "ALREADY_CANCELED_PAYMENT", false));
		assertThat(toss.canceled()).isEqualTo(before + 1);
		assertThat(tossClient.cancel("fake_pk_missing", "구독 환불", UUID.randomUUID().toString()))
			.isEqualTo(new TossClient.Failure(404, "NOT_FOUND_PAYMENT", false));

		// 응답을 못 받으면 결과 불명이고 같은 키로 다시 부르면 취소된 결과를 받는다
		Browser other = signup("결제 취소 끊김");
		confirmed(other);
		String otherKey = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(other.userId).query(String.class).single();
		toss.failNextCancel(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		assertThat(tossClient.cancel(otherKey, "구독 환불", UUID.randomUUID().toString()))
			.isEqualTo(new TossClient.Failure(500, "FAILED_INTERNAL_SYSTEM_PROCESSING", true));
		String dropped = UUID.randomUUID().toString();
		toss.delayNextCancel(Duration.ZERO, true);
		assertThat(tossClient.cancel(otherKey, "구독 환불", dropped)).isEqualTo(new TossClient.Failure(0, null, true));
		assertThat(tossClient.cancel(otherKey, "구독 환불", dropped)).isInstanceOfSatisfying(TossClient.Paid.class,
				paid -> assertThat(paid.status()).isEqualTo("CANCELED"));
		assertThat(toss.canceled()).isEqualTo(before + 2);
	}

	@Test
	void refundsEndTheSubscriptionOnceAndDropPaidLimits() throws Exception {
		Browser user = signup("환불");
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_SUBSCRIPTION_NOT_ACTIVE");
		assertThat(user.get("/me/subscription").path("refund").isNull()).isTrue();
		confirmed(user);
		String id = subscriptionId(user);
		Instant paid = jdbc.sql("SELECT approved_at FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(user.userId).query((rs, n) -> rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC)).single();
		JsonNode refund = user.get("/me/subscription").path("refund");
		assertThat(refund.path("eligible").asBoolean()).isTrue();
		assertThat(refund.path("reason").isNull()).isTrue();
		assertThat(refund.path("status").isNull()).isTrue();
		assertThat(Instant.parse(refund.path("deadline").asString())).isEqualTo(paid.plus(Duration.ofDays(7)));
		user.post("/projects", Map.of("name", "첫 프로젝트"), 201);
		user.post("/projects", Map.of("name", "둘째 프로젝트"), 201);
		assertCode(user.request("POST", "/me/subscription/refund", null, 400), "IDEMPOTENCY_KEY_REQUIRED");

		// 토스 취소 응답이 늦는 사이 연달아 누르고 취소 웹훅도 온다
		int before = toss.canceled();
		toss.delayNextCancel(Duration.ofSeconds(2), false);
		String key = UUID.randomUUID().toString();
		JsonNode started = user.request("POST", "/me/subscription/refund", null, 202, key);
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/SubscriptionReply", started.toString())).isEmpty();
		assertThat(started.path("subscription").path("planKey").asString()).isEqualTo("basic");
		assertThat(started.path("subscription").path("refund").path("status").asString()).isEqualTo("processing");
		assertThat(started.path("subscription").path("refund").path("eligible").asBoolean()).isFalse();
		assertThat(user.request("POST", "/me/subscription/refund", null, 202, key)).isEqualTo(started);
		assertThat(user.request("POST", "/me/subscription/refund", null, 202, UUID.randomUUID().toString())
			.path("subscription").path("refund").path("status").asString()).isEqualTo("processing");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(id).query(Long.class).single()).isEqualTo(1);
		// 처리하는 동안은 무료 한도로 보고 요금제를 바꾸지 않는다
		assertError(user.post("/projects", Map.of("name", "셋째 프로젝트"), 403).path("error"), "ownedProjects", 1, 2, "free");
		assertCode(user.post("/billing/checkouts", upgrade("pro", 1), 409), "BILLING_SUBSCRIPTION_NOT_ACTIVE");
		String paymentKey = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge'")
			.param(id).query(String.class).single();
		String event = paymentEvent(paymentKey, "CANCELED");
		long until = System.nanoTime() + Duration.ofSeconds(5).toNanos();
		while (toss.canceled() == before && System.nanoTime() < until) {
			Thread.sleep(20);
		}
		assertThat(signed(event).statusCode()).isEqualTo(200);

		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "canceled");
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?", sha256("body:" + event), "processed");
		assertThat(toss.canceled()).isEqualTo(before + 1);
		assertThat(jdbc.sql("SELECT CONCAT(kind, ' ', state) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) ORDER BY kind")
			.param(id).query(String.class).list()).containsExactly("charge canceled", "refund done");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/Subscription", subscription.toString())).isEmpty();
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("lastEnded").path("reason").asString()).isEqualTo("refunded");
		assertThat(subscription.path("refund").isNull()).isTrue();
		assertThat(subscription.path("nextChargeAt").isNull()).isTrue();
		// 환불 뒤에는 유료 한도가 남지 않는다
		assertUsage(subscription.path("usage"), "ownedProjects", 2, 1);
		assertError(user.post("/projects", Map.of("name", "셋째 프로젝트"), 403).path("error"), "ownedProjects", 1, 2, "free");
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_SUBSCRIPTION_NOT_ACTIVE");
		// 끝난 구독은 정기 결제하지 않는다
		jdbc.sql("UPDATE subscriptions SET current_period_end = UTC_TIMESTAMP(6) - INTERVAL 1 SECOND WHERE id = UUID_TO_BIN(?)")
			.param(id).update();
		Thread.sleep(500);
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?)").param(id)
			.query(Long.class).single()).isEqualTo(2);
	}

	@Test
	void refundsAreRefusedAfterSevenDaysOrAiUse() throws Exception {
		Browser user = signup("환불 거절");
		UUID me = UUID.fromString(user.userId);
		confirmed(user);
		Instant paid = jdbc.sql("SELECT approved_at FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(user.userId).query((rs, n) -> rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC)).single();

		// 실패하거나 취소된 작업, AI를 쓰지 않는 본문 추출, 결제 전의 작업은 세지 않는다
		String project = createProject(user, "환불 확인");
		register(project, me, "material_summary", "failed");
		register(project, me, "outline_generation", "canceled");
		register(project, me, "slide_revision", "failed");
		register(project, me, "material_analysis", "succeeded");
		String job = register(project, me, "material_research", "succeeded");
		jdbc.sql("UPDATE jobs SET created_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(LocalDateTime.ofInstant(paid, ZoneOffset.UTC).minusSeconds(1), job).update();
		assertThat(user.get("/me/subscription").path("refund").path("eligible").asBoolean()).isTrue();

		jdbc.sql("UPDATE jobs SET created_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(LocalDateTime.ofInstant(paid, ZoneOffset.UTC), job).update();
		JsonNode refund = user.get("/me/subscription").path("refund");
		assertThat(refund.path("eligible").asBoolean()).isFalse();
		assertThat(refund.path("reason").asString()).isEqualTo("used");
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_REFUND_NOT_ALLOWED");

		// 7일이 지나면 사용 여부와 관계없이 기한이 지난 것이다
		jdbc.sql("UPDATE billing_transactions SET approved_at = approved_at - INTERVAL 7 DAY WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).update();
		refund = user.get("/me/subscription").path("refund");
		assertThat(refund.path("reason").asString()).isEqualTo("period_passed");
		assertThat(Instant.parse(refund.path("deadline").asString())).isEqualTo(paid);
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_REFUND_NOT_ALLOWED");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(user.userId).query(Long.class).single()).isZero();
	}

	// 한도에서 차감하지 않는 목차 생성과 슬라이드 AI 수정도 환불에서는 사용으로 본다
	@Test
	void refundsCountOutlineAndSlideRevisionAsUse() throws Exception {
		for (String type : List.of("outline_generation", "slide_revision")) {
			Browser user = signup("환불 " + type);
			confirmed(user);
			register(createProject(user, "환불 " + type), UUID.fromString(user.userId), type,
					type.equals("slide_revision") ? "queued" : "succeeded");
			JsonNode refund = user.get("/me/subscription").path("refund");
			assertThat(refund.path("eligible").asBoolean()).as(type).isFalse();
			assertThat(refund.path("reason").asString()).as(type).isEqualTo("used");
			assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
					"BILLING_REFUND_NOT_ALLOWED");
		}
	}

	@Test
	void refundsAreRefusedWhenTheBasePaymentWasCanceledElsewhere() throws Exception {
		Browser user = signup("밖에서 취소된 결제");
		confirmed(user);
		String orderId = jdbc.sql("SELECT order_id FROM checkout_sessions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		String paymentKey = toss.changeStatus(orderId, "PARTIAL_CANCELED");
		String partial = paymentEvent(paymentKey, "PARTIAL_CANCELED");
		assertThat(signed(partial).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ?", paymentKey, "partial_canceled");
		JsonNode refund = user.get("/me/subscription").path("refund");
		assertThat(refund.path("eligible").asBoolean()).isFalse();
		assertThat(refund.path("reason").asString()).isEqualTo("canceled");
		assertThat(refund.path("status").isNull()).isTrue();
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_REFUND_NOT_ALLOWED");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(user.userId).query(Long.class).single()).isZero();
	}

	@Test
	void refundsCancelTheUpgradeDifferenceTooAndConfirmAnUnknownCancel() throws Exception {
		Browser user = signup("상위 변경 뒤 환불");
		confirmed(user);
		onlyRenew(user);
		String id = subscriptionId(user);
		long due = user.get("/billing/upgrade-quote?planKey=pro").path("amountDueMinor").asLong();
		JsonNode upgrading = user.post("/billing/checkouts", upgrade("pro", due), 202);
		awaitStatus(user, upgrading.path("checkout").path("id").asString(), "succeeded");
		int before = toss.canceled();
		// 첫 취소는 토스에서 처리됐지만 응답을 못 받는다. 다시 시도할 때 결제를 읽어 취소를 다시 부르지 않는다
		toss.delayNextCancel(Duration.ZERO, true);
		user.post("/me/subscription/refund", null, 202);
		awaitValue("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "canceled");
		assertThat(toss.canceled()).isEqualTo(before + 2);
		assertThat(jdbc.sql("""
				SELECT CONCAT(amount_minor, ' ', state) FROM billing_transactions
				WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund' ORDER BY amount_minor
				""").param(id).query(String.class).list()).containsExactlyInAnyOrder(due + " done", "3500 done");
		assertThat(jdbc.sql("SELECT MAX(attempts) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(id).query(Integer.class).single()).isEqualTo(2);
		assertThat(user.get("/me/subscription").path("lastEnded").path("reason").asString()).isEqualTo("refunded");
	}

	@Test
	void refundsStayProcessingWhileTheDifferenceCancelIsDelayed() throws Exception {
		Browser user = signup("차액 취소 지연");
		String[] keys = upgraded(user);
		String id = subscriptionId(user);
		// 차액 취소 결과를 모르는 동안은 기준 결제가 취소돼도 처리 중이고 다른 키로 다시 보내도 202다
		toss.refuseCancel(keys[1], 500, "FAILED_INTERNAL_SYSTEM_PROCESSING");
		user.post("/me/subscription/refund", null, 202);
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ? AND kind = 'refund'", keys[0], "done");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("pro");
		assertThat(subscription.path("refund").path("status").asString()).isEqualTo("processing");
		assertThat(user.request("POST", "/me/subscription/refund", null, 202, UUID.randomUUID().toString())
			.path("subscription").path("refund").path("status").asString()).isEqualTo("processing");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(id).query(Long.class).single()).isEqualTo(2);
		assertThat(jdbc.sql("SELECT status FROM subscriptions WHERE id = UUID_TO_BIN(?)").param(id).query(String.class).single())
			.isEqualTo("active");
	}

	@Test
	void refundsEndWhenOnlyTheDifferenceIsDeclined() throws Exception {
		Browser user = signup("차액 취소 거절");
		String[] keys = upgraded(user);
		String id = subscriptionId(user);
		// 차액 취소가 거절돼도 기준 결제가 환불됐으니 구독을 끝내고 실패 기록을 남긴다
		toss.refuseCancel(keys[1], 403, "NOT_CANCELABLE_PAYMENT");
		user.post("/me/subscription/refund", null, 202);
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ? AND kind = 'refund'", keys[1], "failed");
		awaitValue("SELECT ended_reason FROM subscriptions WHERE id = UUID_TO_BIN(?)", id, "refunded");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("free");
		assertThat(subscription.path("lastEnded").path("reason").asString()).isEqualTo("refunded");
		assertThat(jdbc.sql("SELECT CONCAT(t.kind, ' ', t.state, ' ', COALESCE(t.failure_code, '')) FROM billing_transactions t WHERE t.payment_key = ? ORDER BY t.kind")
			.param(keys[1]).query(String.class).list()).containsExactly("charge done ", "refund failed BILLING_REFUND_FAILED");
		assertThat(jdbc.sql("SELECT CONCAT(kind, ' ', state) FROM billing_transactions WHERE payment_key = ? ORDER BY kind")
			.param(keys[0]).query(String.class).list()).containsExactly("charge canceled", "refund done");
	}

	@Test
	void refundsKeepTheSubscriptionWhenTheBasePaymentIsNotRefunded() throws Exception {
		Browser user = signup("기준 결제 취소 거절");
		String[] keys = upgraded(user);
		String id = subscriptionId(user);
		toss.refuseCancel(keys[0], 403, "NOT_CANCELABLE_PAYMENT");
		user.post("/me/subscription/refund", null, 202);
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ? AND kind = 'refund'", keys[0], "failed");
		awaitValue("SELECT state FROM billing_transactions WHERE payment_key = ? AND kind = 'refund'", keys[1], "done");
		// 차액은 환불됐어도 월 요금이 남아 구독을 둔다
		JsonNode subscription = user.get("/me/subscription");
		assertThat(subscription.path("status").asString()).isEqualTo("active");
		assertThat(subscription.path("planKey").asString()).isEqualTo("pro");
		assertThat(subscription.path("refund").path("status").asString()).isEqualTo("failed");
		assertThat(jdbc.sql("SELECT CONCAT(status, ' ', ended_reason IS NULL) FROM subscriptions WHERE id = UUID_TO_BIN(?)")
			.param(id).query(String.class).single()).isEqualTo("active 1");
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_REFUND_NOT_ALLOWED");
	}

	@Test
	void refundsRecheckTheBasePaymentUnderALock() throws Exception {
		Browser user = signup("환불 중 기준 결제 취소 웹훅");
		String[] keys = upgraded(user);
		String id = subscriptionId(user);
		// 환불 판단 뒤 기록을 만들기 전에 기준 결제의 취소 웹훅이 반영되는 경우다
		CompletableFuture<JsonNode> refund = new CompletableFuture<>();
		transactions.executeWithoutResult(status -> {
			jdbc.sql("UPDATE billing_transactions SET state = 'canceled' WHERE payment_key = ? AND kind = 'charge'").param(keys[0])
				.update();
			CompletableFuture.runAsync(() -> {
				try {
					refund.complete(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()));
				}
				catch (Throwable ex) {
					refund.completeExceptionally(ex);
				}
			});
			try {
				Thread.sleep(1000);
			}
			catch (InterruptedException ex) {
				Thread.currentThread().interrupt();
			}
		});
		assertCode(refund.get(15, TimeUnit.SECONDS), "BILLING_REFUND_NOT_ALLOWED");
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund'")
			.param(id).query(Long.class).single()).isZero();
	}

	// 구독한 뒤 상위 요금제로 바꾸고 기준 결제와 차액 결제의 결제 키를 돌려준다
	private String[] upgraded(Browser user) throws Exception {
		confirmed(user);
		onlyRenew(user);
		long due = user.get("/billing/upgrade-quote?planKey=pro").path("amountDueMinor").asLong();
		String checkout = user.post("/billing/checkouts", upgrade("pro", due), 202).path("checkout").path("id").asString();
		awaitStatus(user, checkout, "succeeded");
		String difference = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE checkout_session_id = UUID_TO_BIN(?)")
			.param(checkout).query(String.class).single();
		String base = jdbc.sql("SELECT payment_key FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'charge' AND payment_key <> ?")
			.params(user.userId, difference).query(String.class).single();
		return new String[] { base, difference };
	}

	@Test
	void declinedRefundsKeepTheSubscription() throws Exception {
		Browser user = signup("환불 실패");
		confirmed(user);
		String id = subscriptionId(user);
		toss.failNextCancel(403, "NOT_CANCELABLE_PAYMENT");
		user.post("/me/subscription/refund", null, 202);
		awaitValue("SELECT state FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'refund'", id, "failed");
		JsonNode subscription = user.get("/me/subscription");
		assertThat(subscription.path("planKey").asString()).isEqualTo("basic");
		assertThat(subscription.path("refund").path("status").asString()).isEqualTo("failed");
		assertThat(subscription.path("refund").path("eligible").asBoolean()).isFalse();
		assertThat(jdbc.sql("SELECT state FROM billing_transactions WHERE subscription_id = UUID_TO_BIN(?) AND kind = 'charge'")
			.param(id).query(String.class).single()).isEqualTo("done");
		assertCode(user.request("POST", "/me/subscription/refund", null, 409, UUID.randomUUID().toString()),
				"BILLING_REFUND_NOT_ALLOWED");
		// 실패한 환불 뒤에는 유료 한도로 돌아온다
		user.post("/projects", Map.of("name", "첫 프로젝트"), 201);
		user.post("/projects", Map.of("name", "둘째 프로젝트"), 201);
	}

	private static Map<String, Object> sized(long bytes) {
		return Map.of("kind", "material_pdf", "fileName", "big.pdf", "mimeType", "application/pdf", "sizeBytes", bytes,
				"checksumSha256", "0".repeat(64));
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
