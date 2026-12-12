package com.teamplespace.billing.controller;

import java.util.Map;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.teamplespace.billing.service.BillingService;
import com.teamplespace.identity.service.AuthService;

import jakarta.servlet.http.HttpServletRequest;

@RestController
@RequestMapping("/v1")
public class BillingController {

	private final AuthService auth;
	private final BillingService billing;

	public BillingController(AuthService auth, BillingService billing) {
		this.auth = auth;
		this.billing = billing;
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
}
