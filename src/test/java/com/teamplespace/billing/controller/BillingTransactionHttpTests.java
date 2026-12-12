package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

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
import java.time.Duration;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import com.teamplespace.billing.TossFake;
import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;

class BillingTransactionHttpTests extends HttpIntegrationSupport {

	private static final String SECRET_KEY = "test_sk_billing_history_secret";

	private static final String SECURITY_KEY = "billing_history_webhook_security_key";

	private static final String REFUND = "SELECT state FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'refund'";

	private static final TossFake toss = startToss();

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.billing.enabled", () -> true);
		properties.add("teamplespace.billing.toss.client-key", () -> "test_ck_billing_history_secret");
		properties.add("teamplespace.billing.toss.secret-key", () -> SECRET_KEY);
		properties.add("teamplespace.billing.toss.security-key", () -> SECURITY_KEY);
		properties.add("teamplespace.billing.encryption-key", () -> Base64.getEncoder()
			.encodeToString("billing-history-encryption-key32".getBytes(StandardCharsets.UTF_8)));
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

	// 결제, 실패, 취소가 최근 순으로 나오고 승인 중인 기록은 빠진다. 테스트 키로 처리한 결제는 테스트로 표시된다
	@Test
	void historyListsMyPaymentsNewestFirst() throws Exception {
		Browser user = signup("결제 내역");
		checkout(user, "decline", "failed");
		checkout(user, "success", "succeeded");
		String subscription = jdbc.sql("SELECT BIN_TO_UUID(id) FROM subscriptions WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).query(String.class).single();
		// 기간이 끝나 승인하지 않고 실패로 닫은 정기 결제, 라이브 키로 승인한 뒤 취소된 결제, 아직 승인 중인 정기 결제
		insert(subscription, "failed", "BILLING_PERIOD_ENDED", true, 2);
		insert(subscription, "canceled", null, false, 3);
		insert(subscription, "pending", null, true, 0);

		List<JsonNode> items = new ArrayList<>();
		String cursor = null;
		do {
			JsonNode page = user.get("/billing/transactions?limit=2" + (cursor == null ? "" : "&cursor=" + cursor));
			assertThat(ContractSchemas.validate("billing.schema.json#/$defs/BillingTransactionList", page.toString())).isEmpty();
			page.path("items").forEach(items::add);
			cursor = page.path("nextCursor").isNull() ? null : page.path("nextCursor").asString();
		}
		while (cursor != null);

		assertThat(items).extracting(item -> item.path("status").asString())
			.containsExactly("done", "failed", "failed", "canceled");
		assertThat(items).extracting(item -> item.path("kind").asString()).containsOnly("payment");
		assertThat(items).extracting(item -> item.path("testMode").asBoolean()).containsExactly(true, true, true, false);
		JsonNode paid = items.get(0);
		assertThat(paid.path("description").asString()).isEqualTo("TeampleSpace basic 요금제 1개월");
		assertThat(paid.path("amountMinor").asLong()).isPositive();
		assertThat(paid.path("currency").asString()).isEqualTo("KRW");
		assertThat(paid.path("receiptUrl").asString()).startsWith("https://");
		assertThat(items.get(1).path("receiptUrl").isNull()).isTrue();
	}

	// 환불은 끝난 뒤에 따로 나오고 환불된 원 결제는 취소로 보인다. 토스가 거절한 환불은 실패로 남고 원 결제는 그대로다
	@Test
	void refundsAppearOnceFinishedAndCancelThePayment() throws Exception {
		Browser user = signup("환불 내역");
		checkout(user, "success", "succeeded");
		toss.delayNextCancel(Duration.ofSeconds(2), false);
		user.request("POST", "/me/subscription/refund", null, 202, UUID.randomUUID().toString());
		JsonNode waiting = user.get("/billing/transactions");
		assertThat(waiting.path("items")).hasSize(1);
		assertThat(waiting.path("items").get(0).path("status").asString()).isEqualTo("done");
		awaitValue(REFUND, user.userId, "done");

		JsonNode history = user.get("/billing/transactions");
		assertThat(ContractSchemas.validate("billing.schema.json#/$defs/BillingTransactionList", history.toString())).isEmpty();
		assertThat(history.path("items")).extracting(item -> item.path("kind").asString() + " " + item.path("status").asString())
			.containsExactly("refund done", "payment canceled");
		JsonNode refund = history.path("items").get(0);
		JsonNode payment = history.path("items").get(1);
		assertThat(refund.path("amountMinor").asLong()).isEqualTo(payment.path("amountMinor").asLong());
		assertThat(refund.path("description").asString()).isEqualTo(payment.path("description").asString());
		assertThat(refund.path("testMode").asBoolean()).isTrue();
		assertThat(refund.path("receiptUrl").asString()).startsWith("https://");

		Browser refused = signup("환불 거절 내역");
		checkout(refused, "success", "succeeded");
		toss.refuseCancel(jdbc.sql("SELECT payment_key FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND state = 'done'")
			.param(refused.userId).query(String.class).single(), 400, "NOT_CANCELABLE_PAYMENT");
		refused.request("POST", "/me/subscription/refund", null, 202, UUID.randomUUID().toString());
		awaitValue(REFUND, refused.userId, "failed");
		JsonNode failed = refused.get("/billing/transactions");
		assertThat(failed.path("items")).extracting(item -> item.path("kind").asString() + " " + item.path("status").asString())
			.containsExactly("refund failed", "payment done");
		assertThat(failed.path("items").get(0).path("receiptUrl").isNull()).isTrue();
	}

	// 구독이 끝난 사용자가 탈퇴하면 저장한 카드를 비우고 토스 빌링키 삭제를 맡긴다. 한 번 실패해도 다시 시도해 지운다
	@Test
	void deletionRemovesTheSavedCardAndRetriesTheTossDelete() throws Exception {
		Browser user = signup("탈퇴 카드 삭제");
		checkout(user, "success", "succeeded");
		jdbc.sql("UPDATE subscriptions SET status = 'expired', next_charge_at = NULL WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).update();
		String billingKey = toss.billingKey(jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).query(String.class).single());
		long records = count(user);
		toss.failNextDelete(500, "FAILED_INTERNAL_SYSTEM_PROCESSING");

		user.request("DELETE", "/me", Map.of("reauthProof", reauthProof(user), "confirmationText", "탈퇴"), 202);
		assertThat(savedCard(user)).isEqualTo("0 0 0 0");
		awaitValue("SELECT state FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)", user.userId, "done");
		assertThat(jdbc.sql("SELECT CONCAT(COUNT(*), ' ', MAX(attempts)) FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).query(String.class).single()).isEqualTo("1 2");
		assertThat(toss.deleted(billingKey)).isTrue();
		assertThat(count(user)).isEqualTo(records);

		// 탈퇴 뒤 토스가 보낸 그 빌링키의 삭제 웹훅은 다시 찾지 않고 끝난다
		String event = "{\"eventType\":\"BILLING_DELETED\",\"createdAt\":\"2026-12-12T00:00:00.000000\",\"data\":{\"billingKey\":\""
				+ billingKey + "\"}}";
		String time = OffsetDateTime.now(ZoneOffset.ofHours(9)).withNano(0).format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec(SECURITY_KEY.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		String signature = "v1:" + Base64.getEncoder().encodeToString(mac.doFinal((event + ":" + time).getBytes(StandardCharsets.UTF_8)));
		assertThat(new Browser().raw("POST", "/v1/billing/webhooks/toss", event.getBytes(StandardCharsets.UTF_8),
				Map.of("Content-Type", "application/json", "tosspayments-webhook-transmission-time", time,
						"tosspayments-webhook-signature", signature)).statusCode()).isEqualTo(200);
		awaitValue("SELECT state FROM billing_webhook_inbox WHERE event_key = ?",
				MessageDigest.getInstance("SHA-256").digest(("body:" + event).getBytes(StandardCharsets.UTF_8)), "processed");
	}

	// 카드를 등록한 적 없는 사용자와 저장한 빌링키를 읽지 못하는 사용자도 탈퇴는 그대로 끝난다
	@Test
	void deletionWithoutAReadableCardStillCompletes() throws Exception {
		Browser plain = signup("카드 없는 탈퇴");
		plain.request("DELETE", "/me", Map.of("reauthProof", reauthProof(plain), "confirmationText", "탈퇴"), 202);
		assertThat(deletions(plain)).isZero();

		Browser broken = signup("읽지 못하는 카드 탈퇴");
		checkout(broken, "success", "succeeded");
		jdbc.sql("UPDATE subscriptions SET status = 'expired', next_charge_at = NULL WHERE user_id = UUID_TO_BIN(?)")
			.param(broken.userId).update();
		String billingKey = toss.billingKey(jdbc.sql("SELECT customer_key FROM billing_customers WHERE user_id = UUID_TO_BIN(?)")
			.param(broken.userId).query(String.class).single());
		jdbc.sql("UPDATE billing_customers SET billing_key_iv = RANDOM_BYTES(12) WHERE user_id = UUID_TO_BIN(?)")
			.param(broken.userId).update();
		broken.request("DELETE", "/me", Map.of("reauthProof", reauthProof(broken), "confirmationText", "탈퇴"), 202);
		assertThat(savedCard(broken)).isEqualTo("0 0 0 0");
		assertThat(deletions(broken)).isZero();
		assertThat(toss.deleted(billingKey)).isFalse();
	}

	// 다른 사용자의 내역은 보이지 않고 남의 커서로 건너볼 수도 없다
	@Test
	void othersCannotSeeOrPageIntoMyHistory() throws Exception {
		Browser owner = signup("내역 주인");
		checkout(owner, "decline", "failed");
		checkout(owner, "success", "succeeded");
		JsonNode first = owner.get("/billing/transactions?limit=1");
		String cursor = first.path("nextCursor").asString();
		assertThat(cursor).isNotBlank();

		Browser other = signup("다른 사용자");
		assertThat(other.get("/billing/transactions").path("items")).isEmpty();
		assertThat(other.request("GET", "/billing/transactions?cursor=" + cursor, null, 422).path("error").path("code")
			.asString()).isEqualTo("INVALID_CURSOR");
		other.request("GET", "/billing/transactions?cursor=invalid", null, 422);
		other.request("GET", "/billing/transactions?limit=0", null, 422);
		other.request("GET", "/billing/transactions?limit=101", null, 422);
		new Browser().request("GET", "/billing/transactions", null, 401);
	}

	// 정기 결제가 이어지는 동안은 탈퇴를 막고, 탈퇴한 뒤에도 결제 기록은 남는다
	@Test
	void deletionWaitsForTheSubscriptionAndKeepsPaymentRecords() throws Exception {
		Browser user = signup("구독 중 탈퇴");
		checkout(user, "success", "succeeded");
		Map<String, String> deletion = Map.of("reauthProof", "invalid", "confirmationText", "탈퇴");
		assertThat(user.request("DELETE", "/me", deletion, 409).path("error").path("code").asString())
			.isEqualTo("BILLING_SUBSCRIPTION_EXISTS");

		// 구독이 끝나도 승인 중인 결제가 있으면 막는다
		jdbc.sql("UPDATE subscriptions SET status = 'expired', next_charge_at = NULL WHERE user_id = UUID_TO_BIN(?)")
			.param(user.userId).update();
		JsonNode started = user.post("/billing/checkouts", subscribe(), 201);
		String checkout = started.path("checkout").path("id").asString();
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'processing', next_attempt_at = UTC_TIMESTAMP(6) + INTERVAL 1 DAY
				WHERE id = UUID_TO_BIN(?)
				""").param(checkout).update();
		assertThat(user.request("DELETE", "/me", deletion, 409).path("error").path("code").asString())
			.isEqualTo("BILLING_CHECKOUT_IN_PROGRESS");

		// 카드 등록 전인 결제는 탈퇴하면서 닫는다
		jdbc.sql("UPDATE checkout_sessions SET status = 'pending', next_attempt_at = NULL WHERE id = UUID_TO_BIN(?)")
			.param(checkout).update();
		long records = count(user);
		assertThat(records).isEqualTo(1);
		user.request("DELETE", "/me", Map.of("reauthProof", reauthProof(user), "confirmationText", "탈퇴"), 202);
		assertThat(jdbc.sql("SELECT status FROM checkout_sessions WHERE id = UUID_TO_BIN(?)").param(checkout)
			.query(String.class).single()).isEqualTo("expired");
		assertThat(count(user)).isEqualTo(records);
	}

	private void awaitValue(String sql, Object param, String expected) throws Exception {
		long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		String current = "";
		while (!current.equals(expected) && System.nanoTime() < until) {
			Thread.sleep(100);
			current = jdbc.sql(sql).param(param).query(String.class).optional().orElse("");
		}
		assertThat(current).isEqualTo(expected);
	}

	// 빌링키 암호문, 해시, 카드사, 끝 네 자리가 남아 있는지
	private String savedCard(Browser user) {
		return jdbc.sql("""
				SELECT CONCAT(billing_key_ciphertext IS NOT NULL, ' ', billing_key_hash IS NOT NULL, ' ', card_issuer_code IS NOT NULL,
				              ' ', card_last4 IS NOT NULL)
				FROM billing_customers WHERE user_id = UUID_TO_BIN(?)
				""").param(user.userId).query(String.class).single();
	}

	private long deletions(Browser user) {
		return jdbc.sql("SELECT COUNT(*) FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single();
	}

	private long count(Browser user) {
		return jdbc.sql("SELECT COUNT(*) FROM billing_transactions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single();
	}

	private void insert(String subscription, String state, String code, boolean testMode, int daysAgo) {
		jdbc.sql("""
				INSERT INTO billing_transactions (id, user_id, subscription_id, provider, order_id, kind, state, amount_minor,
				                                  currency, failure_code, occurred_at, order_name, test_mode)
				SELECT UUID_TO_BIN(UUID()), user_id, id, 'toss', ?, 'charge', ?, amount_minor, 'KRW', ?,
				       UTC_TIMESTAMP(6) - INTERVAL ? DAY, 'TeampleSpace basic 요금제 1개월', ?
				FROM subscriptions WHERE id = UUID_TO_BIN(?)
				""").params("r" + UUID.randomUUID().toString().replace("-", ""), state, code, daysAgo, testMode, subscription)
			.update();
	}

	private void checkout(Browser user, String choice, String status) throws Exception {
		JsonNode started = user.post("/billing/checkouts", subscribe(), 201);
		String id = started.path("checkout").path("id").asString();
		user.request("POST", "/billing/checkouts/" + id + "/confirm", register(started, choice), 202);
		long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		String current = "";
		while (!current.equals(status) && System.nanoTime() < until) {
			Thread.sleep(100);
			current = user.get("/billing/checkouts/" + id).path("checkout").path("status").asString();
		}
		assertThat(current).isEqualTo(status);
	}

	private static Map<String, Object> subscribe() {
		return Map.of("kind", "subscribe", "planKey", "basic", "planVersion", "2026-12-draft", "termsVersion",
				"billing-2026-12-draft", "termsAccepted", true);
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

	private static TossFake startToss() {
		try {
			return TossFake.start(0, SECRET_KEY);
		}
		catch (IOException ex) {
			throw new UncheckedIOException(ex);
		}
	}
}
