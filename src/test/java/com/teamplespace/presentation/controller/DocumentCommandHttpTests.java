package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.math.BigDecimal;
import java.net.http.HttpResponse;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.teamplespace.contracts.ContractSchemas;
import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 슬라이드와 요소의 추가, 삭제, 순서 변경을 실제 HTTP로 확인한다
@TestPropertySource(properties = "teamplespace.editor.sample-presentation-enabled=true")
class DocumentCommandHttpTests extends HttpIntegrationSupport {

	@Test
	void slidesAreAddedReorderedAndDeletedWithOrderVersionCheck() throws Exception {
		Browser owner = signup("소유자");
		Browser member = signup("팀원");
		String project = createProject(owner, "슬라이드 목록");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String presentationId = start.get("id").asString();
		List<String> order = ids(start.get("slideIds"));

		// 첫 슬라이드 뒤에 새 슬라이드를 넣는다
		String created = UUID.randomUUID().toString();
		ObjectNode create = command(start);
		create.put("slideId", created);
		create.put("afterSlideId", order.get(0));
		create.put("layoutId", "content");
		assertValid("SlideCreateRequest", create);
		String createKey = UUID.randomUUID().toString();
		JsonNode added = owner.request("POST", "/presentations/" + presentationId + "/slides", create, 200, createKey);
		assertValid("MutationResponse", added);
		order.add(1, created);
		assertThat(ids(added.get("slideIds"))).isEqualTo(order);
		assertThat(added.get("resource").get("version").asLong()).isEqualTo(1);
		assertThat(added.get("orderVersion").asLong()).isEqualTo(2);
		assertThat(added.get("presentationVersion").asLong()).isEqualTo(start.get("version").asLong() + 1);
		// 응답을 못 받은 것으로 보고 같은 요청을 다시 보내도 한 번만 반영된다
		assertThat(owner.request("POST", "/presentations/" + presentationId + "/slides", create, 200, createKey))
			.isEqualTo(added);
		JsonNode afterCreate = presentation(member, project);
		assertThat(ids(afterCreate.get("slideIds"))).isEqualTo(order);
		assertThat(afterCreate.get("orderVersion").asLong()).isEqualTo(2);

		// 예전 순서 버전에서 보낸 변경은 덮어쓰지 않는다
		ObjectNode stale = command(start);
		stale.set("slideIds", json.valueToTree(order));
		JsonNode conflict = member.request("PUT", "/presentations/" + presentationId + "/slide-order", stale, 409,
				UUID.randomUUID().toString());
		assertValid("ErrorResponse", conflict);
		assertThat(conflict.get("error").get("code").asString()).isEqualTo("VERSION_CONFLICT");
		assertThat(conflict.get("error").get("currentVersions").get("orderVersion").asLong()).isEqualTo(2);

		// 순서를 뒤집는다
		List<String> reversed = new ArrayList<>(order);
		Collections.reverse(reversed);
		ObjectNode reorder = command(afterCreate);
		reorder.set("slideIds", json.valueToTree(reversed));
		assertValid("SlideOrderRequest", reorder);
		JsonNode reordered = member.request("PUT", "/presentations/" + presentationId + "/slide-order", reorder, 200,
				UUID.randomUUID().toString());
		assertValid("MutationResponse", reordered);
		assertThat(ids(reordered.get("slideIds"))).isEqualTo(reversed);
		JsonNode afterOrder = presentation(owner, project);
		assertThat(ids(afterOrder.get("slideIds"))).isEqualTo(reversed);
		assertThat(ids(afterOrder.get("slides"), "id")).isEqualTo(reversed);

		// 빠지거나 겹친 순서는 받지 않는다
		for (List<String> wrong : List.of(reversed.subList(1, reversed.size()),
				List.of(reversed.get(0), reversed.get(0), reversed.get(1), reversed.get(2)))) {
			ObjectNode invalid = command(afterOrder);
			invalid.set("slideIds", json.valueToTree(wrong));
			owner.request("PUT", "/presentations/" + presentationId + "/slide-order", invalid, 422,
					UUID.randomUUID().toString());
		}

		// 요소가 있는 슬라이드를 지우면 스냅샷에서 빠지고 그 요소는 더 저장할 수 없다
		JsonNode doomed = afterOrder.get("slides").get(reversed.indexOf(order.get(0)));
		JsonNode title = doomed.get("elements").get(1);
		ObjectNode delete = command(afterOrder);
		assertValid("SlideDeleteRequest", delete);
		String deleteKey = UUID.randomUUID().toString();
		JsonNode deleted = owner.request("DELETE", "/slides/" + order.get(0), delete, 200, deleteKey);
		assertValid("MutationResponse", deleted);
		assertThat(deleted.get("tombstone").get("resourceType").asString()).isEqualTo("slide");
		assertThat(deleted.get("tombstone").get("version").asLong()).isEqualTo(doomed.get("version").asLong() + 1);
		assertThat(owner.request("DELETE", "/slides/" + order.get(0), delete, 200, deleteKey)).isEqualTo(deleted);
		reversed.remove(order.get(0));
		JsonNode afterDelete = presentation(owner, project);
		assertThat(ids(afterDelete.get("slideIds"))).isEqualTo(reversed);
		assertThat(ContractSchemas.validate("document.schema.json", afterDelete.toString())).isEmpty();
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", title.get("version").asLong());
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").putObject("content").put("text", "지워진 슬라이드의 글");
		owner.request("PATCH", "/slides/" + order.get(0) + "/elements/" + title.get("id").asString(), patch, 409,
				UUID.randomUUID().toString());
		// 이미 지운 슬라이드를 새 요청으로 다시 지울 수 없다
		owner.request("DELETE", "/slides/" + order.get(0), command(afterDelete), 409, UUID.randomUUID().toString());

		// 마지막 하나는 남긴다
		JsonNode current = afterDelete;
		while (current.get("slideIds").size() > 1) {
			owner.request("DELETE", "/slides/" + current.get("slideIds").get(0).asString(), command(current), 200,
					UUID.randomUUID().toString());
			current = presentation(owner, project);
		}
		owner.request("DELETE", "/slides/" + current.get("slideIds").get(0).asString(), command(current), 422,
				UUID.randomUUID().toString());
		assertThat(presentation(owner, project).get("slideIds")).hasSize(1);
	}

	@Test
	void elementsAreAddedAndDeletedWithVersionCheck() throws Exception {
		Browser owner = signup("소유자");
		String project = createProject(owner, "요소");
		JsonNode start = presentation(owner, project);
		JsonNode slide = start.get("slides").get(1);
		String slideId = slide.get("id").asString();
		String path = "/slides/" + slideId + "/elements";

		ObjectNode create = json.createObjectNode();
		create.put("generation", 1);
		create.put("clientMutationId", UUID.randomUUID().toString());
		String elementId = UUID.randomUUID().toString();
		create.set("element", json.readTree("""
				{"id":"%s","type":"text","geometry":{"x":80,"y":420,"width":600,"height":80,"rotation":0,"z":9},
				 "content":{"text":"새 글상자"},
				 "style":{"fontFamily":"Pretendard","fontSize":24,"fontWeight":400,"color":"#1F2933","align":"left",
				          "lineHeight":1.4}}
				""".formatted(elementId)));
		assertValid("ElementCreateRequest", create);
		String createKey = UUID.randomUUID().toString();
		JsonNode added = owner.request("POST", path, create, 200, createKey);
		assertValid("MutationResponse", added);
		assertThat(added.get("resource").get("slideId").asString()).isEqualTo(slideId);
		assertThat(added.get("elementVersion").asLong()).isEqualTo(1);
		assertThat(added.get("slideVersion").asLong()).isEqualTo(slide.get("version").asLong() + 1);
		assertThat(owner.request("POST", path, create, 200, createKey)).isEqualTo(added);
		JsonNode afterCreate = presentation(owner, project).get("slides").get(1);
		assertThat(ids(afterCreate.get("elementIds"))).contains(elementId).hasSize(slide.get("elements").size() + 1);
		assertThat(afterCreate.get("version").asLong()).isEqualTo(slide.get("version").asLong() + 1);

		// 같은 식별자, 종류에 맞지 않는 내용은 받지 않는다
		owner.request("POST", path, create, 422, UUID.randomUUID().toString());
		String style = "{\"style\":{\"fontFamily\":\"%s\",\"fontSize\":%s,\"fontWeight\":400,\"color\":\"#1F2933\","
				+ "\"align\":\"left\",\"lineHeight\":1.4}}";
		for (String wrong : List.of("{\"content\":{}}", "{\"type\":\"image\"}", "{\"style\":{\"fill\":\"#FFFFFF\"}}",
				"{\"content\":{\"text\":\"" + "가".repeat(2001) + "\"}}", style.formatted("P".repeat(101), 24),
				style.formatted("Pretendard", 401))) {
			ObjectNode invalid = create.deepCopy();
			invalid.put("clientMutationId", UUID.randomUUID().toString());
			ObjectNode element = (ObjectNode) invalid.get("element");
			element.put("id", UUID.randomUUID().toString());
			element.setAll((ObjectNode) json.readTree(wrong));
			owner.request("POST", path, invalid, 422, UUID.randomUUID().toString());
		}
		// 표현할 수 없을 만큼 큰 수는 입력 오류다
		for (String field : List.of("geometry", "style")) {
			ObjectNode huge = create.deepCopy();
			huge.put("clientMutationId", UUID.randomUUID().toString());
			ObjectNode element = (ObjectNode) huge.get("element");
			element.put("id", UUID.randomUUID().toString());
			((ObjectNode) element.get(field)).put(field.equals("geometry") ? "x" : "fontSize", new BigDecimal("1e400"));
			owner.request("POST", path, huge, 422, UUID.randomUUID().toString());
		}
		assertThat(presentation(owner, project).get("slides").get(1)).isEqualTo(afterCreate);

		// 예전 버전에서 보낸 삭제는 거절한다
		ObjectNode delete = json.createObjectNode();
		delete.put("generation", 1);
		delete.put("baseVersion", 5);
		delete.put("clientMutationId", UUID.randomUUID().toString());
		JsonNode conflict = owner.request("DELETE", path + "/" + elementId, delete, 409, UUID.randomUUID().toString());
		assertThat(conflict.get("error").get("currentVersions").get("elementVersion").asLong()).isEqualTo(1);

		delete.put("baseVersion", 1);
		assertValid("ElementDeleteRequest", delete);
		String deleteKey = UUID.randomUUID().toString();
		JsonNode deleted = owner.request("DELETE", path + "/" + elementId, delete, 200, deleteKey);
		assertValid("MutationResponse", deleted);
		assertThat(deleted.get("tombstone").get("resourceType").asString()).isEqualTo("element");
		assertThat(deleted.get("elementVersion").asLong()).isEqualTo(2);
		assertThat(owner.request("DELETE", path + "/" + elementId, delete, 200, deleteKey)).isEqualTo(deleted);
		JsonNode afterDelete = presentation(owner, project).get("slides").get(1);
		assertThat(ids(afterDelete.get("elementIds"))).doesNotContain(elementId);
		assertThat(ContractSchemas.validate("document.schema.json", presentation(owner, project).toString())).isEmpty();

		// 지운 요소는 고치거나 다시 지울 수 없다
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", 2);
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").putObject("content").put("text", "지운 요소의 글");
		owner.request("PATCH", path + "/" + elementId, patch, 409, UUID.randomUUID().toString());
		delete.put("baseVersion", 2);
		owner.request("DELETE", path + "/" + elementId, delete, 409, UUID.randomUUID().toString());
	}

