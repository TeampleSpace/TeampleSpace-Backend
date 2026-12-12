package com.teamplespace.billing.controller;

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
import com.teamplespace.billing.service.CheckoutService;
import com.teamplespace.identity.service.AuthService;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/v1")
public class BillingController {

	private final AuthService auth;
	private final BillingService billing;
	private final CheckoutService checkouts;

	public BillingController(AuthService auth, BillingService billing, CheckoutService checkouts) {
		this.auth = auth;
		this.billing = billing;
		this.checkouts = checkouts;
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

	private static ResponseEntity<JsonNode> reply(CheckoutService.Reply reply) {
		return ResponseEntity.status(reply.status()).body(reply.body());
	}
}
