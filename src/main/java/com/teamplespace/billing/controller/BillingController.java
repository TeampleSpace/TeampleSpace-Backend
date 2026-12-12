package com.teamplespace.billing.controller;

import java.io.IOException;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.teamplespace.billing.service.BillingService;
import com.teamplespace.billing.service.BillingWebhookService;
import com.teamplespace.billing.service.CheckoutService;
import com.teamplespace.identity.service.AuthService;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/v1")
public class BillingController {

	private final AuthService auth;
	private final BillingService billing;
	private final CheckoutService checkouts;
	private final BillingWebhookService webhooks;

	public BillingController(AuthService auth, BillingService billing, CheckoutService checkouts,
			BillingWebhookService webhooks) {
		this.auth = auth;
		this.billing = billing;
		this.checkouts = checkouts;
		this.webhooks = webhooks;
	}

	@GetMapping("/billing/plans")
	Map<String, Object> plans(HttpServletRequest request) {
		auth.requireUser(request);
		return billing.plans();
	}

	@GetMapping("/me/subscription")
	Map<String, Object> subscription(HttpServletRequest request) {
		return billing.subscription(auth.requireUser(request).userId());
	}

	@PostMapping("/billing/checkouts")
	ResponseEntity<JsonNode> start(@RequestBody JsonNode body,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return reply(checkouts.start(auth.requireUser(request).userId(), key, body));
	}

	@PostMapping("/billing/checkouts/{checkoutId}/confirm")
	ResponseEntity<JsonNode> confirm(@PathVariable UUID checkoutId, @RequestBody JsonNode body, HttpServletRequest request) {
		return reply(checkouts.confirm(auth.requireUser(request).userId(), checkoutId, body));
	}

	@GetMapping("/billing/checkouts/{checkoutId}")
	ResponseEntity<JsonNode> checkout(@PathVariable UUID checkoutId, HttpServletRequest request) {
		return reply(checkouts.get(auth.requireUser(request).userId(), checkoutId));
	}

	// 로그인 없이 토스 서명으로만 확인한다. 서명을 확인하려고 본문을 바이트 그대로 읽는다
	@PostMapping("/billing/webhooks/toss")
	Map<String, Object> tossWebhook(HttpServletRequest request) throws IOException {
		byte[] body = request.getInputStream().readNBytes(BillingWebhookService.MAX_BODY + 1);
		if (body.length > BillingWebhookService.MAX_BODY) {
			throw new ApiException(ErrorCode.PAYLOAD_TOO_LARGE);
		}
		webhooks.receive(request.getHeader("tosspayments-webhook-signature"),
				request.getHeader("tosspayments-webhook-transmission-time"), body);
		return Map.of();
	}

	private static ResponseEntity<JsonNode> reply(CheckoutService.Reply reply) {
		return ResponseEntity.status(reply.status()).body(reply.body());
	}
}