	// 슬라이드 하나에 요소는 200개까지 둔다. 넘는 추가는 어느 항목인지 알리고 거절한다
	@Test
	void slidesHoldAtMostTwoHundredElements() throws Exception {
		Browser owner = signup("요소 상한");
		String project = createProject(owner, "요소 상한");
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String source = slide.get("elementIds").get(0).asString();
		for (int i = slide.get("elementIds").size(); i < 199; i++) {
			jdbc.sql("""
					INSERT INTO slide_elements (id, project_id, slide_id, type, x, y, width, height, z_order, content, style)
					SELECT UUID_TO_BIN(UUID()), project_id, slide_id, type, x, y, width, height, z_order, content, style
					FROM slide_elements WHERE id = UUID_TO_BIN(?)
					""").param(source).update();
		}
		owner.request("POST", path, textElement(), 200, UUID.randomUUID().toString());
		JsonNode rejected = owner.request("POST", path, textElement(), 422, UUID.randomUUID().toString());
		JsonNode field = rejected.get("error").get("fieldErrors").get(0);
		assertThat(field.get("field").asString()).isEqualTo("element");
		assertThat(field.get("code").asString()).isEqualTo("LIMIT_EXCEEDED");
		assertThat(presentation(owner, project).get("slides").get(1).get("elementIds")).hasSize(200);
	}

	private ObjectNode textElement() {
		ObjectNode create = json.createObjectNode();
		create.put("generation", 1);
		create.put("clientMutationId", UUID.randomUUID().toString());
		create.set("element", json.readTree("""
				{"id":"%s","type":"text","geometry":{"x":80,"y":420,"width":600,"height":80,"rotation":0,"z":9},
				 "content":{"text":"새 글상자"},
				 "style":{"fontFamily":"Pretendard","fontSize":24,"fontWeight":400,"color":"#1F2933","align":"left",
				          "lineHeight":1.4}}
				""".formatted(UUID.randomUUID())));
		return create;
	}

	@Test
	void structureChangesArriveAsEventsAndOutsidersAreRejected() throws Exception {
		Browser owner = signup("소유자");
		Browser member = signup("팀원");
		Browser stranger = signup("외부인");
		String project = createProject(owner, "구조 이벤트");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String presentationId = start.get("id").asString();
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		List<String> order = ids(start.get("slideIds"));

		ObjectNode create = command(start);
		String created = UUID.randomUUID().toString();
		create.put("slideId", created);
		owner.request("POST", "/presentations/" + presentationId + "/slides", create, 200, UUID.randomUUID().toString());
		ObjectNode element = json.createObjectNode();
		element.put("generation", 1);
		element.put("clientMutationId", UUID.randomUUID().toString());
		String elementId = UUID.randomUUID().toString();
		element.set("element", json.readTree("""
				{"id":"%s","type":"shape","geometry":{"x":10,"y":10,"width":100,"height":100,"rotation":0,"z":0},
				 "content":{"shape":"rect"},"style":{"fill":"#E8F1FA","stroke":null,"strokeWidth":0}}
				""".formatted(elementId)));
		owner.request("POST", "/slides/" + created + "/elements", element, 200, UUID.randomUUID().toString());
		ObjectNode deleteElement = json.createObjectNode();
		deleteElement.put("generation", 1);
		deleteElement.put("baseVersion", 1);
		deleteElement.put("clientMutationId", UUID.randomUUID().toString());
		owner.request("DELETE", "/slides/" + created + "/elements/" + elementId, deleteElement, 200,
				UUID.randomUUID().toString());
		JsonNode afterCreate = presentation(owner, project);
		ObjectNode reorder = command(afterCreate);
		List<String> moved = new ArrayList<>(order);
		moved.add(created);
		reorder.set("slideIds", json.valueToTree(moved));
		owner.request("PUT", "/presentations/" + presentationId + "/slide-order", reorder, 200,
				UUID.randomUUID().toString());
		JsonNode last = owner.request("DELETE", "/slides/" + created, command(presentation(owner, project)), 200,
				UUID.randomUUID().toString());

		// 다른 팀원은 스냅샷 커서 뒤의 이벤트로 같은 변경을 순서대로 받는다
		HttpResponse<Stream<String>> stream = member.lines("/projects/" + project + "/events",
				Map.of("Last-Event-ID", cursor));
		List<Map<String, String>> received = messages(stream, last.get("eventId").asString());
		assertThat(received).extracting(message -> message.get("event"))
			.containsExactly("slide.created", "element.updated", "element.deleted", "slide.order.updated",
					"slide.deleted");
		for (Map<String, String> message : received) {
			assertThat(ContractSchemas.validate("api.schema.json#/$defs/Event", message.get("data")))
				.as(message.get("event"))
				.isEmpty();
		}
		JsonNode orderEvent = json.readTree(received.get(3).get("data"));
		assertThat(ids(orderEvent.get("payload").get("slideIds"))).isEqualTo(moved);
		assertThat(orderEvent.get("presentationVersion").asLong())
			.isEqualTo(json.readTree(received.get(2).get("data")).get("presentationVersion").asLong() + 1);

		// 참여한 적 없는 사용자와 제거된 팀원은 쓸 수 없다
		removeMember(owner, project, member.userId);
		JsonNode current = presentation(owner, project);
		String slideId = current.get("slideIds").get(0).asString();
		JsonNode target = current.get("slides").get(0).get("elements").get(0);
		for (Browser blocked : List.of(stranger, member)) {
			int status = blocked == stranger ? 404 : 403;
			ObjectNode slide = command(current);
			slide.put("slideId", UUID.randomUUID().toString());
			blocked.request("POST", "/presentations/" + presentationId + "/slides", slide, status,
					UUID.randomUUID().toString());
			blocked.request("DELETE", "/slides/" + slideId, command(current), status, UUID.randomUUID().toString());
			ObjectNode same = command(current);
			same.set("slideIds", current.get("slideIds"));
			blocked.request("PUT", "/presentations/" + presentationId + "/slide-order", same, status,
					UUID.randomUUID().toString());
			ObjectNode again = element.deepCopy();
			((ObjectNode) again.get("element")).put("id", UUID.randomUUID().toString());
			blocked.request("POST", "/slides/" + slideId + "/elements", again, status, UUID.randomUUID().toString());
			blocked.request("DELETE", "/slides/" + slideId + "/elements/" + target.get("id").asString(), deleteElement,
					status, UUID.randomUUID().toString());
		}
		assertThat(presentation(owner, project)).isEqualTo(current);
		owner.request("POST", "/presentations/" + presentationId + "/slides", create, 400, null);
	}

