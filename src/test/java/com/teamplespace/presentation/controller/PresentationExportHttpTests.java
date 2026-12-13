package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.net.http.HttpResponse;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;
import org.openxmlformats.schemas.drawingml.x2006.main.CTRelativeRect;
import org.openxmlformats.schemas.presentationml.x2006.main.CTPicture;
import org.openxmlformats.schemas.presentationml.x2006.main.CTSlide;
import org.springframework.test.context.TestPropertySource;

import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 발표를 PPTX로 내려받아 POI로 다시 열어 문서와 견준다
@TestPropertySource(properties = { "teamplespace.editor.sample-presentation-enabled=true",
		"teamplespace.export.images-max-bytes=20000" })
class PresentationExportHttpTests extends HttpIntegrationSupport {

	private static final String PPTX = "application/vnd.openxmlformats-officedocument.presentationml.presentation";

	@Test
	void currentDocumentFormatIsExportedAsEditablePptx() throws Exception {
		Browser owner = signup("내보내기 소유자");
		Browser member = signup("내보내기 팀원");
		String project = createProject(owner, "발표: 최종/본");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String slide = start.get("slideIds").get(1).asString();
		String png = image(owner, project, "image/png", picture(40, 20));
		String text = "팀 목표 😀\n발표 준비\n\n끝";
		add(owner, slide, "text", "{\"text\":\"" + text.replace("\n", "\\n") + "\",\"ranges\":[{\"start\":0,\"end\":1,\"bold\":true}]}",
				"{\"fontFamily\":\"Pretendard\",\"fontSize\":24,\"fontWeight\":500,\"color\":\"#141820\",\"align\":\"center\","
						+ "\"lineHeight\":1.4,\"list\":\"number\",\"italic\":true,\"opacity\":0.5,"
						+ "\"shadow\":{\"color\":\"#000000\",\"blur\":8,\"offsetX\":3,\"offsetY\":4,\"opacity\":0.3}}");
		add(owner, slide, "shape", "{\"shape\":\"rect\"}", "{\"fill\":\"#285BDD\",\"stroke\":\"#141820\",\"strokeWidth\":2,"
				+ "\"cornerRadius\":12,\"strokeDash\":\"dash\",\"flipX\":true,"
				+ "\"gradient\":{\"startColor\":\"#285BDD\",\"endColor\":\"#E8611F\",\"angle\":90}}");
		add(owner, slide, "shape", "{\"shape\":\"ellipse\"}", "{\"fill\":\"#285BDD\",\"stroke\":\"#141820\",\"strokeWidth\":2}");
		add(owner, slide, "shape", "{\"shape\":\"rect\"}", "{\"fill\":null,\"stroke\":null,\"strokeWidth\":0}");
		add(owner, slide, "image", "{\"fileObjectId\":\"" + png + "\",\"alt\":\"막대 그림\",\"crop\":{\"x\":0.1,\"y\":0.2,\"width\":0.5,\"height\":0.6}}",
				"{\"opacity\":0.8}");
		// POI가 받지 못하는 WebP는 PNG로 바꿔 넣는다
		String webp = image(owner, project, "image/webp", HexFormat.of().parseHex(
				"524946461a000000574542505650384c0d0000002f00000010071011118888fe0700"));
		add(owner, slide, "image", "{\"fileObjectId\":\"" + webp + "\",\"alt\":\"점\"}", "{}");
		add(owner, slide, "shape", "{\"shape\":\"line\"}", "{\"fill\":null,\"stroke\":\"#141820\",\"strokeWidth\":3,\"lineEnd\":\"arrow\"}");
		add(owner, slide, "shape", "{\"shape\":\"star\",\"points\":9}", "{\"fill\":\"#285BDD\",\"stroke\":null,\"strokeWidth\":0}");
		// 표와 차트는 아직 같은 자리의 자리 표시가 된다
		add(owner, slide, "table", "{\"cells\":[[{\"text\":\"역할\"},{\"text\":\"담당\"}]]}", "{\"fontFamily\":\"Pretendard\","
				+ "\"fontSize\":20,\"color\":\"#141820\",\"borderColor\":\"#D5DAE1\",\"borderWidth\":1}");
		add(owner, slide, "chart", "{\"kind\":\"bar\",\"categories\":[\"1주\"],\"series\":[{\"name\":\"찬성\",\"values\":[42]}]}",
				"{\"fontFamily\":\"Pretendard\",\"fontSize\":18,\"color\":\"#141820\",\"palette\":[\"#285BDD\"]}");
		// 같은 이미지를 다른 슬라이드에 또 놓아도 파일에는 한 번만 담긴다
		String last = start.get("slideIds").get(2).asString();
		add(owner, last, "image", "{\"fileObjectId\":\"" + png + "\",\"alt\":\"다시 쓴 그림\"}", "{}");
		background(owner, start.get("slideIds").get(0).asString(), "{\"type\":\"color\",\"color\":\"#FFF4E8\"}");
		background(owner, last, "{\"type\":\"image\",\"fileObjectId\":\"" + png + "\",\"fit\":\"contain\"}");
		JsonNode document = presentation(member, project);
		// 발표 대본은 발표자 노트가 된다
		jdbc.sql("""
				INSERT INTO slide_scripts (slide_id, project_id, presentation_id, generation, keywords, transition_text, content_hash, job_id)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), UUID_TO_BIN(?), 1, '["목표", "일정"]', '다음은 역할입니다', ?, UUID_TO_BIN(?))
				""").params(slide, project, document.get("id").asString(), new byte[32], UUID.randomUUID().toString()).update();

		HttpResponse<byte[]> response = member.raw("GET", "/v1/presentations/" + document.get("id").asString()
				+ "/export?format=pptx", null, Map.of());
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo(PPTX);
		assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
		assertThat(response.headers().firstValue("Content-Length").orElseThrow()).isEqualTo(String.valueOf(response.body().length));
		assertThat(response.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("attachment;")
			.contains("filename*=UTF-8''").contains(".pptx").doesNotContain("/");

		// 훑어보기나 PowerPoint로 열어 보도록 빌드 폴더에 남긴다
		Files.createDirectories(Path.of("build/export-test"));
		Files.write(Path.of("build/export-test/presentation.pptx"), response.body());
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(response.body()))) {
			assertThat(ppt.getPageSize().getWidth()).isEqualTo(960);
			assertThat(ppt.getPageSize().getHeight()).isEqualTo(540);
			assertThat(ppt.getSlides()).hasSize(document.get("slides").size());
			for (int index = 0; index < ppt.getSlides().size(); index++) {
				assertThat(ppt.getSlides().get(index).getShapes()).hasSize(document.get("slides").get(index).get("elements").size());
			}
			XSLFSlide target = ppt.getSlides().get(1);
			List<String> order = document.get("slides").get(1).get("elements").valueStream()
				.map(item -> item.get("id").asString()).toList();
			List<XSLFShape> shapes = added.subList(0, 10).stream().map(id -> target.getShapes().get(order.indexOf(id))).toList();

			XSLFTextShape box = (XSLFTextShape) shapes.get(0);
			assertThat(box.getText()).isEqualTo(text);
			assertThat(box.getTextParagraphs()).hasSize(4);
			XSLFTextParagraph first = box.getTextParagraphs().get(0);
			assertThat(first.getTextRuns()).hasSize(2);
			assertThat(first.getTextAlign().name()).isEqualTo("CENTER");
			assertThat(first.getLineSpacing()).isCloseTo(-25.2, org.assertj.core.data.Offset.offset(0.01));
			XSLFTextRun bold = first.getTextRuns().get(0);
			assertThat(bold.getRawText()).isEqualTo("팀");
			assertThat(bold.getFontFamily()).isEqualTo("Pretendard");
			assertThat(bold.isBold()).isTrue();
			XSLFTextRun run = first.getTextRuns().get(1);
			assertThat(run.getFontFamily()).isEqualTo("Pretendard Medium");
			assertThat(run.getFontSize()).isEqualTo(18);
			assertThat(run.isBold()).isFalse();
			assertThat(run.isItalic()).isTrue();
			assertThat(box.getXmlObject().xmlText()).contains("outerShdw").contains("buAutoNum");

			XSLFAutoShape rect = (XSLFAutoShape) shapes.get(1);
			assertThat(rect.getShapeType().name()).isEqualTo("ROUND_RECT");
			assertThat(rect.getFlipHorizontal()).isTrue();
			assertThat(rect.getXmlObject().xmlText()).contains("fmla=\"val 7432\"").contains("<a:lin ang=\"0\"")
				.contains("prstDash val=\"dash\"");
			XSLFAutoShape ellipse = (XSLFAutoShape) shapes.get(2);
			assertThat(ellipse.getShapeType().name()).isEqualTo("ELLIPSE");
			assertThat(ellipse.getFillColor()).isEqualTo(Color.decode("#285BDD"));
			assertThat(ellipse.getLineWidth()).isEqualTo(1.5);
			XSLFAutoShape empty = (XSLFAutoShape) shapes.get(3);
			assertThat(empty.getShapeType().name()).isEqualTo("RECT");
			assertThat(empty.getFillColor()).isNull();
			assertThat(empty.getLineColor()).isNull();

			XSLFPictureShape picture = (XSLFPictureShape) shapes.get(4);
			CTPicture xml = (CTPicture) picture.getXmlObject();
			assertThat(xml.getNvPicPr().getCNvPr().getDescr()).isEqualTo("막대 그림");
			CTRelativeRect crop = xml.getBlipFill().getSrcRect();
			assertThat(List.of(crop.getL(), crop.getT(), crop.getR(), crop.getB())).containsExactly(10000, 20000, 40000, 20000);
			assertThat(picture.getRotation()).isEqualTo(345);
			assertThat(((XSLFPictureShape) shapes.get(5)).getPictureData().getType().name()).isEqualTo("PNG");

			assertThat(shapes.get(6)).isInstanceOf(org.apache.poi.xslf.usermodel.XSLFConnectorShape.class);
			assertThat(((org.apache.poi.xslf.usermodel.XSLFSimpleShape) shapes.get(6)).getShapeType().name()).isEqualTo("LINE");
			assertThat(shapes.get(7)).isInstanceOf(org.apache.poi.xslf.usermodel.XSLFFreeformShape.class);
			// 표와 차트는 PowerPoint의 표와 차트다
			assertThat(shapes.get(8)).isInstanceOf(org.apache.poi.xslf.usermodel.XSLFTable.class);
			assertThat(shapes.get(9)).isInstanceOf(org.apache.poi.xslf.usermodel.XSLFGraphicFrame.class);
			assertThat(ppt.getCharts()).hasSize(1);
			assertThat(shapes.get(9).getAnchor()).isEqualTo(new java.awt.geom.Rectangle2D.Double(247.5, 274.5, 210, 112.5));
			assertThat(ppt.getPictureData()).hasSize(2);
			assertThat(((CTSlide) ppt.getSlides().get(0).getXmlObject()).getCSld().getBg().getBgPr().getSolidFill()
				.getSrgbClr().getVal()).containsExactly(0xFF, 0xF4, 0xE8);
			assertThat(((CTSlide) ppt.getSlides().get(2).getXmlObject()).getCSld().getBg().getBgPr().isSetBlipFill()).isTrue();
			assertThat(target.getNotes().getPlaceholder(org.apache.poi.sl.usermodel.Placeholder.BODY))
				.isInstanceOfSatisfying(XSLFTextShape.class, notes -> assertThat(notes.getText())
					.isEqualTo("키워드: 목표, 일정\n전환: 다음은 역할입니다"));
			assertThat(ppt.getSlides().get(0).getNotes()).isNull();
		}
	}

	// PDF는 쪽 모양이 고정된 파일이다. PDFBox로 다시 열어 쪽, 글꼴, 글, 그림을 문서와 견준다
	@Test
	void currentDocumentFormatIsExportedAsPdf() throws Exception {
		Browser owner = signup("PDF 소유자");
		Browser member = signup("PDF 팀원");
		String project = createProject(owner, "발표: PDF/본");
		join(owner, member, project);
		JsonNode start = presentation(owner, project);
		String slide = start.get("slideIds").get(1).asString();
		String png = image(owner, project, "image/png", picture(40, 20));
		add(owner, slide, "text", "{\"text\":\"팀 목표 \uD83D\uDE00\\n발표 준비\",\"ranges\":[{\"start\":0,\"end\":1,\"bold\":true}]}",
				"{\"fontFamily\":\"Noto Serif KR\",\"fontSize\":24,\"fontWeight\":700,\"color\":\"#141820\",\"align\":\"center\","
						+ "\"lineHeight\":1.4,\"opacity\":0.5}");
		add(owner, slide, "shape", "{\"shape\":\"rect\"}", "{\"fill\":\"#285BDD\",\"stroke\":\"#141820\",\"strokeWidth\":2,"
				+ "\"cornerRadius\":12,\"gradient\":{\"startColor\":\"#285BDD\",\"endColor\":\"#E8611F\",\"angle\":90}}");
		add(owner, slide, "shape", "{\"shape\":\"ellipse\"}", "{\"fill\":\"#285BDD\",\"stroke\":\"#141820\",\"strokeWidth\":2}");
		// 식별자는 저장할 때 소문자로 바뀌지 않아 대문자로 적힌 문서도 그림을 찾아야 한다
		add(owner, slide, "image", "{\"fileObjectId\":\"" + png.toUpperCase() + "\",\"alt\":\"막대 그림\",\"crop\":{\"x\":0.1,\"y\":0.2,\"width\":0.5,\"height\":0.6}}", "{}");
		String webp = image(owner, project, "image/webp", HexFormat.of().parseHex(
				"524946461a000000574542505650384c0d0000002f00000010071011118888fe0700"));
		add(owner, slide, "image", "{\"fileObjectId\":\"" + webp + "\",\"alt\":\"점\"}", "{}");
		// 지운 파일은 같은 자리의 자리 표시가 된다
		String gone = image(owner, project, "image/png", picture(20, 20));
		add(owner, slide, "image", "{\"fileObjectId\":\"" + gone + "\",\"alt\":\"지운 그림\"}", "{}");
		jdbc.sql("UPDATE file_objects SET state = 'deleted' WHERE id = UUID_TO_BIN(?)").param(gone).update();
		add(owner, slide, "table", "{\"cells\":[[{\"text\":\"역할\"},{\"text\":\"담당\"}]]}", "{\"fontFamily\":\"Pretendard\","
				+ "\"fontSize\":20,\"color\":\"#141820\",\"borderColor\":\"#D5DAE1\",\"borderWidth\":1}");
		// 슬라이드 배경 이미지도 요소 이미지와 같은 경로로 찾아 그린다
		background(owner, start.get("slideIds").get(0).asString(), "{\"type\":\"image\",\"fileObjectId\":\""
				+ image(owner, project, "image/png", picture(30, 30)) + "\",\"fit\":\"cover\"}");
		JsonNode document = presentation(member, project);

		HttpResponse<byte[]> response = member.raw("GET", "/v1/presentations/" + document.get("id").asString()
				+ "/export?format=pdf", null, Map.of());
		assertThat(response.statusCode()).isEqualTo(200);
		assertThat(response.headers().firstValue("Content-Type").orElseThrow()).isEqualTo("application/pdf");
		assertThat(response.headers().firstValue("Cache-Control").orElseThrow()).isEqualTo("no-store");
		assertThat(response.headers().firstValue("Content-Length").orElseThrow()).isEqualTo(String.valueOf(response.body().length));
		assertThat(response.headers().firstValue("Content-Disposition").orElseThrow()).startsWith("attachment;")
			.contains("filename*=UTF-8''").contains(".pdf").doesNotContain("/");

		// PDF 뷰어로 열어 보도록 빌드 폴더에 남긴다
		Files.createDirectories(Path.of("build/export-test"));
		Files.write(Path.of("build/export-test/presentation.pdf"), response.body());
		try (PDDocument pdf = Loader.loadPDF(response.body())) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(document.get("slides").size());
			for (PDPage page : pdf.getPages()) {
				assertThat(page.getMediaBox().getWidth()).isEqualTo(960f);
				assertThat(page.getMediaBox().getHeight()).isEqualTo(540f);
				for (COSName name : page.getResources().getFontNames()) {
					PDFont font = page.getResources().getFont(name);
					assertThat(font.isEmbedded()).isTrue();
					assertThat(font.getName()).matches("[A-Z]{6}\\+Pretendard-\\w+");
				}
			}
			PDFTextStripper stripper = new PDFTextStripper();
			stripper.setStartPage(2);
			stripper.setEndPage(2);
			String text = stripper.getText(pdf).replaceAll("\\s+", "");
			assertThat(text).contains("팀목표", "발표준비", "이미지를불러오지못했어요", "역할담당")
				.doesNotContain("\uD83D\uDE00");
			int backgrounds = 0;
			for (COSName name : pdf.getPage(0).getResources().getXObjectNames()) {
				backgrounds += pdf.getPage(0).getResources().getXObject(name) instanceof PDImageXObject ? 1 : 0;
			}
			assertThat(backgrounds).isEqualTo(1);
			// 투명한 글상자는 묶음 그림이 되어 이미지만 센다
			int pictures = 0;
			for (COSName name : pdf.getPage(1).getResources().getXObjectNames()) {
				pictures += pdf.getPage(1).getResources().getXObject(name) instanceof PDImageXObject ? 1 : 0;
			}
			assertThat(pictures).isEqualTo(2);
		}
	}

	@Test
	void onlyActiveMembersExportKnownFormats() throws Exception {
		Browser owner = signup("권한 소유자");
		Browser member = signup("권한 팀원");
		Browser outsider = signup("권한 외부인");
		String project = createProject(owner, "권한 확인");
		createProject(outsider, "외부인 발표");
		join(owner, member, project);
		String id = presentation(owner, project).get("id").asString();
		String path = "/presentations/" + id + "/export";

		assertThat(member.get("/capabilities").get("formats").valueStream().map(JsonNode::asString)).containsExactly("pptx", "pdf");
		assertThat(error(owner, path, 422)).isEqualTo("VALIDATION_FAILED");
		assertThat(error(owner, path + "?format=PPTX", 422)).isEqualTo("VALIDATION_FAILED");
		assertThat(error(owner, path + "?format=PDF", 422)).isEqualTo("VALIDATION_FAILED");
		for (String format : List.of("pptx", "pdf")) {
			assertThat(error(outsider, path + "?format=" + format, 404)).isEqualTo("NOT_FOUND");
			assertThat(error(owner, "/presentations/" + UUID.randomUUID() + "/export?format=" + format, 404)).isEqualTo("NOT_FOUND");
			assertThat(new Browser().raw("GET", "/v1" + path + "?format=" + format, null, Map.of()).statusCode()).isEqualTo(401);
		}

		// 슬라이드가 하나도 없는 발표도 빈 파일로 만든다
		jdbc.sql("UPDATE slides SET deleted_at = UTC_TIMESTAMP(6) WHERE presentation_id = UUID_TO_BIN(?)").param(id).update();
		HttpResponse<byte[]> empty = member.raw("GET", "/v1" + path + "?format=pptx", null, Map.of());
		assertThat(empty.statusCode()).isEqualTo(200);
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(empty.body()))) {
			assertThat(ppt.getSlides()).isEmpty();
		}
		// 쪽이 없는 PDF를 열지 못하는 뷰어가 있어 빈 쪽 하나로 만든다
		HttpResponse<byte[]> emptyPdf = member.raw("GET", "/v1" + path + "?format=pdf", null, Map.of());
		assertThat(emptyPdf.statusCode()).isEqualTo(200);
		try (PDDocument pdf = Loader.loadPDF(emptyPdf.body())) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(1);
		}

		// 배경까지 더한 이미지 총량이 상한을 넘으면 파일을 만들기 전에 거절한다
		jdbc.sql("UPDATE slides SET deleted_at = NULL WHERE presentation_id = UUID_TO_BIN(?)").param(id).update();
		String slide = presentation(owner, project).get("slideIds").get(0).asString();
		background(owner, slide, "{\"type\":\"image\",\"fileObjectId\":\"" + image(owner, project, "image/png", noise()) + "\"}");
		JsonNode tooLarge = owner.request("GET", path + "?format=pptx", null, 422);
		assertThat(tooLarge.get("error").get("code").asString()).isEqualTo("VALIDATION_FAILED");
		assertThat(tooLarge.get("error").get("fieldErrors").get(0).get("field").asString()).isEqualTo("images");

		removeMember(owner, project, member.userId);
		assertThat(error(member, path + "?format=pptx", 403)).isEqualTo("ACCESS_DENIED");
		assertThat(error(member, path + "?format=pdf", 403)).isEqualTo("ACCESS_DENIED");
	}

	@Test
	void convertedWebpImagesCountTowardTheImageCap() throws Exception {
		Browser owner = signup("내보내기 WebP 소유자");
		String project = createProject(owner, "WebP 발표");
		JsonNode start = presentation(owner, project);
		String slide = start.get("slideIds").get(0).asString();
		// 원본은 208바이트지만 PNG로 바꾸면 각각 15KB를 넘는다
		for (int copy = 0; copy < 2; copy++) {
			String webp = image(owner, project, "image/webp", HexFormat.of().parseHex(CLEAR_WEBP));
			add(owner, slide, "image", "{\"fileObjectId\":\"" + webp + "\",\"alt\":\"단색\"}", "{}");
		}
		String path = "/presentations/" + presentation(owner, project).get("id").asString() + "/export?format=pptx";
		JsonNode tooLarge = owner.request("GET", path, null, 422);
		assertThat(tooLarge.get("error").get("code").asString()).isEqualTo("VALIDATION_FAILED");
		assertThat(tooLarge.get("error").get("fieldErrors").get(0).get("field").asString()).isEqualTo("images");
		assertThat(tooLarge.get("error").get("fieldErrors").get(0).get("code").asString()).isEqualTo("TOO_LARGE");
	}

	// 2000x2000 투명한 무손실 WebP. 일반 인코더로 만들었다
	private static final String CLEAR_WEBP = "52494646c8000000574542505650384cbc0000002fcfc7f31107101111101224fe7f6f22a2ff19fff9cf7ffef39ffffce73f"
			+ "fff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef3"
			+ "9ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73fff"
			+ "f9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39ffffce73ffff9cf7ffef39f"
			+ "fffce73ffff93f06";

	private String error(Browser browser, String path, int status) throws Exception {
		return browser.request("GET", path, null, status).get("error").get("code").asString();
	}

	private int z = 50;

	private final List<String> added = new java.util.ArrayList<>();

	// 요소마다 다른 쌓임 값을 주어 파일 안의 순서를 정한다
	private void add(Browser owner, String slide, String type, String content, String style) throws Exception {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("clientMutationId", UUID.randomUUID().toString());
		ObjectNode element = body.putObject("element");
		String id = UUID.randomUUID().toString();
		added.add(id);
		element.put("id", id).put("type", type);
		// 겹치지 않게 네 줄로 늘어놓아 그림으로도 확인한다. 다섯째 요소만 돌린다
		int n = added.size() - 1;
		element.putObject("geometry").put("x", 20 + n % 4 * 310).put("y", 10 + n / 4 * 178).put("width", 280)
			.put("height", 150).put("rotation", n == 4 ? -15 : 0).put("z", z++);
		element.set("content", json.readTree(content));
		element.set("style", json.readTree(style));
		owner.request("POST", "/slides/" + slide + "/elements", body, 200, UUID.randomUUID().toString());
	}

	private void background(Browser owner, String slide, String value) throws Exception {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("clientMutationId", UUID.randomUUID().toString());
		body.putObject("patch").set("background", json.readTree(value));
		owner.request("PATCH", "/slides/" + slide, body, 200, UUID.randomUUID().toString());
	}

	private String image(Browser browser, String project, String mime, byte[] bytes) throws Exception {
		var body = Map.<String, Object>of("kind", "image", "fileName", "그림." + mime.substring(6), "mimeType", mime, "sizeBytes",
				bytes.length, "checksumSha256", HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes)));
		JsonNode ticket = browser.request("POST", "/projects/" + project + "/uploads", body, 201);
		browser.raw("PUT", ticket.path("uploadUrl").asString(), bytes, Map.of("Content-Type", mime));
		return browser.post("/projects/" + project + "/images", Map.of("uploadId", ticket.path("uploadId").asString()), 201)
			.path("fileObjectId").asString();
	}

	// 압축되지 않아 상한을 넘는 그림
	private static byte[] noise() throws Exception {
		var image = new BufferedImage(120, 120, BufferedImage.TYPE_INT_RGB);
		var random = new java.util.Random(7);
		for (int y = 0; y < 120; y++) {
			for (int x = 0; x < 120; x++) {
				image.setRGB(x, y, random.nextInt());
			}
		}
		var out = new ByteArrayOutputStream();
		ImageIO.write(image, "png", out);
		return out.toByteArray();
	}

	// 네 칸이 다른 색인 그림. 자르기 방향을 눈으로 볼 수 있다
	private static byte[] picture(int width, int height) throws Exception {
		var image = new BufferedImage(width, height, BufferedImage.TYPE_INT_RGB);
		var graphics = image.createGraphics();
		Color[] colors = { Color.RED, Color.GREEN, Color.BLUE, Color.YELLOW };
		for (int i = 0; i < 4; i++) {
			graphics.setColor(colors[i]);
			graphics.fillRect(i % 2 * width / 2, i / 2 * height / 2, width / 2, height / 2);
		}
		graphics.dispose();
		var out = new ByteArrayOutputStream();
		ImageIO.write(image, "png", out);
		return out.toByteArray();
	}

	private JsonNode presentation(Browser browser, String project) throws Exception {
		browser.post("/projects/" + project + "/sample-presentation", null, 204);
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation");
	}

}
