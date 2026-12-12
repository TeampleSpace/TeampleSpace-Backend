package com.teamplespace.billing.service;

import java.time.Duration;
import java.util.Map;

import org.springframework.boot.context.properties.ConfigurationProperties;

// 요금제 금액과 한도는 요금 검토에 따라 바꿀 수 있게 설정으로 둔다. 값을 바꾸면 planVersion도 올린다
@ConfigurationProperties("teamplespace.billing")
public record BillingProperties(boolean enabled, Toss toss, String planVersion, Map<String, Plan> plans,
		String termsVersion, String encryptionKey) {

	// 암호화 키가 로그에 남지 않게 한다
	@Override
	public String toString() {
		return "BillingProperties[enabled=" + enabled + ", planVersion=" + planVersion + ", keys hidden]";
	}

	// apiBase는 로컬 대역으로 바꿀 때 쓰고 fakeAuthUrl은 대역의 카드 등록 화면이다
	public record Toss(String clientKey, String secretKey, String apiBase, String fakeAuthUrl, Duration timeout) {

		// 키 값이 로그에 남지 않게 한다
		@Override
		public String toString() {
			return "Toss[keys hidden]";
		}
	}

	// 적지 않은 한도는 무제한이다
	public record Plan(long amountMinor, Map<String, Long> limits) {
	}
}
