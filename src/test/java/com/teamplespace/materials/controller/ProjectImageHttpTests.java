package com.teamplespace.materials.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.Map;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;

import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;

class ProjectImageHttpTests extends HttpIntegrationSupport {

	@Test
	void memberUploadsAnImageForTheMemoAndOnlyMembersCanReadIt() throws Exception {
		Browser owner = signup("이미지 소유자");
		Browser member = signup("이미지 팀원");
		Browser outsider = signup("이미지 외부인");
		String project = createProject(owner, "메모 이미지");
		String other = createProject(outsider, "다른 프로젝트");
		join(owner, member, project);
		JsonNode types = owner.get("/capabilities").path("uploadTypes");
		assertThat(types.valueStream().filter(type -> type.path("kind").asString().equals("image"))
			.map(type -> type.path("mimeType").asString() + " " + type.path("maxBytes").asLong()))
			.containsExactly("image/png 10485760", "image/jpeg 10485760", "image/gif 10485760", "image/webp 10485760");

		byte[] png = png();
		String uploadId = upload(member, project, "그림.png", "image/png", png);
		String path = "/projects/" + project + "/images";
		var input = Map.of("uploadId", uploadId);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/ProjectImageRequest",
				json.writeValueAsString(input))).isEmpty();
		outsider.request("POST", path, input, 404, UUID.randomUUID().toString());
		member.request("POST", path, input, 400);
		String key = UUID.randomUUID().toString();
		JsonNode image = member.request("POST", path, input, 201, key);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/ProjectImage", json.writeValueAsString(image))).isEmpty();
		assertThat(member.request("POST", path, input, 201, key)).isEqualTo(image);
		String url = image.path("url").asString();
		assertThat(url).isEqualTo("/v1" + path + "/" + image.path("fileObjectId").asString());

		// 표와 이미지를 넣은 메모를 다시 열어도 그대로다
		String markdown = "| 항목 | 값 |\n| --- | --- |\n| 비용 | 3 |\n\n![발표 그림](" + url + ")";
		String memo = member.post("/projects/" + project + "/materials/memo", Map.of("title", "그림 메모", "markdown", markdown), 201)
			.path("material").path("id").asString();
		assertThat(owner.get("/materials/" + memo + "/source").path("markdown").asString()).isEqualTo(markdown);

		var response = owner.raw("GET", url, null, Map.of());
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.body()).isEqualTo(png);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("image/png");
		assertThat(response.headers().firstValue("X-Content-Type-Options").orElseThrow()).isEqualTo("nosniff");
		assertThat(outsider.raw("GET", url, null, Map.of()).statusCode()).isEqualTo(404);
		// 다른 프로젝트 주소로는 받을 수 없다
		String elsewhere = "/v1/projects/" + other + "/images/" + image.path("fileObjectId").asString();
		assertThat(outsider.raw("GET", elsewhere, null, Map.of()).statusCode()).isEqualTo(404);
	}

	@Test
	void wrongTypesLargeFilesAndFakeImagesAreRejected() throws Exception {
		Browser owner = signup("이미지 검사 소유자");
		String project = createProject(owner, "이미지 검사");
		String prepare = "/projects/" + project + "/uploads";
		String register = "/projects/" + project + "/images";

		assertThat(owner.request("POST", prepare, ticket("그림.svg", "image/svg+xml", 10), 415).path("error").path("code")
			.asString()).isEqualTo("UPLOAD_TYPE_NOT_ALLOWED");
		assertThat(owner.request("POST", prepare, ticket("큰 그림.png", "image/png", 10L * 1024 * 1024 + 1), 413)
			.path("error").path("code").asString()).isEqualTo("UPLOAD_TOO_LARGE");

		String fake = upload(owner, project, "가짜.png", "image/png", "이미지가 아니에요".getBytes(StandardCharsets.UTF_8));
		assertThat(owner.post(register, Map.of("uploadId", fake), 422).path("error").path("code").asString())
			.isEqualTo("UPLOAD_REJECTED");

		// 용도가 다른 업로드는 서로 쓸 수 없다
		String image = upload(owner, project, "그림.png", "image/png", png());
		assertThat(owner.post("/projects/" + project + "/materials/file", Map.of("uploadId", image), 422)
			.path("error").path("code").asString()).isEqualTo("VALIDATION_FAILED");
		byte[] png = png();
		var materialTicket = owner.request("POST", prepare, Map.of("kind", "material_file", "fileName", "자료.png",
				"mimeType", "image/png", "sizeBytes", png.length, "checksumSha256", sha256(png)), 201);
		owner.raw("PUT", materialTicket.path("uploadUrl").asString(), png, Map.of("Content-Type", "image/png"));
		assertThat(owner.post(register, Map.of("uploadId", materialTicket.path("uploadId").asString()), 422)
			.path("error").path("code").asString()).isEqualTo("VALIDATION_FAILED");
	}

	private String upload(Browser browser, String project, String name, String mime, byte[] bytes) throws Exception {
		var body = Map.<String, Object>of("kind", "image", "fileName", name, "mimeType", mime, "sizeBytes", bytes.length,
				"checksumSha256", sha256(bytes));
		JsonNode ticket = browser.request("POST", "/projects/" + project + "/uploads", body, 201);
		assertThat(browser.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", mime)).statusCode())
			.isEqualTo(204);
		return ticket.path("uploadId").asString();
	}

	private static Map<String, Object> ticket(String name, String mime, long size) {
		return Map.of("kind", "image", "fileName", name, "mimeType", mime, "sizeBytes", size, "checksumSha256", "0".repeat(64));
	}

	private static byte[] png() throws Exception {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(6, 4, BufferedImage.TYPE_INT_RGB), "png", out);
		return out.toByteArray();
	}

	private static String sha256(byte[] bytes) throws Exception {
		return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
	}
}
