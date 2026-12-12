package com.teamplespace.billing;

import java.io.IOException;
import java.io.InputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.URLDecoder;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.OffsetDateTime;
import java.util.Base64;
import java.util.HashMap;
import java.util.Map;
import java.util.Queue;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;
import java.util.regex.Pattern;

import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 토스페이먼츠 로컬 대역. 카드 등록 화면, 빌링키 발급, 자동결제 승인과 결제 조회를 흉내 내고 실제 카드 번호는 받지 않는다
// 로컬 실행은 ./gradlew tossFake, 테스트는 start로 직접 띄운다
public final class TossFake {

	private record Step(long delayMillis, boolean drop, boolean garble, int status, String code) {
	}

	private record Stored(int status, String body) {
	}

	private static final Pattern CUSTOMER_KEY = Pattern.compile("[A-Za-z0-9\\-_=.@]{22,255}");

	private static final ObjectMapper JSON = new ObjectMapper();

	private final HttpServer server;

	private final String secretKey;

	private final Map<String, String> authKeys = new ConcurrentHashMap<>();

	private final Map<String, Stored> replies = new ConcurrentHashMap<>();

	private final Map<String, Boolean> inFlight = new ConcurrentHashMap<>();

	private final Queue<Step> steps = new ConcurrentLinkedQueue<>();

	private final Queue<Step> approveSteps = new ConcurrentLinkedQueue<>();

	private final Queue<Step> deleteSteps = new ConcurrentLinkedQueue<>();

	// 지운 빌링키
	private final Set<String> deleted = ConcurrentHashMap.newKeySet();

	private final Queue<Step> cancelSteps = new ConcurrentLinkedQueue<>();

	// 결제마다 취소를 거절할 상태와 코드
	private final Map<String, Step> cancelRefusals = new ConcurrentHashMap<>();

	private final AtomicInteger canceled = new AtomicInteger();

	// 빌링키마다 고객. 승인 때 맞는지 본다
	private final Map<String, String> billingKeys = new ConcurrentHashMap<>();

	// 주문마다 결제한 빌링키
	private final Map<String, String> chargedKeys = new ConcurrentHashMap<>();

	// 주문 번호마다 승인한 결제
	private final Map<String, String> payments = new ConcurrentHashMap<>();

	private final Map<String, AtomicInteger> issued = new ConcurrentHashMap<>();

	private final Map<String, String> lastBillingKey = new ConcurrentHashMap<>();

	private TossFake(HttpServer server, String secretKey) {
		this.server = server;
		this.secretKey = secretKey;
	}

	public static void main(String[] args) throws IOException {
		int port = Integer.parseInt(System.getenv().getOrDefault("TOSS_FAKE_PORT", "18200"));
		TossFake fake = start(port, System.getenv("TOSS_SECRET_KEY"));
		System.out.println("토스페이먼츠 대역 " + fake.base() + " 카드 등록 화면 " + fake.base() + "/auth");
	}

	// secretKey가 없으면 test_로 시작하는 시크릿 키를 모두 받는다
	public static TossFake start(int port, String secretKey) throws IOException {
		HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", port), 0);
		TossFake fake = new TossFake(server, secretKey == null || secretKey.isBlank() ? null : secretKey);
		server.createContext("/auth", fake::auth);
		server.createContext("/v1/billing/authorizations/issue", fake::issue);
		server.createContext("/v1/billing/", fake::approve);
		server.createContext("/v1/payments/orders/", fake::order);
		server.createContext("/v1/payments/", fake::payment);
		server.setExecutor(Executors.newCachedThreadPool());
		server.start();
		return fake;
	}

	public String base() {
		return "http://127.0.0.1:" + server.getAddress().getPort();
	}

	public void stop() {
		server.stop(0);
	}

	// 다음 발급 요청 하나의 동작을 정한다
	public void failNext(int status, String code) {
		steps.add(new Step(0, false, false, status, code));
	}

	// 처리는 하되 응답 없이 연결을 끊는다. 결과 불명을 만든다
	public void dropNext() {
		steps.add(new Step(0, true, false, 0, null));
	}

	public void delayNext(Duration delay) {
		steps.add(new Step(delay.toMillis(), false, false, 0, null));
	}

	// 다음 승인 요청 하나의 동작을 정한다
	public void failNextApprove(int status, String code) {
		approveSteps.add(new Step(0, false, false, status, code));
	}

