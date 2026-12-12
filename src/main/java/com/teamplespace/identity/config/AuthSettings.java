package com.teamplespace.identity.config;

import java.net.URI;
import java.util.List;
import java.util.Map;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

@Component
public class AuthSettings {

	private final Environment env;

	public AuthSettings(Environment env) {
		this.env = env;
		// 잘못된 한도는 요청 때가 아니라 서버를 시작할 때 드러나게 한다
		if (challengesPerAddress() < 1 || anonymousSessionsPerAddress() < 1)
			throw new IllegalStateException("주소별 인증 요청 한도는 1 이상이어야 합니다");
	}

	public String value(String key) { return env.getProperty("teamplespace.auth." + key, ""); }

	public String origin() { return value("frontend-origin"); }

	public String secret() { return value("secret"); }

	public String proxySecret() { return value("proxy-secret"); }

	// 접속 주소 하나가 한 시간에 보낼 수 있는 인증 코드 요청 수
	public int challengesPerAddress() { return env.getProperty("teamplespace.auth.challenges-per-address", Integer.class, 30); }

	// 접속 주소 하나가 한 시간에 받을 수 있는 익명 세션 수
	public int anonymousSessionsPerAddress() { return env.getProperty("teamplespace.auth.anonymous-sessions-per-address", Integer.class, 120); }

	public boolean secureCookie() { return !value("secure-cookie").equals("false"); }

	public boolean configured() { return secret().length() >= 32 && validUrl(origin()); }

	public boolean mailEnabled() {
		return configured() && !env.getProperty("spring.mail.host", "").isBlank() && !value("mail-from").isBlank();
	}

	public boolean oauthEnabled(String provider) {
		return List.of("google", "kakao", "naver").contains(provider) && configured()
				&& !value(provider + ".client-id").isBlank() && !value(provider + ".client-secret").isBlank()
				&& validUrl(value("backend-origin"));
	}

	public List<Map<String, String>> legalDocuments() {
		if (value("terms-version").isBlank() || value("privacy-version").isBlank()
				|| !validUrl(value("terms-url")) || !validUrl(value("privacy-url"))) return List.of();
		return List.of(Map.of("type", "terms", "version", value("terms-version"), "url", value("terms-url")),
				Map.of("type", "privacy", "version", value("privacy-version"), "url", value("privacy-url")));
	}

	private boolean validUrl(String value) {
		try {
			URI uri = URI.create(value);
			return uri.getHost() != null && uri.getUserInfo() == null
					&& (uri.getScheme().equals("https") || (!secureCookie() && uri.getScheme().equals("http")));
		} catch (IllegalArgumentException ex) { return false; }
	}
}