	@Test
	void imageElementsUseOnlyThisProjectsImagesAndKeepTheirAddress() throws Exception {
		Browser owner = signup("이미지 소유자");
		Browser member = signup("이미지 팀원");
		Browser stranger = signup("이미지 외부인");
		String project = createProject(owner, "슬라이드 이미지");
		String other = createProject(stranger, "다른 프로젝트");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String png = image(owner, project, "image/png", picture("png"));
		String gif = image(owner, project, "image/gif", picture("gif"));
		String foreign = image(stranger, other, "image/png", picture("png"));

		ObjectNode create = imageElement(png);
		assertValid("ElementCreateRequest", create);
		JsonNode added = member.request("POST", path, create, 200, UUID.randomUUID().toString());
		assertValid("MutationResponse", added);
		JsonNode content = added.get("resource").get("content");
		String url = "/v1/projects/" + project + "/images/" + png;
		assertThat(content.get("url").asString()).isEqualTo(url);
		assertThat(content.get("materialId").isNull()).isTrue();
		assertThat(member.raw("GET", url, null, Map.of()).statusCode()).isEqualTo(200);

		// GIF, 다른 프로젝트의 파일, 없는 파일은 놓지 않고 팀원이 아니면 요청할 수 없다
		for (String file : List.of(gif, foreign, UUID.randomUUID().toString())) {
			owner.request("POST", path, imageElement(file), 422, UUID.randomUUID().toString());
		}
		stranger.request("POST", path, imageElement(png), 404, UUID.randomUUID().toString());

		// 이동과 설명 변경은 기존 요소와 같고 서버가 정한 주소는 남는다
		JsonNode element = presentation(owner, project).get("slides").get(1).get("elements").valueStream()
			.filter(item -> item.get("type").asString().equals("image")).findFirst().orElseThrow();
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", element.toString())).isEmpty();
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", 1);
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").putObject("content").put("fileObjectId", png).put("alt", "바꾼 설명")
			.put("url", "/v1/projects/" + other + "/images/" + png);
		((ObjectNode) patch.get("patch")).putObject("geometry").put("x", 10).put("y", 20).put("width", 300)
			.put("height", 200).put("rotation", 0).put("z", 9);
		owner.request("PATCH", path + "/" + element.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		JsonNode moved = presentation(owner, project).get("slides").get(1).get("elements").valueStream()
			.filter(item -> item.get("id").equals(element.get("id"))).findFirst().orElseThrow();
		assertThat(moved.get("content").get("alt").asString()).isEqualTo("바꾼 설명");
		assertThat(moved.get("content").get("url").asString()).isEqualTo(url);
		assertThat(moved.get("geometry").get("x").asInt()).isEqualTo(10);
		ObjectNode swap = patch.deepCopy();
		swap.put("baseVersion", 2);
		swap.put("clientMutationId", UUID.randomUUID().toString());
		((ObjectNode) swap.get("patch").get("content")).put("fileObjectId", UUID.randomUUID().toString());
		owner.request("PATCH", path + "/" + element.get("id").asString(), swap, 422, UUID.randomUUID().toString());
	}

	// 복제는 원본의 배치, 배경, 남은 요소를 새 식별자로 옮기고 묶음은 복사본 안에서만 이어진다
	@Test
	void slidesAreDuplicatedWithFreshElementsAndGroups() throws Exception {
		Browser owner = signup("복제 소유자");
		Browser member = signup("복제 팀원");
		Browser stranger = signup("복제 외부인");
		String project = createProject(owner, "슬라이드 복제");
		String other = createProject(stranger, "다른 복제");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String presentationId = start.get("id").asString();
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		String source = start.get("slideIds").get(1).asString();
		String elements = "/slides/" + source + "/elements";
		String png = image(owner, project, "image/png", picture("png"));

		// 같은 묶음 둘, 혼자인 묶음 하나, 같은 쌓임 값의 요소, 이미지, 표, 차트, 지운 요소를 둔다
		String pair = UUID.randomUUID().toString();
		for (int index = 0; index < 4; index++) {
			ObjectNode shape = json.createObjectNode();
			shape.put("generation", 1);
			shape.put("clientMutationId", UUID.randomUUID().toString());
			shape.set("element", json.readTree("""
					{"id":"%s","type":"shape","geometry":{"x":%d,"y":40,"width":100,"height":100,"rotation":15,"z":30},
					 "content":{"shape":"rect"},"style":{"fill":"#E8F1FA","stroke":null,"strokeWidth":0}}
					""".formatted(UUID.randomUUID(), 10 + index * 120)));
			if (index < 2) {
				((ObjectNode) shape.get("element").get("style")).put("groupId", pair);
			}
			else if (index == 2) {
				((ObjectNode) shape.get("element").get("style")).put("groupId", UUID.randomUUID().toString());
			}
			owner.request("POST", elements, shape, 200, UUID.randomUUID().toString());
		}
		owner.request("POST", elements, imageElement(png), 200, UUID.randomUUID().toString());
		owner.request("POST", elements, tableElement(grid(2, 3, "칸"), "{\"fontFamily\":\"Pretendard\",\"fontSize\":20,"
				+ "\"color\":\"#141820\",\"borderColor\":null,\"borderWidth\":1}"), 200, UUID.randomUUID().toString());
		owner.request("POST", elements, chartElement("{\"kind\":\"pie\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\","
				+ "\"values\":[1]}]}", "{\"fontFamily\":\"Pretendard\",\"fontSize\":18,\"color\":\"#141820\",\"palette\":[\"#285BDD\"]}"),
				200, UUID.randomUUID().toString());
		ObjectNode doomed = textElement();
		String doomedId = doomed.get("element").get("id").asString();
		owner.request("POST", elements, doomed, 200, UUID.randomUUID().toString());
		ObjectNode drop = json.createObjectNode();
		drop.put("generation", 1);
		drop.put("baseVersion", 1);
		drop.put("clientMutationId", UUID.randomUUID().toString());
		owner.request("DELETE", elements + "/" + doomedId, drop, 200, UUID.randomUUID().toString());
		owner.request("PATCH", "/slides/" + source,
				background(1, json.readTree("{\"type\":\"image\",\"fileObjectId\":\"%s\",\"fit\":\"contain\"}".formatted(png))), 200,
				UUID.randomUUID().toString());
		JsonNode before = presentation(owner, project);
		JsonNode original = before.get("slides").get(1);

		String copy = UUID.randomUUID().toString();
		ObjectNode create = command(before);
		create.put("slideId", copy);
		create.put("afterSlideId", source);
		create.put("sourceSlideId", source);
		assertValid("SlideCreateRequest", create);
		String key = UUID.randomUUID().toString();
		JsonNode added = member.request("POST", "/presentations/" + presentationId + "/slides", create, 200, key);
		assertValid("MutationResponse", added);
		assertThat(member.request("POST", "/presentations/" + presentationId + "/slides", create, 200, key)).isEqualTo(added);
		assertThat(ids(added.get("slideIds")).indexOf(copy)).isEqualTo(2);
		JsonNode duplicate = added.get("resource");
		assertThat(duplicate.get("id").asString()).isEqualTo(copy);
		assertThat(duplicate.get("version").asLong()).isEqualTo(1);
		assertThat(duplicate.get("layoutId")).isEqualTo(original.get("layoutId"));
		assertThat(duplicate.get("background")).isEqualTo(original.get("background"));
		assertThat(ids(duplicate.get("elements"), "id")).isEqualTo(ids(duplicate.get("elementIds")));
		assertThat(duplicate.get("elements")).hasSize(original.get("elements").size());
		assertThat(ids(duplicate.get("elements"), "id")).doesNotContain(doomedId).doesNotContainAnyElementsOf(ids(original.get("elements"), "id"));
		Map<String, String> groups = new java.util.HashMap<>();
		for (int index = 0; index < original.get("elements").size(); index++) {
			JsonNode from = original.get("elements").get(index);
			JsonNode to = duplicate.get("elements").get(index);
			assertThat(to.get("slideId").asString()).isEqualTo(copy);
			assertThat(to.get("version").asLong()).isEqualTo(1);
			assertThat(to.get("type")).isEqualTo(from.get("type"));
			assertThat(to.get("geometry")).isEqualTo(from.get("geometry"));
			assertThat(to.get("content")).isEqualTo(from.get("content"));
			assertThat(to.get("sourceRefs")).isEqualTo(from.get("sourceRefs"));
			ObjectNode fromStyle = (ObjectNode) from.get("style").deepCopy();
			ObjectNode toStyle = (ObjectNode) to.get("style").deepCopy();
			assertThat(toStyle.has("groupId")).isEqualTo(fromStyle.has("groupId"));
			if (fromStyle.has("groupId")) {
				String fresh = toStyle.remove("groupId").asString();
				String old = fromStyle.remove("groupId").asString();
				assertThat(fresh).isNotEqualTo(old);
				// 원본의 묶음 하나가 복사본의 묶음 하나로 바뀐다
				assertThat(groups.computeIfAbsent(old, ignored -> fresh)).isEqualTo(fresh);
			}
			assertThat(toStyle).isEqualTo(fromStyle);
		}
		assertThat(groups).hasSize(2);
		assertThat(new java.util.HashSet<>(groups.values())).hasSize(2);
		assertThat(duplicate.get("elements").valueStream().map(e -> e.get("type").asString()).filter(List.of("table", "chart")::contains))
			.containsExactlyInAnyOrder("table", "chart");
		JsonNode after = presentation(owner, project);
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Presentation", after.toString())).isEmpty();
		assertThat(after.get("slides").get(2)).isEqualTo(duplicate);
		assertThat(after.get("slides").get(1)).isEqualTo(original);

		// 원본과 복사본은 서로의 수정에 영향을 받지 않는다
		JsonNode sourceShape = original.get("elements").get(0);
		JsonNode copiedShape = duplicate.get("elements").get(0);
		owner.request("PATCH", elements + "/" + sourceShape.get("id").asString(), move(sourceShape, 500), 200,
				UUID.randomUUID().toString());
		owner.request("PATCH", "/slides/" + copy + "/elements/" + copiedShape.get("id").asString(), move(copiedShape, 700), 200,
				UUID.randomUUID().toString());
		JsonNode moved = presentation(owner, project);
		assertThat(moved.get("slides").get(1).get("elements").get(0).get("geometry").get("x").asInt()).isEqualTo(500);
		assertThat(moved.get("slides").get(2).get("elements").get(0).get("geometry").get("x").asInt()).isEqualTo(700);

		// 다른 팀원은 복사된 요소가 담긴 slide.created를 받는다
		JsonNode created = messages(member.lines("/projects/" + project + "/events", Map.of("Last-Event-ID", cursor)),
				added.get("eventId").asString()).stream().filter(message -> message.get("event").equals("slide.created"))
			.map(message -> json.readTree(message.get("data"))).reduce((first, second) -> second).orElseThrow();
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/Event", created.toString())).isEmpty();
		assertThat(created.get("payload").get("resource")).isEqualTo(duplicate);

		// 배치를 함께 보내거나 쓸 수 없는 원본은 거절하고 다른 프로젝트 슬라이드인지 드러내지 않는다
		JsonNode current = presentation(owner, project);
		ObjectNode layout = command(current);
		layout.put("slideId", UUID.randomUUID().toString());
		layout.put("sourceSlideId", source);
		layout.put("layoutId", "content");
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/SlideCreateRequest", layout.toString())).isNotEmpty();
		owner.request("POST", "/presentations/" + presentationId + "/slides", layout, 422, UUID.randomUUID().toString());
		layout.putNull("layoutId");
		owner.request("POST", "/presentations/" + presentationId + "/slides", layout, 422, UUID.randomUUID().toString());
		String foreign = presentation(stranger, other).get("slideIds").get(0).asString();
		String removed = current.get("slideIds").get(3).asString();
		owner.request("DELETE", "/slides/" + removed, command(current), 200, UUID.randomUUID().toString());
		current = presentation(owner, project);
		for (String wrong : List.of(foreign, removed, UUID.randomUUID().toString(), "슬라이드")) {
			ObjectNode body = command(current);
			body.put("slideId", UUID.randomUUID().toString());
			body.put("sourceSlideId", wrong);
			JsonNode error = owner.request("POST", "/presentations/" + presentationId + "/slides", body, 422,
					UUID.randomUUID().toString());
			assertThat(error.toString()).doesNotContain(foreign);
		}
		ObjectNode stale = command(current);
		stale.put("slideId", UUID.randomUUID().toString());
		stale.put("sourceSlideId", source);
		stale.put("orderVersion", current.get("orderVersion").asLong() - 1);
		owner.request("POST", "/presentations/" + presentationId + "/slides", stale, 409, UUID.randomUUID().toString());

		// 팀원이 아니거나 제거된 팀원은 복제할 수 없다
		ObjectNode blocked = command(current);
		blocked.put("slideId", UUID.randomUUID().toString());
		blocked.put("sourceSlideId", source);
		stranger.request("POST", "/presentations/" + presentationId + "/slides", blocked, 404, UUID.randomUUID().toString());
		removeMember(owner, project, member.userId);
		member.request("POST", "/presentations/" + presentationId + "/slides", blocked, 403, UUID.randomUUID().toString());
		assertThat(presentation(owner, project)).isEqualTo(current);

		// 지난 세대의 슬라이드는 원본이 될 수 없다
		jdbc.sql("UPDATE slides SET generation = 0 WHERE id = UUID_TO_BIN(?)").param(source).update();
		owner.request("POST", "/presentations/" + presentationId + "/slides", blocked, 422, UUID.randomUUID().toString());
	}

	private ObjectNode move(JsonNode element, int x) {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("baseVersion", element.get("version").asLong());
		body.put("editGroupId", UUID.randomUUID().toString());
		body.put("clientMutationId", UUID.randomUUID().toString());
		ObjectNode geometry = body.putObject("patch").putObject("geometry");
		geometry.setAll((ObjectNode) element.get("geometry").deepCopy());
		geometry.put("x", x);
		return body;
	}

	// 배경은 세대만 확인하고 마지막 저장이 이긴다. 정하지 않은 슬라이드에는 항목이 없다
	@Test
	void slideBackgroundsAreSetAndClearedWithGenerationCheck() throws Exception {
		Browser owner = signup("배경 소유자");
		Browser member = signup("배경 팀원");
		Browser stranger = signup("배경 외부인");
		String project = createProject(owner, "슬라이드 배경");
		String other = createProject(stranger, "다른 배경");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		JsonNode target = start.get("slides").get(1);
		String slideId = target.get("id").asString();
		String path = "/slides/" + slideId;
		String png = image(owner, project, "image/png", picture("png"));
		String gif = image(owner, project, "image/gif", picture("gif"));
		String foreign = image(stranger, other, "image/png", picture("png"));
		String pdf = document(owner, project);

		ObjectNode color = background(1, json.readTree("{\"type\":\"color\",\"color\":\"#FFFFFF\"}"));
		assertValid("SlideUpdateRequest", color);
		String key = UUID.randomUUID().toString();
		JsonNode painted = member.request("PATCH", path, color, 200, key);
		assertValid("MutationResponse", painted);
		assertThat(painted.get("background")).isEqualTo(color.get("patch").get("background"));
		assertThat(painted.get("slideVersion").asLong()).isEqualTo(target.get("version").asLong() + 1);
		assertThat(painted.get("presentationVersion").asLong()).isEqualTo(start.get("version").asLong() + 1);
		assertThat(member.request("PATCH", path, color, 200, key)).isEqualTo(painted);
		member.request("PATCH", path, background(1, json.nullNode()), 409, key);
		JsonNode snapshot = presentation(owner, project);
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Presentation", snapshot.toString())).isEmpty();
		assertThat(snapshot.get("slides").get(1).get("background")).isEqualTo(painted.get("background"));
		assertThat(snapshot.get("slides").get(0).has("background")).isFalse();
		assertThat(snapshot.get("orderVersion")).isEqualTo(start.get("orderVersion"));

		JsonNode gradient = json.readTree("{\"type\":\"gradient\",\"startColor\":\"#112233\",\"endColor\":\"#445566\",\"angle\":45}");
		assertThat(owner.request("PATCH", path, background(1, gradient), 200, UUID.randomUUID().toString()).get("background"))
			.isEqualTo(gradient);
		// 이미지는 서버가 주소를 붙이고 fit은 보낸 때만 담긴다
		String url = "/v1/projects/" + project + "/images/" + png;
		JsonNode fitted = owner.request("PATCH", path,
				background(1, json.readTree("{\"type\":\"image\",\"fileObjectId\":\"%s\",\"fit\":\"contain\"}".formatted(png))), 200,
				UUID.randomUUID().toString()).get("background");
		assertThat(fitted.get("url").asString()).isEqualTo(url);
		assertThat(fitted.get("fit").asString()).isEqualTo("contain");
		ObjectNode plain = background(1, json.readTree("{\"type\":\"image\",\"fileObjectId\":\"%s\"}".formatted(png)));
		JsonNode cover = owner.request("PATCH", path, plain, 200, UUID.randomUUID().toString());
		assertThat(cover.get("background").has("fit")).isFalse();
		assertThat(cover.get("background").get("url").asString()).isEqualTo(url);
		// 같은 값을 다시 저장해도 요소 수정처럼 버전을 올리고 알린다
		plain.put("clientMutationId", UUID.randomUUID().toString());
		JsonNode again = owner.request("PATCH", path, plain, 200, UUID.randomUUID().toString());
		assertThat(again.get("slideVersion").asLong()).isEqualTo(cover.get("slideVersion").asLong() + 1);
		assertThat(presentation(owner, project).get("slides").get(1).get("background")).isEqualTo(cover.get("background"));

		// 형식이 틀리거나 놓을 수 없는 파일은 거절한다
		List<String> wrong = new ArrayList<>(List.of("{\"type\":\"pattern\"}", "{\"type\":\"color\"}",
				"{\"type\":\"color\",\"color\":\"white\"}", "{\"type\":\"color\",\"color\":\"#FFFFFF\",\"opacity\":1}",
				"{\"color\":\"#FFFFFF\"}", "{\"type\":\"gradient\",\"startColor\":\"#112233\",\"endColor\":\"#445566\"}",
				"{\"type\":\"gradient\",\"startColor\":\"#112233\",\"endColor\":\"#445566\",\"angle\":361}",
				"{\"type\":\"gradient\",\"startColor\":\"#112233\",\"endColor\":\"#445566\",\"angle\":-1}",
				"{\"type\":\"image\",\"fileObjectId\":\"%s\",\"url\":\"%s\"}".formatted(png, url),
				"{\"type\":\"image\",\"fileObjectId\":\"%s\",\"fit\":\"stretch\"}".formatted(png),
				"{\"type\":\"image\",\"fileObjectId\":\"그림\"}", "{\"type\":\"image\"}", "\"#FFFFFF\"", "[]"));
		for (String file : List.of(gif, foreign, pdf, UUID.randomUUID().toString())) {
			wrong.add("{\"type\":\"image\",\"fileObjectId\":\"%s\"}".formatted(file));
		}
		for (String value : wrong) {
			owner.request("PATCH", path, background(1, json.readTree(value)), 422, UUID.randomUUID().toString());
		}
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/SlideUpdateRequest",
				background(1, json.readTree(wrong.get(8))).toString())).isNotEmpty();
		ObjectNode empty = background(1, json.nullNode());
		((ObjectNode) empty.get("patch")).remove("background");
		ObjectNode extra = background(1, json.nullNode());
		((ObjectNode) extra.get("patch")).put("layoutId", "content");
		ObjectNode versioned = background(1, json.nullNode());
		versioned.put("baseVersion", 1);
		ObjectNode bare = background(1, json.nullNode());
		bare.remove("patch");
		for (ObjectNode body : List.of(empty, extra, versioned, bare)) {
			owner.request("PATCH", path, body, 422, UUID.randomUUID().toString());
		}
		owner.request("PATCH", path, plain, 400, null);
		JsonNode conflict = owner.request("PATCH", path, background(2, json.nullNode()), 409, UUID.randomUUID().toString());
		assertThat(conflict.get("error").get("currentVersions").get("slideVersion").asLong())
			.isEqualTo(again.get("slideVersion").asLong());

