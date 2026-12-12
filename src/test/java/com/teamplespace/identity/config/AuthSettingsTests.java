package com.teamplespace.identity.config;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;

class AuthSettingsTests {

	// 설정이 없으면 기존 한도를 쓴다
	@Test
	void addressLimitsDefaultToThePreviousValues() {
		AuthSettings settings = new AuthSettings(new MockEnvironment());
		assertThat(settings.challengesPerAddress()).isEqualTo(30);
		assertThat(settings.anonymousSessionsPerAddress()).isEqualTo(120);
	}

	@Test
	void addressLimitsComeFromSettings() {
		AuthSettings settings = new AuthSettings(new MockEnvironment()
			.withProperty("teamplespace.auth.challenges-per-address", "200")
			.withProperty("teamplespace.auth.anonymous-sessions-per-address", "600"));
		assertThat(settings.challengesPerAddress()).isEqualTo(200);
		assertThat(settings.anonymousSessionsPerAddress()).isEqualTo(600);
	}

	// 잘못된 값은 요청 때가 아니라 서버를 시작할 때 드러난다
	@Test
	void invalidAddressLimitStopsStartup() {
		assertThatThrownBy(() -> new AuthSettings(new MockEnvironment()
			.withProperty("teamplespace.auth.challenges-per-address", "0")))
			.isInstanceOf(IllegalStateException.class);
		assertThatThrownBy(() -> new AuthSettings(new MockEnvironment()
			.withProperty("teamplespace.auth.anonymous-sessions-per-address", "많이")))
			.isInstanceOf(RuntimeException.class);
	}

}