	// 승인은 하되 응답 없이 연결을 끊는다
	public void dropNextApprove() {
		approveSteps.add(new Step(0, true, false, 0, null));
	}

	// 승인은 바로 하고 응답만 늦춘다. drop이면 늦춘 뒤 응답 없이 끊는다
	public void delayNextApprove(Duration delay, boolean drop) {
		approveSteps.add(new Step(delay.toMillis(), drop, false, 0, null));
	}

	// 승인은 하되 필수 값이 빠진 200 응답을 보낸다
	public void garbleNextApprove() {
		approveSteps.add(new Step(0, false, true, 0, null));
	}

	// 다음 빌링키 삭제 요청 하나의 동작을 정한다
	public void failNextDelete(int status, String code) {
		deleteSteps.add(new Step(0, false, false, status, code));
	}

	public boolean deleted(String billingKey) {
		return deleted.contains(billingKey);
	}

	// 다음 취소 요청 하나의 동작을 정한다
	public void failNextCancel(int status, String code) {
		cancelSteps.add(new Step(0, false, false, status, code));
	}

	// 취소는 바로 하고 응답만 늦춘다. drop이면 늦춘 뒤 응답 없이 끊는다
	public void delayNextCancel(Duration delay, boolean drop) {
		cancelSteps.add(new Step(delay.toMillis(), drop, false, 0, null));
	}

	// 이 결제의 취소는 늘 거절한다
	public void refuseCancel(String paymentKey, int status, String code) {
		cancelRefusals.put(paymentKey, new Step(0, false, false, status, code));
	}

	// 실제로 취소한 결제 수. 멱등 재요청은 세지 않는다
	public int canceled() {
		return canceled.get();
	}

	// 실제로 승인한 결제 수. 멱등 재요청은 세지 않는다
	public int approved() {
		return payments.size();
	}

	public boolean approved(String orderId) {
		return payments.containsKey(orderId);
	}

	// 토스에서 결제 상태가 바뀐 것을 흉내 낸다. 바꾼 결제 키를 돌려준다
	public String changeStatus(String orderId, String status) {
		ObjectNode payment = (ObjectNode) JSON.readTree(payments.get(orderId));
		payments.put(orderId, payment.put("status", status).toString());
		return payment.path("paymentKey").asString();
	}

	// 고객마다 실제로 발급한 횟수. 멱등 재요청은 세지 않는다
	public int issued(String customerKey) {
		AtomicInteger count = issued.get(customerKey);
		return count == null ? 0 : count.get();
	}

	public String billingKey(String customerKey) {
		return lastBillingKey.get(customerKey);
	}

	public String chargedWith(String orderId) {
		return chargedKeys.get(orderId);
	}

	// 카드 등록 화면. 성공, 결제 때 카드 거절, 정기 결제 때만 카드 거절, 등록 실패 네 가지로 돌려보낸다
	private void auth(HttpExchange http) throws IOException {
		Map<String, String> query = query(http.getRequestURI());
		String customerKey = query.get("customerKey");
		String successUrl = query.get("successUrl");
		String failUrl = query.get("failUrl");
		if (customerKey == null || !CUSTOMER_KEY.matcher(customerKey).matches() || !web(successUrl) || !web(failUrl)) {
			send(http, 400, "text/plain", "customerKey, successUrl, failUrl을 확인해 주세요");
			return;
		}
		String ok = "fake_ak_" + UUID.randomUUID();
		String decline = "fake_ak_decline_" + UUID.randomUUID();
		String renewalDecline = "fake_ak_renewal_decline_" + UUID.randomUUID();
		authKeys.put(ok, customerKey);
		authKeys.put(decline, customerKey);
		authKeys.put(renewalDecline, customerKey);
		String page = """
				<!doctype html><html lang="ko"><head><meta charset="utf-8"><title>카드 등록 대역</title></head>
				<body><h1>카드 등록 대역</h1><p>테스트 결제만 흉내 냅니다. 카드 정보를 입력하지 않습니다.</p>
				<p><a id="success" href="%s">카드 등록 성공</a></p>
				<p><a id="decline" href="%s">등록은 되고 결제 때 카드 거절</a></p>
				<p><a id="renewal-decline" href="%s">첫 결제는 되고 정기 결제 때 카드 거절</a></p>
				<p><a id="fail" href="%s">카드 등록 실패</a></p></body></html>
				""".formatted(html(append(successUrl, "customerKey=" + enc(customerKey) + "&authKey=" + enc(ok))),
				html(append(successUrl, "customerKey=" + enc(customerKey) + "&authKey=" + enc(decline))),
				html(append(successUrl, "customerKey=" + enc(customerKey) + "&authKey=" + enc(renewalDecline))),
				html(append(failUrl, "code=REJECT_CARD_COMPANY&message=" + enc("카드사에서 등록을 거절했어요"))));
		send(http, 200, "text/html; charset=utf-8", page);
	}

