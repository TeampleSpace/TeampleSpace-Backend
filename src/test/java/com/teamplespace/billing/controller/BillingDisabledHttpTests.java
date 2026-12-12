package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;

import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;

// 기본 설정의 컨텍스트를 그대로 쓴다
class BillingDisabledHttpTests extends HttpIntegrationSupport {

	@Autowired
	private JobQueue jobs;

	@Test
	void disabledBillingKeepsTheFlagOffAndRefusesLookups() throws Exception {
		Browser user = signup("구독 꺼짐");
		assertThat(user.get("/capabilities").path("featureFlags").path("billing").asBoolean()).isFalse();
		assertThat(user.request("GET", "/billing/plans", null, 503).path("error").path("code").asString())
			.isEqualTo("SERVICE_UNAVAILABLE");
		assertThat(user.request("GET", "/me/subscription", null, 503).path("error").path("code").asString())
			.isEqualTo("SERVICE_UNAVAILABLE");
		assertThat(user.post("/billing/checkouts", Map.of("kind", "subscribe", "planKey", "basic"), 503).path("error").path("code")
			.asString()).isEqualTo("SERVICE_UNAVAILABLE");
		user.request("GET", "/billing/checkouts/" + UUID.randomUUID(), null, 503);
		user.request("POST", "/billing/checkouts/" + UUID.randomUUID() + "/confirm", Map.of("authKey", "a", "customerKey", "b"), 503);
		assertThat(new Browser().raw("POST", "/v1/billing/webhooks/toss", "{}".getBytes(), Map.of()).statusCode()).isEqualTo(503);
	}

	@Test
	void disabledBillingAppliesNoLimits() throws Exception {
		Browser user = signup("한도 꺼짐");
		createProject(user, "첫째");
		String project = createProject(user, "둘째");
		UUID me = UUID.fromString(user.userId);
		for (int i = 0; i < 2; i++) {
			UUID id = jobs.register(UUID.fromString(project), me, "presentation_generation", "project",
					UUID.fromString(project), json.createObjectNode());
			// 다른 테스트의 실행자가 가져가지 않게 실행 시각을 미룬다
			jdbc.sql("UPDATE jobs SET available_at = '2999-01-01' WHERE id = UUID_TO_BIN(?)").param(id.toString()).update();
		}
		for (int i = 0; i < 6; i++) {
			user.request("POST", "/projects/" + project + "/uploads", Map.of("kind", "material_pdf", "fileName", "big.pdf",
					"mimeType", "application/pdf", "sizeBytes", 20971520, "checksumSha256", "0".repeat(64)), 201);
		}
	}

	// 결제가 꺼져 암호화 키가 없는 서버에서도 저장한 카드가 있는 사용자의 탈퇴가 끝나고 카드 정보를 비운다
	@Test
	void disabledBillingStillDeletesAccountsWithASavedCard() throws Exception {
		Browser user = signup("꺼진 서버 탈퇴");
		jdbc.sql("""
				INSERT INTO billing_customers (id, user_id, provider, customer_key, billing_key_ciphertext, billing_key_iv,
				                               billing_key_version, billing_key_hash, card_issuer_code, card_last4)
				VALUES (UUID_TO_BIN(UUID()), UUID_TO_BIN(?), 'toss', UUID(), RANDOM_BYTES(48), RANDOM_BYTES(12), 1, RANDOM_BYTES(32),
				        '61', '1234')
				""").param(user.userId).update();
		user.request("DELETE", "/me", Map.of("reauthProof", reauthProof(user), "confirmationText", "탈퇴"), 202);
		assertThat(jdbc.sql("""
				SELECT COUNT(*) FROM billing_customers
				WHERE user_id = UUID_TO_BIN(?) AND billing_key_ciphertext IS NULL AND billing_key_hash IS NULL
				  AND card_issuer_code IS NULL AND card_last4 IS NULL
				""").param(user.userId).query(Long.class).single()).isOne();
		assertThat(jdbc.sql("SELECT COUNT(*) FROM billing_key_deletions WHERE user_id = UUID_TO_BIN(?)").param(user.userId)
			.query(Long.class).single()).isZero();
	}
}
