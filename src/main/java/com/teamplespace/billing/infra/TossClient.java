package com.teamplespace.billing.infra;

import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;

import org.springframework.stereotype.Component;

import com.teamplespace.billing.service.BillingProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 토스페이먼츠 API 호출. 주소, 본문, 인증 헤더, 응답 본문은 빌링키와 키를 담으므로 로그와 예외에 넣지 않는다
@Component
public class TossClient {

	public sealed interface Result permits Issued, Failure {
	}

	public record Issued(String billingKey, String issuerCode, String cardNumber) implements Result {

		@Override
		public String toString() {
			return "Issued[hidden]";
		}
	}

	// unknown이면 토스에서 처리됐는지 알 수 없어 같은 멱등 키로 다시 부른다
	public record Failure(int status, String code, boolean unknown) implements Result {
	}

	private final HttpClient http = HttpClient.newBuilder()
		.connectTimeout(Duration.ofSeconds(5))
		.followRedirects(HttpClient.Redirect.NEVER)
		.build();

	private final ObjectMapper json;

	private final BillingProperties properties;

	public TossClient(ObjectMapper json, BillingProperties properties) {
		this.json = json;
		this.properties = properties;
	}

	// 카드 등록 창에서 받은 인증 키로 빌링키를 발급한다
	public Result issueBillingKey(String authKey, String customerKey, String idempotencyKey) {
		String body = json.createObjectNode().put("authKey", authKey).put("customerKey", customerKey).toString();
		HttpResponse<String> response;
		try {
			response = http.send(request("/v1/billing/authorizations/issue", idempotencyKey)
				.POST(HttpRequest.BodyPublishers.ofString(body)).build(), HttpResponse.BodyHandlers.ofString());
		}
		catch (IOException ex) {
			return new Failure(0, null, true);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return new Failure(0, null, true);
		}
		JsonNode node = read(response.body());
		if (response.statusCode() == 200) {
			String billingKey = text(node.path("billingKey"));
			if (billingKey == null || billingKey.isBlank()) {
				return new Failure(200, "INVALID_RESPONSE", false);
			}
			return new Issued(billingKey, text(node.path("card").path("issuerCode")), text(node.path("card").path("number")));
		}
		int status = response.statusCode();
		return new Failure(status, text(node.path("code")), status >= 500 || status == 409 || status == 429);
	}

	private HttpRequest.Builder request(String path, String idempotencyKey) {
		BillingProperties.Toss toss = properties.toss();
		String credentials = Base64.getEncoder().encodeToString((toss.secretKey() + ":").getBytes(StandardCharsets.UTF_8));
		return HttpRequest.newBuilder(URI.create(toss.apiBase().replaceAll("/+$", "") + path))
			.timeout(toss.timeout() == null ? Duration.ofSeconds(65) : toss.timeout())
			.header("Authorization", "Basic " + credentials)
			.header("Content-Type", "application/json")
			.header("Idempotency-Key", idempotencyKey);
	}

	private JsonNode read(String body) {
		try {
			return json.readTree(body == null || body.isBlank() ? "{}" : body);
		}
		catch (RuntimeException ex) {
			return json.createObjectNode();
		}
	}

	private static String text(JsonNode node) {
		return node != null && node.isString() ? node.asString() : null;
	}
}