	private void issue(HttpExchange http) throws IOException {
		replay(http, steps, this::billing);
	}

	// 자동결제 승인. 거절용 빌링키는 카드사 거절로 답하고 정기 결제 거절용 빌링키는 정기 결제 주문만 거절한다
	private void approve(HttpExchange http) throws IOException {
		String billingKey = URLDecoder.decode(http.getRequestURI().getRawPath().substring("/v1/billing/".length()),
				StandardCharsets.UTF_8);
		if ("DELETE".equals(http.getRequestMethod())) {
			delete(http, billingKey);
			return;
		}
		replay(http, approveSteps, body -> charge(billingKey, body));
	}

	// 빌링키 삭제. 지우면 빈 본문의 200이고 없는 빌링키는 404다
	private void delete(HttpExchange http, String billingKey) throws IOException {
		if (!authorized(http.getRequestHeaders().getFirst("Authorization"))) {
			error(http, 401, "UNAUTHORIZED_KEY");
			return;
		}
		Step step = deleteSteps.poll();
		if (step != null && step.status() > 0) {
			error(http, step.status(), step.code());
			return;
		}
		if (billingKeys.remove(billingKey) == null) {
			error(http, 404, "NOT_FOUND_BILLING_KEY");
			return;
		}
		deleted.add(billingKey);
		send(http, 200, "application/json", "");
	}

	private void order(HttpExchange http) throws IOException {
		if (!authorized(http.getRequestHeaders().getFirst("Authorization"))) {
			error(http, 401, "UNAUTHORIZED_KEY");
			return;
		}
		String orderId = URLDecoder.decode(http.getRequestURI().getRawPath().substring("/v1/payments/orders/".length()),
				StandardCharsets.UTF_8);
		String payment = payments.get(orderId);
		if (payment == null) {
			error(http, 404, "NOT_FOUND_PAYMENT");
			return;
		}
		send(http, 200, "application/json", payment);
	}

	private void payment(HttpExchange http) throws IOException {
		String path = http.getRequestURI().getRawPath().substring("/v1/payments/".length());
		if (path.endsWith("/cancel")) {
			String key = URLDecoder.decode(path.substring(0, path.length() - "/cancel".length()), StandardCharsets.UTF_8);
			replay(http, cancelSteps, body -> cancel(key, body));
			return;
		}
		if (!authorized(http.getRequestHeaders().getFirst("Authorization"))) {
			error(http, 401, "UNAUTHORIZED_KEY");
			return;
		}
		String paymentKey = URLDecoder.decode(path, StandardCharsets.UTF_8);
		for (String payment : payments.values()) {
			if (JSON.readTree(payment).path("paymentKey").asString().equals(paymentKey)) {
				send(http, 200, "application/json", payment);
				return;
			}
		}
		error(http, 404, "NOT_FOUND_PAYMENT");
	}

	// 같은 멱등 키는 저장한 응답을 돌려주고 처리 중이면 409다
	private void replay(HttpExchange http, Queue<Step> queue, Function<JsonNode, Stored> handler)
			throws IOException {
		if (!"POST".equals(http.getRequestMethod())) {
			error(http, 405, "METHOD_NOT_ALLOWED");
			return;
		}
		if (!authorized(http.getRequestHeaders().getFirst("Authorization"))) {
			error(http, 401, "UNAUTHORIZED_KEY");
			return;
		}
		String key = http.getRequestHeaders().getFirst("Idempotency-Key");
		if (key != null) {
			Stored stored = replies.get(key);
			if (stored != null) {
				send(http, stored.status(), "application/json", stored.body());
				return;
			}
			if (inFlight.putIfAbsent(key, true) != null) {
				error(http, 409, "IDEMPOTENT_REQUEST_PROCESSING");
				return;
			}
		}
		try {
			Step step = queue.poll();
			JsonNode body = read(http.getRequestBody());
			Stored reply = step != null && step.status() > 0 ? failure(step.status(), step.code()) : handler.apply(body);
			if (step != null && step.delayMillis() > 0) {
				sleep(step.delayMillis());
			}
			if (key != null) {
				replies.put(key, reply);
			}
			if (step != null && step.drop()) {
				http.close();
				return;
			}
			if (step != null && step.garble()) {
				send(http, 200, "application/json", "{\"status\":\"DONE\"}");
				return;
			}
			send(http, reply.status(), "application/json", reply.body());
		}
		finally {
			if (key != null) {
				inFlight.remove(key);
			}
		}
	}