		// null은 배경을 지우고 스냅샷에서 항목이 빠진다
		JsonNode cleared = member.request("PATCH", path, background(1, json.nullNode()), 200, UUID.randomUUID().toString());
		assertValid("MutationResponse", cleared);
		assertThat(cleared.get("background").isNull()).isTrue();
		assertThat(presentation(owner, project).get("slides").get(1).has("background")).isFalse();

		// 다른 팀원은 같은 변경을 slide.updated 이벤트로 받는다
		List<Map<String, String>> received = messages(member.lines("/projects/" + project + "/events",
				Map.of("Last-Event-ID", cursor)), cleared.get("eventId").asString())
			.stream().filter(message -> message.get("event").equals("slide.updated")).toList();
		assertThat(received).hasSize(6);
		for (Map<String, String> message : received) {
			assertThat(ContractSchemas.validate("api.schema.json#/$defs/Event", message.get("data"))).isEmpty();
		}
		JsonNode last = json.readTree(received.get(5).get("data"));
		assertThat(last.get("resourceId").asString()).isEqualTo(slideId);
		assertThat(last.get("resourceVersion").asLong()).isEqualTo(cleared.get("slideVersion").asLong());
		assertThat(last.get("presentationVersion").asLong()).isEqualTo(cleared.get("presentationVersion").asLong());
		assertThat(last.get("payload").get("background").isNull()).isTrue();
		assertThat(last.get("payload").get("slideVersion")).isEqualTo(cleared.get("slideVersion"));

		// 팀원이 아니거나 제거된 팀원, 다른 프로젝트의 슬라이드는 바꿀 수 없다
		String otherSlide = presentation(stranger, other).get("slideIds").get(0).asString();
		owner.request("PATCH", "/slides/" + otherSlide, color, 404, UUID.randomUUID().toString());
		owner.request("PATCH", "/slides/" + UUID.randomUUID(), color, 404, UUID.randomUUID().toString());
		stranger.request("PATCH", path, color, 404, UUID.randomUUID().toString());
		removeMember(owner, project, member.userId);
		member.request("PATCH", path, color, 403, UUID.randomUUID().toString());
		JsonNode current = presentation(owner, project);
		assertThat(current.get("slides").get(1).has("background")).isFalse();

