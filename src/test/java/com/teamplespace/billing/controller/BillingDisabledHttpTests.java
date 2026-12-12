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
}