	private Stored charge(String billingKey, JsonNode body) {
		String customerKey = body.path("customerKey").isString() ? body.path("customerKey").asString() : null;
		String orderId = body.path("orderId").isString() ? body.path("orderId").asString() : "";
		if (!billingKeys.containsKey(billingKey)) {
			return failure(400, "INVALID_BILL_KEY_REQUEST");
		}
		if (!billingKeys.get(billingKey).equals(customerKey)) {
			return failure(400, "NOT_MATCHES_CUSTOMER_KEY");
		}
		if (!orderId.matches("[A-Za-z0-9\\-_=]{6,64}") || !body.path("orderName").isString()) {
			return failure(400, "INVALID_REQUEST");
		}
		if (!body.path("amount").isNumber() || body.path("amount").asLong() < 100) {
			return failure(400, "BELOW_MINIMUM_AMOUNT");
		}
		if (payments.containsKey(orderId)) {
			return failure(400, "DUPLICATED_ORDER_ID");
		}
		// 서버의 정기 결제 주문 번호는 r로 시작한다
		if (billingKey.startsWith("fake_bk_decline_")
				|| (billingKey.startsWith("fake_bk_renewal_decline_") && orderId.startsWith("r"))) {
			return failure(403, "REJECT_CARD_PAYMENT");
		}
		ObjectNode payment = JSON.createObjectNode()
			.put("mId", "tvivarepublica")
			.put("paymentKey", "fake_pk_" + UUID.randomUUID().toString().replace("-", ""))
			.put("type", "BILLING")
			.put("orderId", orderId)
			.put("orderName", body.path("orderName").asString())
			.put("currency", "KRW")
			.put("method", "카드")
			.put("totalAmount", body.path("amount").asLong())
			.put("balanceAmount", body.path("amount").asLong())
			.put("status", "DONE")
			.put("requestedAt", OffsetDateTime.now().toString())
			.put("approvedAt", OffsetDateTime.now().toString());
		payment.putObject("card").put("issuerCode", "61").put("number", "43301234****123*").put("amount",
				body.path("amount").asLong());
		payment.putObject("receipt").put("url", "https://dashboard.tosspayments.com/receipt/redirection?transactionId="
				+ payment.path("paymentKey").asString());
		payments.put(orderId, payment.toString());
		chargedKeys.put(orderId, billingKey);
		return new Stored(200, payment.toString());
	}

	// 결제 취소. 전액만 흉내 내고 이미 취소된 결제는 거절한다
	private synchronized Stored cancel(String paymentKey, JsonNode body) {
		String reason = body.path("cancelReason").isString() ? body.path("cancelReason").asString() : "";
		if (reason.isBlank() || reason.length() > 200) {
			return failure(400, "INVALID_REQUEST");
		}
		Step refusal = cancelRefusals.get(paymentKey);
		if (refusal != null) {
			return failure(refusal.status(), refusal.code());
		}
		for (Map.Entry<String, String> entry : payments.entrySet()) {
			ObjectNode payment = (ObjectNode) JSON.readTree(entry.getValue());
			if (!payment.path("paymentKey").asString().equals(paymentKey)) {
				continue;
			}
			String status = payment.path("status").asString();
			if (!status.equals("DONE")) {
				return status.equals("CANCELED") ? failure(400, "ALREADY_CANCELED_PAYMENT") : failure(403, "NOT_CANCELABLE_PAYMENT");
			}
			long amount = payment.path("balanceAmount").asLong();
			payment.put("status", "CANCELED").put("balanceAmount", 0);
			payment.putArray("cancels").addObject()
				.put("transactionKey", "fake_tk_" + UUID.randomUUID().toString().replace("-", ""))
				.put("cancelReason", reason)
				.put("cancelAmount", amount)
				.put("canceledAt", OffsetDateTime.now().toString())
				.put("cancelStatus", "DONE");
			payments.put(entry.getKey(), payment.toString());
			canceled.incrementAndGet();
			return new Stored(200, payment.toString());
		}
		return failure(404, "NOT_FOUND_PAYMENT");
	}

