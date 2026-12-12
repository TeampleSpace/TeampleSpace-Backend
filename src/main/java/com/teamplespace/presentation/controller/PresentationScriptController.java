package com.teamplespace.presentation.controller;

import java.util.UUID;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.presentation.service.PresentationScript;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

@RestController
@RequestMapping("/v1/presentations/{presentationId}")
public class PresentationScriptController {

	private final AuthService auth;
	private final PresentationScript scripts;

	public PresentationScriptController(AuthService auth, PresentationScript scripts) {
		this.auth = auth;
		this.scripts = scripts;
	}

	@PostMapping("/script-jobs")
	ResponseEntity<JsonNode> create(@PathVariable UUID presentationId,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.accepted().body(scripts.create(auth.requireOnboarded(request).userId(), presentationId, key));
	}

	@GetMapping("/script")
	JsonNode read(@PathVariable UUID presentationId, HttpServletRequest request) {
		return scripts.read(auth.requireOnboarded(request).userId(), presentationId);
	}
}
