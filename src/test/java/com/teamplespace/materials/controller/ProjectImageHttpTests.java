package com.teamplespace.materials.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.awt.image.BufferedImage;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 이미지 요소 추가를 확인하려고 예제 발표 만들기를 켠다
@TestPropertySource(properties = "teamplespace.editor.sample-presentation-enabled=true")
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

	// 슬라이드에 놓을 수 있는 이미지만 최근 것부터 나눠 보여 주고 목록의 파일로 요소를 추가할 수 있다
	@Test
	void projectImagesListsOnlyImagesThatCanBePlaced() throws Exception {
		Browser owner = signup("목록 소유자");
		Browser member = signup("목록 팀원");
		Browser outsider = signup("목록 외부인");
		String project = createProject(owner, "이미지 목록");
		String other = createProject(outsider, "다른 목록");
		join(owner, member, project);
		String register = "/projects/" + project + "/images";

		String memo = member.post(register, Map.of("uploadId", upload(member, project, "메모 그림.png", "image/png", png())), 201)
			.path("fileObjectId").asString();
		String jpeg = owner.post(register, Map.of("uploadId", upload(owner, project, "사진.jpg", "image/jpeg", picture("jpg"))), 201)
			.path("fileObjectId").asString();
		owner.post(register, Map.of("uploadId", upload(owner, project, "움짤.gif", "image/gif", picture("gif"))), 201);
		outsider.post("/projects/" + other + "/images",
				Map.of("uploadId", upload(outsider, other, "남의 그림.png", "image/png", png())), 201);
		JsonNode kept = imageMaterial(owner, project, "자료 그림.png", 10);
		JsonNode removed = imageMaterial(owner, project, "지울 그림.png", 12);
		owner.request("DELETE", "/materials/" + removed.path("id").asString(),
				Map.of("expectedVersion", removed.path("version").asLong()), 200);
		// 조사 저장 때 복사한 이미지처럼 올린 파일 이름이 없는 이미지
		String copied = UUID.randomUUID().toString();
		jdbc.sql("""
				INSERT INTO file_objects (id, project_id, purpose, bucket_key, checksum, mime_type, size_bytes, state)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'research_image', ?, ?, 'image/webp', 1234, 'ready')
				""").params(copied, project, "images/" + copied, new byte[32]).update();
		String keptFile = jdbc.sql("SELECT BIN_TO_UUID(source_file_id) FROM materials WHERE id = UUID_TO_BIN(?)")
			.param(kept.path("id").asString()).query(String.class).single();

		String list = register + "?limit=3";
		JsonNode first = member.get(list);
		assertThat(ContractSchemas.validate("stage-2.schema.json#/$defs/ProjectImageList", json.writeValueAsString(first))).isEmpty();
		assertThat(first.path("items")).hasSize(3);
		JsonNode second = member.get(list + "&cursor=" + first.path("nextCursor").asString());
		assertThat(second.path("nextCursor").isNull()).isTrue();
		List<JsonNode> items = new ArrayList<>();
		for (JsonNode page : List.of(first, second)) {
			page.path("items").forEach(items::add);
		}
		assertThat(items).extracting(item -> item.path("fileObjectId").asString()).containsExactly(copied, keptFile, jpeg, memo);
		assertThat(items.get(0).path("fileName").isNull()).isTrue();
		assertThat(items.get(0).path("materialId").isNull()).isTrue();
		assertThat(items.get(1).path("fileName").asString()).isEqualTo("자료 그림.png");
		assertThat(items.get(1).path("materialId").asString()).isEqualTo(kept.path("id").asString());
		assertThat(items.get(2).path("mimeType").asString()).isEqualTo("image/jpeg");
		assertThat(items.get(3).path("fileName").asString()).isEqualTo("메모 그림.png");
		assertThat(items.get(3).path("url").asString()).isEqualTo("/v1" + register + "/" + memo);
		assertThat(items.get(3).path("sizeBytes").asLong()).isEqualTo(png().length);
		assertThat(items.get(3).path("materialId").isNull()).isTrue();

		// 목록의 파일로 요소를 추가할 수 있다
		owner.post("/projects/" + project + "/sample-presentation", null, 204);
		String slide = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").path("presentation").path("slides").get(1)
			.path("id").asString();
		for (JsonNode item : items) {
			member.request("POST", "/slides/" + slide + "/elements", imageElement(item.path("fileObjectId").asString()), 200,
					UUID.randomUUID().toString());
		}

		outsider.request("GET", register, null, 404);
		member.request("GET", register + "?limit=0", null, 422);
		assertThat(member.request("GET", register + "?cursor=" + UUID.randomUUID(), null, 422).path("error").path("code")
			.asString()).isEqualTo("INVALID_CURSOR");
	}

	private JsonNode imageMaterial(Browser browser, String project, String name, int width) throws Exception {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(width, 6, BufferedImage.TYPE_INT_RGB), "png", out);
		byte[] bytes = out.toByteArray();
		JsonNode ticket = browser.request("POST", "/projects/" + project + "/uploads", Map.of("kind", "material_file",
				"fileName", name, "mimeType", "image/png", "sizeBytes", bytes.length, "checksumSha256", sha256(bytes)), 201);
		browser.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", "image/png"));
		return browser.post("/projects/" + project + "/materials/file", Map.of("uploadId", ticket.path("uploadId").asString()), 201)
			.path("material");
	}

	private ObjectNode imageElement(String fileObjectId) {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("clientMutationId", UUID.randomUUID().toString());
		ObjectNode element = body.putObject("element");
		element.put("id", UUID.randomUUID().toString()).put("type", "image");
		element.putObject("geometry").put("x", 100).put("y", 100).put("width", 320).put("height", 240)
			.put("rotation", 0).put("z", 9);
		element.putObject("content").put("fileObjectId", fileObjectId).put("alt", "설명");
		element.putObject("style");
		return body;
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

	private static byte[] picture(String format) throws Exception {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), format, out);
		return out.toByteArray();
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