	private Stored billing(JsonNode body) {
		String customerKey = body.path("customerKey").isString() ? body.path("customerKey").asString() : null;
		String authKey = body.path("authKey").isString() ? body.path("authKey").asString() : null;
		if (customerKey == null || !CUSTOMER_KEY.matcher(customerKey).matches()) {
			return failure(400, "INVALID_CUSTOMER_KEY");
		}
		// 인증 키는 한 번만 쓴다
		if (authKey == null || authKey.length() > 300 || !customerKey.equals(authKeys.remove(authKey))) {
			return failure(400, "INVALID_BILL_KEY_REQUEST");
		}
		String billingKey = (authKey.startsWith("fake_ak_decline_") ? "fake_bk_decline_"
				: authKey.startsWith("fake_ak_renewal_decline_") ? "fake_bk_renewal_decline_" : "fake_bk_") + UUID.randomUUID();
		issued.computeIfAbsent(customerKey, ignored -> new AtomicInteger()).incrementAndGet();
		lastBillingKey.put(customerKey, billingKey);
		billingKeys.put(billingKey, customerKey);
		ObjectNode billing = JSON.createObjectNode()
			.put("mId", "tvivarepublica")
			.put("customerKey", customerKey)
			.put("authenticatedAt", OffsetDateTime.now().toString())
			.put("method", "카드")
			.put("billingKey", billingKey);
		billing.putObject("card")
			.put("issuerCode", "61")
			.put("acquirerCode", "31")
			.put("number", "43301234****123*")
			.put("cardType", "신용")
			.put("ownerType", "개인");
		return new Stored(200, billing.toString());
	}

	private boolean authorized(String header) {
		if (header == null || !header.startsWith("Basic ")) {
			return false;
		}
		String decoded;
		try {
			decoded = new String(Base64.getDecoder().decode(header.substring(6)), StandardCharsets.UTF_8);
		}
		catch (IllegalArgumentException ex) {
			return false;
		}
		if (!decoded.endsWith(":")) {
			return false;
		}
		String secret = decoded.substring(0, decoded.length() - 1);
		return secretKey == null ? secret.startsWith("test_") : secret.equals(secretKey);
	}

	// 코드를 주지 않으면 본문 없이 응답한다
	private static Stored failure(int status, String code) {
		if (code == null) {
			return new Stored(status, "");
		}
		return new Stored(status, JSON.createObjectNode().put("code", code).put("message", "대역 오류 " + code).toString());
	}

	private static void error(HttpExchange http, int status, String code) throws IOException {
		Stored stored = failure(status, code);
		send(http, stored.status(), "application/json", stored.body());
	}

	private static JsonNode read(InputStream body) throws IOException {
		byte[] bytes = body.readAllBytes();
		try {
			return JSON.readTree(bytes.length == 0 ? "{}" : new String(bytes, StandardCharsets.UTF_8));
		}
		catch (RuntimeException ex) {
			return JSON.createObjectNode();
		}
	}

	private static void send(HttpExchange http, int status, String type, String body) throws IOException {
		byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
		http.getResponseHeaders().set("Content-Type", type);
		http.sendResponseHeaders(status, bytes.length);
		http.getResponseBody().write(bytes);
		http.close();
	}

	private static Map<String, String> query(URI uri) {
		Map<String, String> values = new HashMap<>();
		String raw = uri.getRawQuery();
		if (raw == null) {
			return values;
		}
		for (String pair : raw.split("&")) {
			int split = pair.indexOf('=');
			if (split > 0) {
				values.put(URLDecoder.decode(pair.substring(0, split), StandardCharsets.UTF_8),
						URLDecoder.decode(pair.substring(split + 1), StandardCharsets.UTF_8));
			}
		}
		return values;
	}

	private static boolean web(String url) {
		return url != null && (url.startsWith("http://") || url.startsWith("https://"));
	}

	private static String append(String url, String query) {
		return url + (url.contains("?") ? "&" : "?") + query;
	}

	private static String enc(String value) {
		return URLEncoder.encode(value, StandardCharsets.UTF_8);
	}

	private static String html(String value) {
		return value.replace("&", "&amp;").replace("\"", "&quot;").replace("<", "&lt;").replace(">", "&gt;");
	}

	private static void sleep(long millis) {
		try {
			Thread.sleep(millis);
		}
		catch (InterruptedException ex) {
			Thread.currentThread().interrupt();
		}
	}
}
