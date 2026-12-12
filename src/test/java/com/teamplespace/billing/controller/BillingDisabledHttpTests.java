package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;

import com.teamplespace.support.HttpIntegrationSupport;

// 기본 설정의 컨텍스트를 그대로 쓴다
class BillingDisabledHttpTests extends HttpIntegrationSupport {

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
	}
}
