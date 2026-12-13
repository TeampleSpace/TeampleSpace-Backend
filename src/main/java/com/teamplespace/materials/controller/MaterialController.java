package com.teamplespace.materials.controller;

import java.util.Map;
import java.util.UUID;

import org.springframework.core.io.FileSystemResource;
import org.springframework.core.io.Resource;
import org.springframework.http.CacheControl;
import org.springframework.http.ContentDisposition;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PatchMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.teamplespace.identity.service.AuthService;
import com.teamplespace.materials.service.MaterialComments;
import com.teamplespace.materials.service.MaterialComments.CommentRequest;
import com.teamplespace.materials.service.MaterialResearch;
import com.teamplespace.materials.service.MaterialVerification;
import com.teamplespace.materials.service.ResearchApplications;
import com.teamplespace.materials.service.MaterialService.DeleteRequest;
import com.teamplespace.materials.service.MaterialService.LinkRequest;
import com.teamplespace.materials.service.MaterialService.MemoRequest;
import com.teamplespace.materials.service.MaterialService.NoteRequest;
import com.teamplespace.materials.service.MaterialService.PatchRequest;
import com.teamplespace.materials.service.MaterialService.VerificationRequest;
import com.teamplespace.materials.service.MaterialService;
import com.teamplespace.materials.service.MaterialSummary;
import com.teamplespace.materials.service.UploadService.FileRequest;
import com.teamplespace.materials.service.UploadService.ImageRequest;
import com.teamplespace.materials.service.UploadService.UploadRequest;
import com.teamplespace.materials.service.UploadService;

import jakarta.servlet.http.HttpServletRequest;
import tools.jackson.databind.JsonNode;

// contracts/stage-2.md의 자료, 팀 메모, 댓글 경로
@RestController
@RequestMapping("/v1")
public class MaterialController {

	private final MaterialService materials;

	private final UploadService uploads;

	private final MaterialSummary summaries;

	private final MaterialComments comments;
	private final MaterialResearch research;
	private final ResearchApplications applications;
	private final MaterialVerification verifications;
	private final AuthService auth;

	public MaterialController(MaterialService materials, UploadService uploads, MaterialSummary summaries,
			MaterialComments comments, MaterialResearch research, ResearchApplications applications, MaterialVerification verifications,
			AuthService auth) {
		this.verifications = verifications;
		this.applications = applications;
		this.research = research;
		this.materials = materials;
		this.uploads = uploads;
		this.summaries = summaries;
		this.comments = comments;
		this.auth = auth;
	}

	@PostMapping("/projects/{projectId}/uploads")
	ResponseEntity<?> prepareUpload(@PathVariable UUID projectId, @RequestBody UploadRequest input,
			HttpServletRequest request) {
		return ResponseEntity.status(201).body(uploads.prepare(actor(request), projectId, input));
	}

	@PostMapping("/projects/{projectId}/images")
	ResponseEntity<?> createImage(@PathVariable UUID projectId, @RequestBody ImageRequest input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(uploads.createImage(actor(request), projectId, input, key));
	}

	@GetMapping("/projects/{projectId}/images")
	Map<String, Object> images(@PathVariable UUID projectId, @RequestParam(required = false) String cursor,
			@RequestParam(required = false) Integer limit, HttpServletRequest request) {
		return uploads.images(actor(request), projectId, cursor, limit);
	}

	// 확인한 형식으로만 내려 주고 팀원 탈퇴가 바로 반영되도록 캐시를 다시 확인하게 한다
	@GetMapping("/projects/{projectId}/images/{fileObjectId}")
	ResponseEntity<Resource> image(@PathVariable UUID projectId, @PathVariable UUID fileObjectId,
			HttpServletRequest request) {
		var file = uploads.image(actor(request), projectId, fileObjectId);
		return ResponseEntity.ok()
			.contentType(MediaType.parseMediaType(file.mimeType()))
			.cacheControl(CacheControl.noCache().cachePrivate())
			.header(HttpHeaders.CONTENT_DISPOSITION, ContentDisposition.inline().build().toString())
			.header("X-Content-Type-Options", "nosniff")
			.body(new FileSystemResource(file.path()));
	}

	@PostMapping("/projects/{projectId}/materials/file")
	ResponseEntity<?> createFile(@PathVariable UUID projectId, @RequestBody FileRequest input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(uploads.createFile(actor(request), projectId, input, key));
	}

	@PostMapping("/projects/{projectId}/materials/link")
	ResponseEntity<?> createLink(@PathVariable UUID projectId, @RequestBody LinkRequest input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(materials.createLink(actor(request), projectId, input, key));
	}

	@PostMapping("/materials/{materialId}/reprocess")
	ResponseEntity<?> reprocess(@PathVariable UUID materialId,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(materials.reprocess(actor(request), materialId, key));
	}

