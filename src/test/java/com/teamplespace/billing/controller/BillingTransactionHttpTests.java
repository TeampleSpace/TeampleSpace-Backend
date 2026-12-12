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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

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

	private static final TossFake toss = startToss();

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.billing.enabled", () -> true);
		properties.add("teamplespace.billing.toss.client-key", () -> "test_ck_billing_history_secret");
		properties.add("teamplespace.billing.toss.secret-key", () -> SECRET_KEY);
		properties.add("teamplespace.billing.toss.security-key", () -> "billing_history_webhook_security_key");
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
		awaitRefund(user, "done");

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
		awaitRefund(refused, "failed");
		JsonNode failed = refused.get("/billing/transactions");
		assertThat(failed.path("items")).extracting(item -> item.path("kind").asString() + " " + item.path("status").asString())
			.containsExactly("refund failed", "payment done");
		assertThat(failed.path("items").get(0).path("receiptUrl").isNull()).isTrue();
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

	private void awaitRefund(Browser user, String state) throws Exception {
		long until = System.nanoTime() + Duration.ofSeconds(20).toNanos();
		String current = "";
		while (!current.equals(state) && System.nanoTime() < until) {
			Thread.sleep(100);
			current = jdbc.sql("SELECT state FROM billing_transactions WHERE user_id = UUID_TO_BIN(?) AND kind = 'refund'")
				.param(user.userId).query(String.class).optional().orElse("");
		}
		assertThat(current).isEqualTo(state);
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

	private String reauthProof(Browser user) throws Exception {
		String email = jdbc.sql("SELECT primary_email FROM users WHERE id = UUID_TO_BIN(?)").param(user.userId)
			.query(String.class).single();
		jdbc.sql("UPDATE auth_challenges SET created_at = UTC_TIMESTAMP(6) - INTERVAL 61 SECOND WHERE email_normalized = ?")
			.param(email).update();
		String challenge = user.request("POST", "/auth/challenges", Map.of("email", email, "purpose", "reauth"), 202)
			.path("challengeId").asString();
		return user.request("POST", "/auth/reauthentications", Map.of("challengeId", challenge, "code", codes.get(email)), 201)
			.path("reauthProof").asString();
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
