package com.teamplespace.identity.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;

class ClientKeyTests {

	static MockHttpServletRequest request(String remote, String secret, String visitor) {
		var request = new MockHttpServletRequest();
		request.setRemoteAddr(remote);
		if (secret != null) request.addHeader("x-origin-secret", secret);
		if (visitor != null) request.addHeader("x-real-ip", visitor);
		return request;
	}

	@Test
	void visitorAddressIsTrustedOnlyWithProxySecret() {
		assertThat(AuthService.clientKey(request("172.18.0.1", "proxy-secret", "203.0.113.7"), "proxy-secret")).isEqualTo("203.0.113.7");
		assertThat(AuthService.clientKey(request("172.18.0.1", "wrong", "203.0.113.7"), "proxy-secret")).isEqualTo("172.18.0.1");
		assertThat(AuthService.clientKey(request("172.18.0.1", null, "203.0.113.7"), "proxy-secret")).isEqualTo("172.18.0.1");
		assertThat(AuthService.clientKey(request("198.18.0.9", "proxy-secret", "203.0.113.7"), "")).isEqualTo("198.18.0.9");
	}

	@Test
	void hostNamesAndBadLiteralsAreNotResolved() {
		for (String visitor : new String[] { "cafe", "dead.beef", "01.2.3.4", "999.1.1.1", "1.2.3.4.5", "fe80::1%eth0", "" }) {
			assertThat(AuthService.clientKey(request("172.18.0.1", "proxy-secret", visitor), "proxy-secret")).as(visitor).isEqualTo("172.18.0.1");
		}
	}

	@Test
	void privateAddressesWithoutProxySecretAreNotLimited() {
		for (String remote : new String[] { "127.0.0.1", "10.0.0.5", "172.18.0.1", "192.168.1.2", "::1", "fd00::1", "fe80::1" }) {
			assertThat(AuthService.clientKey(request(remote, null, null), "")).as(remote).isNull();
		}
	}

	@Test
	void ipv6AddressesShareTheirSixtyFourBitPrefix() {
		String first = AuthService.clientKey(request("2001:db8:1:2:3:4:5:6", null, null), "");
		assertThat(first).isEqualTo("20010db800010002/64");
		assertThat(AuthService.clientKey(request("2001:db8:1:2:ffff::1", null, null), "")).isEqualTo(first);
		assertThat(AuthService.clientKey(request("2001:db8:1:3::1", null, null), "")).isNotEqualTo(first);
	}
}
