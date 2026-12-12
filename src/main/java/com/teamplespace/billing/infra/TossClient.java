package com.teamplespace.billing.infra;

import java.io.IOException;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Base64;
import java.util.Set;
import java.util.function.Function;

import org.springframework.stereotype.Component;

import com.teamplespace.billing.service.BillingProperties;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 토스페이먼츠 API 호출. 주소, 본문, 인증 헤더, 응답 본문은 빌링키와 키를 담으므로 로그와 예외에 넣지 않는다
@Component
public class TossClient {

	public sealed interface Result permits Issued, Paid, Deleted, Failure {
	}

	public record Issued(String billingKey, String issuerCode, String cardNumber) implements Result {

		@Override
		public String toString() {
			return "Issued[hidden]";
		}
	}

	// 결제 객체에서 쓰는 값만 둔다. status가 DONE이면 승인된 결제다. 영수증 주소는 https만 받고 없으면 null이다
	public record Paid(String paymentKey, String orderId, String status, long totalAmount, String approvedAt,
			String receiptUrl) implements Result {
	}

	public record Deleted() implements Result {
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
		return send(request("/v1/billing/authorizations/issue", idempotencyKey).POST(HttpRequest.BodyPublishers.ofString(body)),
				node -> {
					String billingKey = text(node.path("billingKey"));
					if (billingKey == null || billingKey.isBlank()) {
						return new Failure(200, "INVALID_RESPONSE", false);
					}
					return new Issued(billingKey, text(node.path("card").path("issuerCode")), text(node.path("card").path("number")));
				});
	}

	// 빌링키로 자동결제를 승인한다. 빌링키가 주소에 들어가므로 주소를 남기지 않는다
	public Result approve(String billingKey, String customerKey, String orderId, long amount, String orderName,
			String idempotencyKey) {
		String body = json.createObjectNode().put("customerKey", customerKey).put("orderId", orderId).put("amount", amount)
			.put("orderName", orderName).toString();
		return send(request("/v1/billing/" + URLEncoder.encode(billingKey, StandardCharsets.UTF_8), idempotencyKey)
			.POST(HttpRequest.BodyPublishers.ofString(body)), this::paid);
	}

	// 승인된 뒤 끝난 결제와 승인되지 않고 끝난 결제의 상태
	private static final Set<String> ENDED = Set.of("CANCELED", "PARTIAL_CANCELED", "ABORTED", "EXPIRED");

	// 앞 시도가 있었으면 주문 번호로 먼저 찾고 없을 때만 같은 멱등 키로 승인한다. 빌링키가 그사이 지워져도 찾기는 한다
	// 끝난 상태의 결제는 그대로 돌려주고 아직 처리 중이면 결과 불명이다. last에도 주문이 없으면 승인되지 않은 것으로 끝낸다
	public Result charge(String billingKey, String customerKey, String orderId, long amount, String orderName,
			String idempotencyKey, boolean retried, boolean last) {
		Result found = retried ? paymentByOrderId(orderId) : null;
		if (found instanceof Paid paid) {
			return paid.status().equals("DONE") || ENDED.contains(paid.status()) ? paid
					: new Failure(200, paid.status(), true);
		}
		if (found instanceof Failure failure && failure.status() != 404) {
			return new Failure(failure.status(), failure.code(), true);
		}
		if (found != null && last) {
			return new Failure(0, "NOT_FOUND_PAYMENT", false);
		}
		if (billingKey == null) {
			// 앞 승인이 아직 조회되지 않을 수 있어 다시 부를 수 없어도 끝까지 확인한다
			return found == null ? new Failure(0, "BILLING_KEY_UNREADABLE", false) : new Failure(404, "NOT_FOUND_PAYMENT", true);
		}
		return approve(billingKey, customerKey, orderId, amount, orderName, idempotencyKey);
	}

	// 빌링키를 지운다. 성공하면 빈 본문의 200이다
	public Result deleteBillingKey(String billingKey) {
		return send(request("/v1/billing/" + URLEncoder.encode(billingKey, StandardCharsets.UTF_8), null).DELETE(),
				node -> new Deleted());
	}

	// 승인 결과를 모를 때 주문 번호로 결제를 찾는다. 없으면 404 NOT_FOUND_PAYMENT다
	public Result paymentByOrderId(String orderId) {
		return send(request("/v1/payments/orders/" + URLEncoder.encode(orderId, StandardCharsets.UTF_8), null).GET(), this::paid);
	}

	// 승인된 결제를 전액 취소한다. 같은 멱등 키로 다시 부르면 처음 결과가 온다. 취소되면 status가 CANCELED다
	public Result cancel(String paymentKey, String reason, String idempotencyKey) {
		String body = json.createObjectNode().put("cancelReason", reason).toString();
		return send(request("/v1/payments/" + URLEncoder.encode(paymentKey, StandardCharsets.UTF_8) + "/cancel", idempotencyKey)
			.POST(HttpRequest.BodyPublishers.ofString(body)), this::paid);
	}

	// 웹훅을 받은 결제의 현재 상태를 다시 확인한다
	public Result payment(String paymentKey) {
		return send(request("/v1/payments/" + URLEncoder.encode(paymentKey, StandardCharsets.UTF_8), null).GET(), this::paid);
	}

	private Result paid(JsonNode node) {
		String paymentKey = text(node.path("paymentKey"));
		String status = text(node.path("status"));
		if (paymentKey == null || status == null || !node.path("totalAmount").isNumber()) {
			// 승인됐는지 알 수 없으니 주문 번호 조회로 확인한다
			return new Failure(200, "INVALID_RESPONSE", true);
		}
		String receipt = text(node.path("receipt").path("url"));
		return new Paid(paymentKey, text(node.path("orderId")), status, node.path("totalAmount").asLong(),
				text(node.path("approvedAt")),
				receipt != null && receipt.startsWith("https://") && receipt.length() <= 512 ? receipt : null);
	}

	private Result send(HttpRequest.Builder request, Function<JsonNode, Result> ok) {
		HttpResponse<String> response;
		try {
			response = http.send(request.build(), HttpResponse.BodyHandlers.ofString());
		}
		catch (IOException ex) {
			return new Failure(0, null, true);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
			return new Failure(0, null, true);
		}
		JsonNode node = read(response.body());
		int status = response.statusCode();
		if (status == 200) {
			return ok.apply(node);
		}
		return new Failure(status, text(node.path("code")), status >= 500 || status == 409 || status == 429);
	}

	private HttpRequest.Builder request(String path, String idempotencyKey) {
		BillingProperties.Toss toss = properties.toss();
		String credentials = Base64.getEncoder().encodeToString((toss.secretKey() + ":").getBytes(StandardCharsets.UTF_8));
		HttpRequest.Builder builder = HttpRequest.newBuilder(URI.create(toss.apiBase().replaceAll("/+$", "") + path))
			.timeout(toss.timeout() == null ? Duration.ofSeconds(65) : toss.timeout())
			.header("Authorization", "Basic " + credentials)
			.header("Content-Type", "application/json");
		return idempotencyKey == null ? builder : builder.header("Idempotency-Key", idempotencyKey);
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