	@PostMapping("/materials/{materialId}/summary-jobs")
	ResponseEntity<JsonNode> summarize(@PathVariable UUID materialId, @RequestBody JsonNode input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.accepted().body(summaries.create(actor(request), materialId, key, input));
	}

	@PostMapping("/materials/{materialId}/verification-jobs")
	ResponseEntity<JsonNode> crossCheck(@PathVariable UUID materialId, @RequestBody JsonNode input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.accepted().body(verifications.create(actor(request), materialId, key, input));
	}

	@PutMapping("/materials/{materialId}/verification")
	Map<String, Object> verify(@PathVariable UUID materialId, @RequestBody VerificationRequest input,
			HttpServletRequest request) {
		return materials.verify(actor(request), materialId, input);
	}

	@PostMapping("/projects/{projectId}/research-jobs")
	ResponseEntity<JsonNode> research(@PathVariable UUID projectId, @RequestBody JsonNode input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.accepted().body(research.create(actor(request), projectId, key, input));
	}

	@PostMapping("/projects/{projectId}/research-jobs/{jobId}/apply")
	Map<String, Object> applyResearch(@PathVariable UUID projectId, @PathVariable UUID jobId,
			@RequestBody JsonNode input, HttpServletRequest request) {
		return applications.apply(actor(request), projectId, jobId, input);
	}

	@GetMapping("/projects/{projectId}/materials")
	Map<String, Object> list(@PathVariable UUID projectId, @RequestParam(required = false) String q,
			@RequestParam(required = false) String kind, @RequestParam(required = false) String status,
			@RequestParam(required = false) String cursor, @RequestParam(required = false) Integer limit,
			HttpServletRequest request) {
		return materials.list(actor(request), projectId, q, kind, status, cursor, limit);
	}

	@PostMapping("/projects/{projectId}/materials/memo")
	ResponseEntity<?> createMemo(@PathVariable UUID projectId, @RequestBody MemoRequest input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(materials.createMemo(actor(request), projectId, input, key));
	}

	@GetMapping("/materials/{materialId}")
	Map<String, Object> get(@PathVariable UUID materialId, HttpServletRequest request) {
		return materials.get(actor(request), materialId);
	}

	@PatchMapping("/materials/{materialId}")
	Map<String, Object> patch(@PathVariable UUID materialId, @RequestBody PatchRequest input,
			HttpServletRequest request) {
		return materials.patch(actor(request), materialId, input);
	}

	@DeleteMapping("/materials/{materialId}")
	Map<String, Object> delete(@PathVariable UUID materialId, @RequestBody DeleteRequest input,
			HttpServletRequest request) {
		return materials.delete(actor(request), materialId, input);
	}

	@GetMapping("/materials/{materialId}/source")
	Map<String, Object> source(@PathVariable UUID materialId, @RequestParam(required = false) UUID revisionId,
			HttpServletRequest request) {
		return materials.source(actor(request), materialId, revisionId);
	}

	@GetMapping("/materials/{materialId}/note")
	Map<String, Object> note(@PathVariable UUID materialId, HttpServletRequest request) {
		return materials.note(actor(request), materialId);
	}

	@PutMapping("/materials/{materialId}/note")
	Map<String, Object> saveNote(@PathVariable UUID materialId, @RequestBody NoteRequest input,
			HttpServletRequest request) {
		return materials.saveNote(actor(request), materialId, input);
	}

	@GetMapping("/materials/{materialId}/comments")
	Map<String, Object> comments(@PathVariable UUID materialId, @RequestParam(required = false) String cursor,
			@RequestParam(required = false) Integer limit, HttpServletRequest request) {
		return comments.list(actor(request), materialId, cursor, limit);
	}

	@PostMapping("/materials/{materialId}/comments")
	ResponseEntity<?> comment(@PathVariable UUID materialId, @RequestBody CommentRequest input,
			@RequestHeader(name = "Idempotency-Key", required = false) String key, HttpServletRequest request) {
		return ResponseEntity.status(201).body(comments.create(actor(request), materialId, input, key));
	}

	@PatchMapping("/materials/{materialId}/comments/{commentId}")
	Map<String, Object> updateComment(@PathVariable UUID materialId, @PathVariable UUID commentId,
			@RequestBody JsonNode input, HttpServletRequest request) {
		return comments.update(actor(request), materialId, commentId, input);
	}

	@DeleteMapping("/materials/{materialId}/comments/{commentId}")
	Map<String, Object> deleteComment(@PathVariable UUID materialId, @PathVariable UUID commentId,
			HttpServletRequest request) {
		return comments.delete(actor(request), materialId, commentId);
	}

	private UUID actor(HttpServletRequest request) {
		return auth.requireOnboarded(request).userId();
	}

}