		// 지운 슬라이드와 지난 세대의 슬라이드는 버전 충돌이다
		String removed = current.get("slideIds").get(2).asString();
		owner.request("DELETE", "/slides/" + removed, command(current), 200, UUID.randomUUID().toString());
		owner.request("PATCH", "/slides/" + removed, color, 409, UUID.randomUUID().toString());
		jdbc.sql("UPDATE presentations SET generation = generation + 1 WHERE id = UUID_TO_BIN(?)")
			.param(current.get("id").asString()).update();
		owner.request("PATCH", path, color, 409, UUID.randomUUID().toString());
		owner.request("PATCH", path, background(2, json.nullNode()), 409, UUID.randomUUID().toString());
	}

	private ObjectNode background(long generation, JsonNode value) {
		ObjectNode body = json.createObjectNode();
		body.put("generation", generation);
		body.put("clientMutationId", UUID.randomUUID().toString());
		body.putObject("patch").set("background", value);
		return body;
	}

	// 자료로 올린 PDF 원본 파일의 식별자
	private String document(Browser browser, String project) throws Exception {
		byte[] bytes;
		try (PDDocument pdf = new PDDocument(); ByteArrayOutputStream out = new ByteArrayOutputStream()) {
			pdf.addPage(new PDPage());
			pdf.save(out);
			bytes = out.toByteArray();
		}
		var body = Map.<String, Object>of("kind", "material_pdf", "fileName", "자료.pdf", "mimeType", "application/pdf",
				"sizeBytes", bytes.length,
				"checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
		JsonNode ticket = browser.request("POST", "/projects/" + project + "/uploads", body, 201);
		browser.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", "application/pdf"));
		String material = browser.post("/projects/" + project + "/materials/file",
				Map.of("uploadId", ticket.path("uploadId").asString()), 201).path("material").path("id").asString();
		return jdbc.sql("SELECT BIN_TO_UUID(source_file_id) FROM materials WHERE id = UUID_TO_BIN(?)").param(material)
			.query(String.class).single();
	}

	// 공통 속성은 글상자, 도형, 이미지 모두 저장되고 스냅샷과 이벤트에 그대로 나온다
	@Test
	void commonStylesAreStoredForEveryElementType() throws Exception {
		Browser owner = signup("공통 속성 소유자");
		Browser member = signup("공통 속성 팀원");
		String project = createProject(owner, "공통 속성");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		ObjectNode common = (ObjectNode) json.readTree("""
				{"opacity":0.5,"shadow":{"color":"#000000","blur":12,"offsetX":-4,"offsetY":6,"opacity":0.3},
				 "locked":true,"groupId":"%s","flipX":true,"flipY":false}
				""".formatted(UUID.randomUUID()));

		ObjectNode create = json.createObjectNode();
		create.put("generation", 1);
		create.put("clientMutationId", UUID.randomUUID().toString());
		String textId = UUID.randomUUID().toString();
		create.set("element", json.readTree("""
				{"id":"%s","type":"text","geometry":{"x":80,"y":420,"width":600,"height":80,"rotation":0,"z":9},
				 "content":{"text":"공통 속성"},
				 "style":{"fontFamily":"Pretendard","fontSize":24,"fontWeight":400,"color":"#1F2933","align":"left",
				          "lineHeight":1.4}}
				""".formatted(textId)));
		ObjectNode textStyle = (ObjectNode) create.get("element").get("style");
		textStyle.setAll(common);
		assertValid("ElementCreateRequest", create);
		JsonNode text = owner.request("POST", path, create, 200, UUID.randomUUID().toString());
		assertThat(text.get("resource").get("style")).isEqualTo(textStyle);

		// 이미지는 공통 속성만 받는다
		String png = image(owner, project, "image/png", picture("png"));
		ObjectNode imageCreate = imageElement(png);
		ObjectNode imageStyle = ((ObjectNode) imageCreate.get("element").get("style")).put("opacity", 0.8).put("flipY", true);
		JsonNode image = owner.request("POST", path, imageCreate, 200, UUID.randomUUID().toString());
		assertThat(image.get("resource").get("style")).isEqualTo(imageStyle);
		String imagePath = path + "/" + imageCreate.get("element").get("id").asString();
		ObjectNode patch = json.createObjectNode();
		patch.put("generation", 1);
		patch.put("baseVersion", 1);
		patch.put("editGroupId", UUID.randomUUID().toString());
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.putObject("patch").set("style", common);
		JsonNode patched = owner.request("PATCH", imagePath, patch, 200, UUID.randomUUID().toString());
		assertThat(patched.get("resource").get("style")).isEqualTo(common);

		JsonNode elements = member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides").get(1).get("elements");
		for (JsonNode element : elements) {
			assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", element.toString())).isEmpty();
		}
		assertThat(elements.valueStream().filter(e -> e.get("id").asString().equals(textId)).findFirst().orElseThrow()
			.get("style")).isEqualTo(textStyle);
		assertThat(elements.valueStream().filter(e -> e.get("type").asString().equals("image")).findFirst().orElseThrow()
			.get("style")).isEqualTo(common);
		List<Map<String, String>> events = messages(member.lines("/projects/" + project + "/events",
				Map.of("Last-Event-ID", cursor)), patched.get("eventId").asString());
		JsonNode created = json.readTree(events.stream().filter(m -> m.get("id").equals(text.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(created.get("payload").get("resource").get("style")).isEqualTo(textStyle);
		JsonNode updated = json.readTree(events.stream().filter(m -> m.get("id").equals(patched.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(updated.get("payload").get("resource").get("style")).isEqualTo(common);

		// 범위를 벗어난 값과 모르는 키는 받지 않고 저장한 값이 남는다
		patch.put("baseVersion", patched.get("elementVersion").asLong());
		for (String bad : List.of("{\"opacity\":1.5}", "{\"opacity\":-0.1}", "{\"opacity\":\"0.5\"}", "{\"locked\":\"true\"}",
				"{\"flipX\":1}", "{\"groupId\":\"group\"}", "{\"groupId\":\"" + UUID.randomUUID().toString().toUpperCase() + "\"}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":101,\"offsetX\":0,\"offsetY\":0,\"opacity\":0.5}}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":0,\"offsetX\":-101,\"offsetY\":0,\"opacity\":0.5}}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":0,\"offsetX\":0,\"offsetY\":101,\"opacity\":0.5}}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":0,\"offsetX\":0,\"offsetY\":0,\"opacity\":2}}",
				"{\"shadow\":{\"color\":\"black\",\"blur\":0,\"offsetX\":0,\"offsetY\":0,\"opacity\":0.5}}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":0,\"offsetX\":0,\"offsetY\":0}}",
				"{\"shadow\":{\"color\":\"#000000\",\"blur\":0,\"offsetX\":0,\"offsetY\":0,\"opacity\":0.5,\"spread\":1}}",
				"{\"rotate\":true}", "{\"fill\":\"#FFFFFF\"}")) {
			patch.put("clientMutationId", UUID.randomUUID().toString());
			patch.putObject("patch").set("style", json.readTree(bad));
			assertThat(owner.request("PATCH", imagePath, patch, 422, UUID.randomUUID().toString()).get("error").get("code")
				.asString()).isEqualTo("VALIDATION_FAILED");
		}
		ObjectNode unknown = textStyle.deepCopy().put("spacing", 2);
		ObjectNode invalid = create.deepCopy();
		invalid.put("clientMutationId", UUID.randomUUID().toString());
		((ObjectNode) invalid.get("element")).put("id", UUID.randomUUID().toString()).set("style", unknown);
		owner.request("POST", path, invalid, 422, UUID.randomUUID().toString());
		assertThat(member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation").get("slides")
			.get(1).get("elements").valueStream().filter(e -> e.get("type").asString().equals("image")).findFirst()
			.orElseThrow().get("style")).isEqualTo(common);
	}

	// 새 도형은 추가와 수정이 저장되고 스냅샷과 이벤트에 그대로 나온다. 종류에 맞지 않는 항목은 받지 않는다
	@Test
	void newShapesAreStoredAndMismatchedItemsAreRefused() throws Exception {
		Browser owner = signup("도형 소유자");
		Browser member = signup("도형 팀원");
		String project = createProject(owner, "도형 종류");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		List<String> shapes = List.of("""
				{"shape":"line"}|{"fill":null,"stroke":"#141820","strokeWidth":4,"strokeDash":"dash","lineStart":"none","lineEnd":"arrow"}""", """
				{"shape":"triangle"}|{"fill":"#285BDD","stroke":null,"strokeWidth":0,"strokeDash":"solid",
				 "gradient":{"startColor":"#285BDD","endColor":"#FFFFFF","angle":90}}""", """
				{"shape":"star","points":12,"innerRatio":0.2}|{"fill":"#FFC857","stroke":"#E8611F","strokeWidth":2,"strokeDash":"dot"}""", """
				{"shape":"polygon","sides":5}|{"fill":"#2F5D46","stroke":null,"strokeWidth":0}""", """
				{"shape":"bubble"}|{"fill":"#FFFFFF","stroke":"#141820","strokeWidth":2,"cornerRadius":24}""");
		List<JsonNode> added = new ArrayList<>();
		for (String shape : shapes) {
			String[] parts = shape.split("\\|");
			JsonNode created = owner.request("POST", path, shapeElement(parts[0], parts[1]), 200, UUID.randomUUID().toString());
			assertThat(created.get("resource").get("content")).isEqualTo(json.readTree(parts[0]));
			assertThat(created.get("resource").get("style")).isEqualTo(json.readTree(parts[1]));
			added.add(created.get("resource"));
		}

		// 별과 다각형의 항목, 선 끝 모양은 수정으로 바꿀 수 있다
		JsonNode star = added.get(2);
		ObjectNode patch = shapePatch(star);
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"shape\":\"star\",\"points\":4,\"innerRatio\":0.8}"));
		JsonNode starSaved = owner.request("PATCH", path + "/" + star.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		JsonNode polygon = added.get(3);
		patch = shapePatch(polygon);
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"shape\":\"polygon\",\"sides\":12}"));
		owner.request("PATCH", path + "/" + polygon.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		JsonNode line = added.get(0);
		ObjectNode lineStyle = ((ObjectNode) line.get("style")).deepCopy().put("lineStart", "arrow");
		patch = shapePatch(line);
		((ObjectNode) patch.get("patch")).set("style", lineStyle);
		JsonNode lineSaved = owner.request("PATCH", path + "/" + line.get("id").asString(), patch, 200, UUID.randomUUID().toString());

		JsonNode elements = member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides").get(1).get("elements");
		for (JsonNode element : elements) {
			assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", element.toString())).isEmpty();
		}
		assertThat(find(elements, star).get("content").get("points").asInt()).isEqualTo(4);
		assertThat(find(elements, polygon).get("content").get("sides").asInt()).isEqualTo(12);
		assertThat(find(elements, line).get("style")).isEqualTo(lineStyle);
		assertThat(find(elements, added.get(4)).get("style").get("cornerRadius").asInt()).isEqualTo(24);
		List<Map<String, String>> events = messages(member.lines("/projects/" + project + "/events",
				Map.of("Last-Event-ID", cursor)), lineSaved.get("eventId").asString());
		JsonNode starEvent = json.readTree(events.stream().filter(m -> m.get("id").equals(starSaved.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(starEvent.get("payload").get("resource").get("content").get("innerRatio").asDouble()).isEqualTo(0.8);

		// 모르는 도형, 범위 밖 값, 종류에 맞지 않는 항목은 추가하지 않는다
		String plain = "{\"fill\":\"#FFFFFF\",\"stroke\":null,\"strokeWidth\":0}";
		String lineOnly = "{\"fill\":null,\"stroke\":\"#141820\",\"strokeWidth\":2}";
		for (String bad : List.of("{\"shape\":\"arrow\"}|" + plain, "{\"shape\":\"star\",\"points\":3}|" + plain,
				"{\"shape\":\"star\",\"points\":13}|" + plain, "{\"shape\":\"star\",\"points\":5.5}|" + plain,
				"{\"shape\":\"star\",\"innerRatio\":0.1}|" + plain, "{\"shape\":\"star\",\"innerRatio\":0.9}|" + plain,
				"{\"shape\":\"polygon\",\"sides\":4}|" + plain, "{\"shape\":\"polygon\",\"sides\":13}|" + plain,
				"{\"shape\":\"polygon\",\"points\":5}|" + plain, "{\"shape\":\"star\",\"sides\":6}|" + plain,
				"{\"shape\":\"triangle\",\"innerRatio\":0.5}|" + plain,
				"{\"shape\":\"rect\"}|{\"fill\":\"#FFFFFF\",\"stroke\":null,\"strokeWidth\":0,\"strokeDash\":\"dashed\"}",
				"{\"shape\":\"line\"}|{\"fill\":null,\"stroke\":\"#141820\",\"strokeWidth\":2,\"lineEnd\":\"circle\"}",
				"{\"shape\":\"rect\"}|{\"fill\":\"#FFFFFF\",\"stroke\":null,\"strokeWidth\":0,\"lineEnd\":\"arrow\"}",
				"{\"shape\":\"line\"}|{\"fill\":null,\"stroke\":\"#141820\",\"strokeWidth\":2,"
						+ "\"gradient\":{\"startColor\":\"#000000\",\"endColor\":\"#FFFFFF\",\"angle\":0}}",
				"{\"shape\":\"line\"}|{\"stroke\":\"#141820\",\"strokeWidth\":2}")) {
			String[] parts = bad.split("\\|");
			assertThat(owner.request("POST", path, shapeElement(parts[0], parts[1]), 422, UUID.randomUUID().toString())
				.get("error").get("code").asString()).isEqualTo("VALIDATION_FAILED");
		}

		// 한쪽만 바꾸는 수정도 저장된 다른 쪽과 맞아야 한다
		JsonNode current = find(member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides").get(1).get("elements"), line);
		patch = shapePatch(current);
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"shape\":\"rect\"}"));
		owner.request("PATCH", path + "/" + line.get("id").asString(), patch, 422, UUID.randomUUID().toString());
		JsonNode triangle = added.get(1);
		patch = shapePatch(triangle);
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"shape\":\"line\"}"));
		owner.request("PATCH", path + "/" + triangle.get("id").asString(), patch, 422, UUID.randomUUID().toString());
		JsonNode bubble = added.get(4);
		patch = shapePatch(bubble);
		((ObjectNode) patch.get("patch")).set("style", ((ObjectNode) bubble.get("style")).deepCopy().put("lineEnd", "arrow"));
		owner.request("PATCH", path + "/" + bubble.get("id").asString(), patch, 422, UUID.randomUUID().toString());
		// 선 끝 모양을 함께 빼면 선을 사각형으로 바꿀 수 있다
		patch = shapePatch(current);
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"shape\":\"rect\"}"));
		((ObjectNode) patch.get("patch")).set("style", json.readTree(lineOnly));
		JsonNode rect = owner.request("PATCH", path + "/" + line.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		assertThat(rect.get("resource").get("content").get("shape").asString()).isEqualTo("rect");
	}

	// 서식 구간과 문단 스타일이 저장되고 구간 위치는 UTF-16 코드 단위로 판정한다
	@Test
	void textRangesAreStoredAndCheckedInUtf16Units() throws Exception {
		Browser owner = signup("서식 소유자");
		Browser member = signup("서식 팀원");
		String project = createProject(owner, "글상자 서식");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		ObjectNode create = json.createObjectNode();
		create.put("generation", 1);
		create.put("clientMutationId", UUID.randomUUID().toString());
		String id = UUID.randomUUID().toString();
		create.set("element", json.readTree("""
				{"id":"%s","type":"text","geometry":{"x":80,"y":420,"width":600,"height":120,"rotation":0,"z":9},
				 "content":{"text":"팀 목표 😀\\n발표 준비","ranges":[{"start":0,"end":2,"bold":true},
				   {"start":5,"end":7,"color":"#E8611F"},{"start":8,"end":10,"italic":true,"underline":true,"strike":false}]},
				 "style":{"fontFamily":"Pretendard","fontSize":28,"fontWeight":400,"color":"#141820","align":"left",
				          "lineHeight":1.4,"italic":false,"underline":true,"strike":false,"list":"bullet",
				          "verticalAlign":"middle","letterSpacing":-0.2}}
				""".formatted(id)));
		JsonNode element = create.get("element");
		assertValid("ElementCreateRequest", create);
		JsonNode added = owner.request("POST", path, create, 200, UUID.randomUUID().toString());
		assertThat(added.get("resource").get("content")).isEqualTo(element.get("content"));
		assertThat(added.get("resource").get("style")).isEqualTo(element.get("style"));

		// 이모지 두 개는 네 단위라 0에서 4까지가 글 안이다. 맞닿은 구간과 대리 쌍 가운데 위치도 받는다
		String elementPath = path + "/" + id;
		ObjectNode patch = shapePatch(added.get("resource"));
		JsonNode emoji = json.readTree("""
				{"text":"😀😀","ranges":[{"start":0,"end":1,"bold":true},{"start":1,"end":4,"color":"#285BDD"}]}""");
		((ObjectNode) patch.get("patch")).set("content", emoji);
		JsonNode saved = owner.request("PATCH", elementPath, patch, 200, UUID.randomUUID().toString());
		assertThat(saved.get("resource").get("content")).isEqualTo(emoji);
		JsonNode stored = find(member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides").get(1).get("elements"), saved.get("resource"));
		assertThat(stored.get("content")).isEqualTo(emoji);
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", stored.toString())).isEmpty();
		List<Map<String, String>> events = messages(member.lines("/projects/" + project + "/events",
				Map.of("Last-Event-ID", cursor)), saved.get("eventId").asString());
		JsonNode event = json.readTree(events.stream().filter(m -> m.get("id").equals(saved.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(event.get("payload").get("resource").get("content")).isEqualTo(emoji);

		// 글 밖, 겹침, 뒤집힌 순서, 빈 구간, 서식 없음, 틀린 값과 모르는 키는 받지 않는다
		String many = "가".repeat(402);
		StringBuilder limit = new StringBuilder();
		for (int i = 0; i < 201; i++) {
			limit.append(i == 0 ? "" : ",").append("{\"start\":").append(i * 2).append(",\"end\":").append(i * 2 + 1)
				.append(",\"bold\":true}");
		}
		patch = shapePatch(saved.get("resource"));
		for (String bad : List.of("[{\"start\":0,\"end\":5,\"bold\":true}]", "[{\"start\":-1,\"end\":2,\"bold\":true}]",
				"[{\"start\":0,\"end\":3,\"bold\":true},{\"start\":2,\"end\":4,\"bold\":true}]",
				"[{\"start\":2,\"end\":4,\"bold\":true},{\"start\":0,\"end\":2,\"bold\":true}]",
				"[{\"start\":1,\"end\":1,\"bold\":true}]", "[{\"start\":0,\"end\":2}]",
				"[{\"start\":0,\"end\":2,\"bold\":\"true\"}]", "[{\"start\":0,\"end\":2,\"color\":\"red\"}]",
				"[{\"start\":0,\"end\":2,\"bold\":true,\"size\":20}]", "[{\"start\":0.5,\"end\":2,\"bold\":true}]",
				"{\"start\":0,\"end\":2,\"bold\":true}")) {
			patch.put("clientMutationId", UUID.randomUUID().toString());
			((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"text\":\"😀😀\",\"ranges\":" + bad + "}"));
			assertThat(owner.request("PATCH", elementPath, patch, 422, UUID.randomUUID().toString()).get("error").get("code")
				.asString()).isEqualTo("VALIDATION_FAILED");
		}
		patch.put("clientMutationId", UUID.randomUUID().toString());
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"text\":\"" + many + "\",\"ranges\":[" + limit + "]}"));
		owner.request("PATCH", elementPath, patch, 422, UUID.randomUUID().toString());
		for (String bad : List.of("\"list\":\"dash\"", "\"verticalAlign\":\"center\"", "\"letterSpacing\":-0.3",
				"\"letterSpacing\":2.1", "\"italic\":\"yes\"", "\"strike\":1")) {
			ObjectNode style = ((ObjectNode) element.get("style")).deepCopy();
			style.setAll((ObjectNode) json.readTree("{" + bad + "}"));
			patch.put("clientMutationId", UUID.randomUUID().toString());
			patch.set("patch", json.createObjectNode().set("style", style));
			owner.request("PATCH", elementPath, patch, 422, UUID.randomUUID().toString());
		}
		assertThat(find(member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation")
			.get("slides").get(1).get("elements"), saved.get("resource")).get("content")).isEqualTo(emoji);

		// 200개까지는 받고 ranges 없이 글만 보내면 구간이 사라진다
		limit.setLength(limit.lastIndexOf(",{"));
		patch.put("clientMutationId", UUID.randomUUID().toString());
		patch.set("patch", json.createObjectNode().set("content",
				json.readTree("{\"text\":\"" + many + "\",\"ranges\":[" + limit + "]}")));
		JsonNode full = owner.request("PATCH", elementPath, patch, 200, UUID.randomUUID().toString());
		assertThat(full.get("resource").get("content").get("ranges")).hasSize(200);
		patch = shapePatch(full.get("resource"));
		((ObjectNode) patch.get("patch")).set("content", json.readTree("{\"text\":\"글만 바꿈\"}"));
		JsonNode plain = owner.request("PATCH", elementPath, patch, 200, UUID.randomUUID().toString());
		assertThat(plain.get("resource").get("content").has("ranges")).isFalse();
	}

	// 표는 행마다 같은 수의 셀을 두고 추가, 수정, 삭제가 다른 요소와 같이 저장되고 알려진다
	@Test
	void tablesAreStoredAndBadTablesAreRefused() throws Exception {
		Browser owner = signup("표 소유자");
		Browser member = signup("표 팀원");
		String project = createProject(owner, "슬라이드 표");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		String content = """
				{"cells":[[{"text":"역할"},{"text":"담당"}],
				  [{"text":"자료 조사","bold":true,"align":"center","fill":null,"color":"#E8611F"},{"text":"김민지","fill":"#F4F6F8"}]],
				 "columnWidths":[2,1],"rowHeights":[1,1.5],"headerRow":true}""";
		String style = """
				{"fontFamily":"Pretendard","fontSize":20,"color":"#141820","borderColor":null,"borderWidth":0,"fill":"#FFFFFF",
				 "headerFill":"#285BDD","headerColor":"#FFFFFF","align":"center","verticalAlign":"bottom","lineHeight":1.2,
				 "opacity":0.9,"locked":true}""";
		ObjectNode create = tableElement(content, style);
		assertValid("ElementCreateRequest", create);
		JsonNode added = owner.request("POST", path, create, 200, UUID.randomUUID().toString());
		JsonNode table = added.get("resource");
		assertThat(table.get("type").asString()).isEqualTo("table");
		assertThat(table.get("content")).isEqualTo(json.readTree(content));
		assertThat(table.get("style")).isEqualTo(json.readTree(style));
		assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", table.toString())).isEmpty();

		// 차트는 아직 받지 않는다
		ObjectNode chart = tableElement(content, style);
		((ObjectNode) chart.get("element")).put("type", "chart");
		owner.request("POST", path, chart, 422, UUID.randomUUID().toString());

		// 행과 열 상한, 셀 수가 다른 행, 글 길이, 비율 수, 틀린 값과 모르는 키는 받지 않는다
		String one = "{\"cells\":[[{\"text\":\"가\"}]]";
		for (String bad : List.of("{\"cells\":[]}", "{\"cells\":[[]]}", "{\"cells\":[{\"text\":\"가\"}]}", grid(21, 1, "가"),
				grid(1, 11, "가"), "{\"cells\":[[{\"text\":\"가\"},{\"text\":\"나\"}],[{\"text\":\"다\"}]]}",
				grid(1, 1, "가".repeat(501)), "{\"cells\":[[{}]]}", "{\"cells\":[[{\"text\":1}]]}",
				"{\"cells\":[[{\"text\":\"가\",\"rowSpan\":2}]]}", "{\"cells\":[[{\"text\":\"가\",\"fill\":\"blue\"}]]}",
				"{\"cells\":[[{\"text\":\"가\",\"color\":null}]]}", "{\"cells\":[[{\"text\":\"가\",\"bold\":\"yes\"}]]}",
				"{\"cells\":[[{\"text\":\"가\",\"align\":\"justify\"}]]}", one + ",\"columnWidths\":[1,1]}",
				one + ",\"rowHeights\":[]}", one + ",\"columnWidths\":[0]}", one + ",\"headerRow\":1}", one + ",\"caption\":\"표\"}")) {
			owner.request("POST", path, tableElement(bad, style), 422, UUID.randomUUID().toString());
		}
		for (String bad : List.of("\"borderColor\":\"none\"", "\"borderWidth\":-1", "\"fontSize\":401",
				"\"fontFamily\":\"" + "P".repeat(101) + "\"", "\"fontWeight\":700", "\"headerFill\":null",
				"\"verticalAlign\":\"center\"", "\"align\":\"justify\"", "\"lineHeight\":0")) {
			ObjectNode wrong = (ObjectNode) json.readTree(style);
			wrong.setAll((ObjectNode) json.readTree("{" + bad + "}"));
			owner.request("POST", path, tableElement(content, wrong.toString()), 422, UUID.randomUUID().toString());
		}
		ObjectNode missing = (ObjectNode) json.readTree(style);
		missing.remove("borderColor");
		owner.request("POST", path, tableElement(content, missing.toString()), 422, UUID.randomUUID().toString());
		// 20행 10열은 받지만 셀마다 500자를 채우면 content가 64KB를 넘어 거절한다
		owner.request("POST", path, tableElement(grid(20, 10, "가".repeat(500).substring(0, 20)), style), 200,
				UUID.randomUUID().toString());
		owner.request("POST", path, tableElement(grid(20, 10, "가".repeat(500)), style), 422, UUID.randomUUID().toString());

		// 셀 하나를 고쳐도 content를 통째로 보낸다. 팀원에게 이벤트와 스냅샷으로 보이고 변경 기록에 전후가 남는다
		ObjectNode patch = shapePatch(table);
		JsonNode edited = json.readTree(content.replace("김민지", "이도윤"));
		((ObjectNode) patch.get("patch")).set("content", edited);
		JsonNode saved = owner.request("PATCH", path + "/" + table.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		assertThat(saved.get("resource").get("content")).isEqualTo(edited);
		JsonNode event = json.readTree(messages(member.lines("/projects/" + project + "/events", Map.of("Last-Event-ID", cursor)),
				saved.get("eventId").asString()).stream().filter(m -> m.get("id").equals(saved.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(event.get("payload").get("resource").get("content")).isEqualTo(edited);
		assertThat(find(member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation").get("slides")
			.get(1).get("elements"), table).get("content")).isEqualTo(edited);
		List<String> states = jdbc.sql("""
				SELECT CAST(JSON_EXTRACT(before_state, '$.content') AS CHAR), CAST(JSON_EXTRACT(after_state, '$.content') AS CHAR)
				FROM change_targets WHERE change_id = UUID_TO_BIN(?)""").param(saved.get("changeId").asString())
			.query((rows, number) -> List.of(rows.getString(1), rows.getString(2))).single();
		assertThat(json.readTree(states.get(0))).isEqualTo(json.readTree(content));
		assertThat(json.readTree(states.get(1))).isEqualTo(edited);

		// 같은 표를 예전 버전에서 고친 팀원의 저장은 충돌이다
		ObjectNode stale = shapePatch(table);
		((ObjectNode) stale.get("patch")).set("content", json.readTree(content.replace("역할", "업무")));
		JsonNode conflict = member.request("PATCH", path + "/" + table.get("id").asString(), stale, 409,
				UUID.randomUUID().toString());
		assertThat(conflict.get("error").get("code").asString()).isEqualTo("VERSION_CONFLICT");

		ObjectNode delete = json.createObjectNode();
		delete.put("generation", 1);
		delete.put("baseVersion", saved.get("elementVersion").asLong());
		delete.put("clientMutationId", UUID.randomUUID().toString());
		owner.request("DELETE", path + "/" + table.get("id").asString(), delete, 200, UUID.randomUUID().toString());
		JsonNode after = presentation(owner, project);
		assertThat(ids(after.get("slides").get(1).get("elementIds"))).doesNotContain(table.get("id").asString());
		assertThat(ContractSchemas.validate("document.schema.json", after.toString())).isEmpty();
	}

	// 막대, 꺾은선, 원 차트가 저장되고 알려진다. 항목 수와 값 범위가 맞지 않으면 받지 않는다
	@Test
	void chartsAreStoredAndBadChartsAreRefused() throws Exception {
		Browser owner = signup("차트 소유자");
		Browser member = signup("차트 팀원");
		String project = createProject(owner, "슬라이드 차트");
		join(owner, member, project);
		JsonNode slide = presentation(owner, project).get("slides").get(1);
		String path = "/slides/" + slide.get("id").asString() + "/elements";
		String cursor = owner.get("/projects/" + project + "/sync-snapshot?scope=editor").get("eventCursor").asString();
		String style = """
				{"fontFamily":"Pretendard","fontSize":18,"color":"#141820","palette":["#285BDD","#E8611F"],
				 "showLegend":false,"showValues":true,"opacity":0.8,"locked":true}""";
		List<String> kinds = List.of("""
				{"kind":"bar","title":"주간 응답","categories":["1주","2주","3주"],
				 "series":[{"name":"찬성","values":[42,55.5,-3]},{"name":"","values":[0,1e3,999999999999.99]}]}""", """
				{"kind":"line","categories":["월"],"series":[{"name":"방문","values":[-999999999999]}]}""", """
				{"kind":"pie","categories":["가","나"],"series":[{"name":"비율","values":[0,0]},{"name":"무시","values":[-5,-6]}]}""");
		List<JsonNode> charts = new ArrayList<>();
		for (String content : kinds) {
			ObjectNode create = chartElement(content, style);
			assertValid("ElementCreateRequest", create);
			JsonNode chart = owner.request("POST", path, create, 200, UUID.randomUUID().toString()).get("resource");
			assertThat(chart.get("content")).isEqualTo(json.readTree(content));
			assertThat(chart.get("style")).isEqualTo(json.readTree(style));
			assertThat(ContractSchemas.validate("document.schema.json#/$defs/Element", chart.toString())).isEmpty();
			charts.add(chart);
		}
		// 항목 20개와 계열 6개는 받는다
		String row = "[" + String.join(",", Collections.nCopies(20, "1")) + "]";
		owner.request("POST", path, chartElement("{\"kind\":\"bar\",\"categories\":["
				+ String.join(",", Collections.nCopies(20, "\"" + "가".repeat(50) + "\"")) + "],\"series\":["
				+ String.join(",", Collections.nCopies(6, "{\"name\":\"" + "나".repeat(50) + "\",\"values\":" + row + "}")) + "]}", style),
				200, UUID.randomUUID().toString());

		// 항목과 계열 수, 값 수, 수가 아닌 값, 1조 이상, 원 차트의 음수, 글 길이, 모르는 종류와 키는 받지 않는다
		String series = "\"series\":[{\"name\":\"값\",\"values\":[1]}]";
		String one = "{\"kind\":\"bar\",\"categories\":[\"가\"]," + series;
		for (String bad : List.of("{\"kind\":\"donut\",\"categories\":[\"가\"]," + series + "}",
				"{\"categories\":[\"가\"]," + series + "}", "{\"kind\":\"bar\",\"categories\":[]," + series + "}",
				"{\"kind\":\"bar\",\"categories\":[" + String.join(",", Collections.nCopies(21, "\"가\"")) + "],\"series\":[{\"name\":\"값\",\"values\":"
						+ "[" + String.join(",", Collections.nCopies(21, "1")) + "]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"\"]," + series + "}",
				"{\"kind\":\"bar\",\"categories\":[\"" + "가".repeat(51) + "\"]," + series + "}",
				"{\"kind\":\"bar\",\"categories\":[1]," + series + "}", "{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[" + String.join(",", Collections.nCopies(7, "{\"name\":\"값\",\"values\":[1]}")) + "]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[1,2]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[\"1\"]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[null]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[1e12]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[-1000000000000]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[1e400]}]}",
				"{\"kind\":\"pie\",\"categories\":[\"가\",\"나\"],\"series\":[{\"name\":\"값\",\"values\":[3,-1]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"" + "나".repeat(51) + "\",\"values\":[1]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"values\":[1]}]}",
				"{\"kind\":\"bar\",\"categories\":[\"가\"],\"series\":[{\"name\":\"값\",\"values\":[1],\"color\":\"#285BDD\"}]}",
				one + ",\"title\":\"" + "제".repeat(101) + "\"}", one + ",\"legend\":true}")) {
			owner.request("POST", path, chartElement(bad, style), 422, UUID.randomUUID().toString());
		}
		for (String bad : List.of("\"palette\":[]", "\"palette\":[" + String.join(",", Collections.nCopies(13, "\"#285BDD\"")) + "]",
				"\"palette\":[\"blue\"]", "\"palette\":\"#285BDD\"", "\"showLegend\":\"yes\"", "\"showValues\":1",
				"\"fontSize\":401", "\"fill\":\"#FFFFFF\"")) {
			ObjectNode wrong = (ObjectNode) json.readTree(style);
			wrong.setAll((ObjectNode) json.readTree("{" + bad + "}"));
			owner.request("POST", path, chartElement(kinds.get(0), wrong.toString()), 422, UUID.randomUUID().toString());
		}
		ObjectNode missing = (ObjectNode) json.readTree(style);
		missing.remove("palette");
		owner.request("POST", path, chartElement(kinds.get(0), missing.toString()), 422, UUID.randomUUID().toString());

		// 종류만 원 차트로 바꾸는 수정도 보낸 content 안에서 판정한다
		JsonNode bar = charts.get(0);
		ObjectNode patch = shapePatch(bar);
		((ObjectNode) patch.get("patch")).set("content", json.readTree(kinds.get(0).replace("\"bar\"", "\"pie\"")));
		owner.request("PATCH", path + "/" + bar.get("id").asString(), patch, 422, UUID.randomUUID().toString());
		JsonNode edited = json.readTree(kinds.get(0).replace("\"bar\"", "\"line\"").replace("-3", "7"));
		patch.put("clientMutationId", UUID.randomUUID().toString());
		((ObjectNode) patch.get("patch")).set("content", edited);
		JsonNode saved = owner.request("PATCH", path + "/" + bar.get("id").asString(), patch, 200, UUID.randomUUID().toString());
		assertThat(saved.get("resource").get("content")).isEqualTo(edited);
		JsonNode event = json.readTree(messages(member.lines("/projects/" + project + "/events", Map.of("Last-Event-ID", cursor)),
				saved.get("eventId").asString()).stream().filter(m -> m.get("id").equals(saved.get("eventId").asString()))
			.findFirst().orElseThrow().get("data"));
		assertThat(event.get("payload").get("resource").get("content")).isEqualTo(edited);
		JsonNode elements = member.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation").get("slides")
			.get(1).get("elements");
		assertThat(find(elements, bar).get("content")).isEqualTo(edited);
		assertThat(find(elements, charts.get(2)).get("content")).isEqualTo(json.readTree(kinds.get(2)));
		String after = jdbc.sql("SELECT CAST(JSON_EXTRACT(after_state, '$.content') AS CHAR) FROM change_targets WHERE change_id = UUID_TO_BIN(?)")
			.param(saved.get("changeId").asString()).query(String.class).single();
		assertThat(json.readTree(after)).isEqualTo(edited);

		ObjectNode delete = json.createObjectNode();
		delete.put("generation", 1);
		delete.put("baseVersion", saved.get("elementVersion").asLong());
		delete.put("clientMutationId", UUID.randomUUID().toString());
		owner.request("DELETE", path + "/" + bar.get("id").asString(), delete, 200, UUID.randomUUID().toString());
		JsonNode document = presentation(owner, project);
		assertThat(ids(document.get("slides").get(1).get("elementIds"))).doesNotContain(bar.get("id").asString());
		assertThat(ContractSchemas.validate("document.schema.json", document.toString())).isEmpty();
	}

	private ObjectNode chartElement(String content, String style) throws Exception {
		ObjectNode body = shapeElement(content, style);
		((ObjectNode) body.get("element")).put("type", "chart");
		return body;
	}

	private ObjectNode tableElement(String content, String style) throws Exception {
		ObjectNode body = shapeElement(content, style);
		((ObjectNode) body.get("element")).put("type", "table");
		return body;
	}

	private static String grid(int rows, int columns, String text) {
		String row = "[" + String.join(",", Collections.nCopies(columns, "{\"text\":\"" + text + "\"}")) + "]";
		return "{\"cells\":[" + String.join(",", Collections.nCopies(rows, row)) + "]}";
	}

	private ObjectNode shapeElement(String content, String style) throws Exception {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("clientMutationId", UUID.randomUUID().toString());
		ObjectNode element = body.putObject("element");
		element.put("id", UUID.randomUUID().toString()).put("type", "shape");
		element.putObject("geometry").put("x", 100).put("y", 100).put("width", 320).put("height", 120)
			.put("rotation", 15).put("z", 9);
		element.set("content", json.readTree(content));
		element.set("style", json.readTree(style));
		return body;
	}

	private ObjectNode shapePatch(JsonNode element) {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("baseVersion", element.get("version").asLong());
		body.put("editGroupId", UUID.randomUUID().toString());
		body.put("clientMutationId", UUID.randomUUID().toString());
		body.putObject("patch");
		return body;
	}

	private static JsonNode find(JsonNode elements, JsonNode element) {
		return elements.valueStream().filter(item -> item.get("id").equals(element.get("id"))).findFirst().orElseThrow();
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

	// 메모 이미지와 같은 주소로 올린다
	private String image(Browser browser, String project, String mime, byte[] bytes) throws Exception {
		var body = Map.<String, Object>of("kind", "image", "fileName", "그림." + mime.substring(6), "mimeType", mime, "sizeBytes", bytes.length,
				"checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
		JsonNode ticket = browser.request("POST", "/projects/" + project + "/uploads", body, 201);
		browser.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", mime));
		return browser.post("/projects/" + project + "/images", Map.of("uploadId", ticket.path("uploadId").asString()), 201)
			.path("fileObjectId").asString();
	}

	private static byte[] picture(String format) throws Exception {
		var out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(8, 6, BufferedImage.TYPE_INT_RGB), format, out);
		return out.toByteArray();
	}

	// 예제 문서를 만들고 문서를 읽는다
	private JsonNode presentation(Browser browser, String project) throws Exception {
		browser.post("/projects/" + project + "/sample-presentation", null, 204);
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation");
	}

	// 슬라이드 목록을 바꾸는 요청의 공통 항목
	private ObjectNode command(JsonNode presentation) {
		ObjectNode body = json.createObjectNode();
		body.put("generation", presentation.get("generation").asLong());
		body.put("orderVersion", presentation.get("orderVersion").asLong());
		body.put("clientMutationId", UUID.randomUUID().toString());
		return body;
	}

	private List<String> ids(JsonNode array) {
		List<String> ids = new ArrayList<>();
		array.forEach(id -> ids.add(id.asString()));
		return ids;
	}

	private List<String> ids(JsonNode array, String field) {
		List<String> ids = new ArrayList<>();
		array.forEach(item -> ids.add(item.get(field).asString()));
		return ids;
	}

	private void assertValid(String definition, JsonNode value) {
		assertThat(ContractSchemas.validate("api.schema.json#/$defs/" + definition, value.toString()))
			.as(definition + " " + value)
			.isEmpty();
	}

}
