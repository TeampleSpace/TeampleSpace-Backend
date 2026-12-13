package com.teamplespace.presentation.controller;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.UUID;

import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.presentation.export.PresentationExport;

import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;

// 발표를 파일로 바로 내려준다. 작업 큐와 보관 파일은 두지 않는다
@RestController
public class PresentationExportController {

	private final AuthService auth;

	private final PresentationExport exports;

	public PresentationExportController(AuthService auth, PresentationExport exports) {
		this.auth = auth;
		this.exports = exports;
	}

	// 파일을 다 만든 뒤에 머리글을 쓰고 임시 파일을 흘려보낸다. 보내다 끊겨도 임시 파일은 지운다
	@GetMapping("/v1/presentations/{presentationId}/export")
	void export(@PathVariable UUID presentationId, @RequestParam(required = false) String format,
			HttpServletRequest request, HttpServletResponse response) throws IOException {
		PresentationExport.File file = exports.export(auth.requireOnboarded(request).userId(), presentationId, format);
		try {
			response.setContentType(file.contentType());
			response.setContentLengthLong(Files.size(file.path()));
			response.setHeader(HttpHeaders.CACHE_CONTROL, "no-store");
			response.setHeader(HttpHeaders.CONTENT_DISPOSITION,
					ContentDisposition.attachment().filename(file.fileName(), StandardCharsets.UTF_8).build().toString());
			response.setHeader("X-Content-Type-Options", "nosniff");
			Files.copy(file.path(), response.getOutputStream());
		}
		finally {
			Files.deleteIfExists(file.path());
		}
	}

}
