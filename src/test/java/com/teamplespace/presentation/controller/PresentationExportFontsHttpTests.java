package com.teamplespace.presentation.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TTFSubsetter;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;
import org.springframework.test.context.TestPropertySource;

import com.teamplespace.support.HttpIntegrationSupport;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 프로젝트 글꼴은 그 프로젝트의 것만 읽고 한 번에 읽는 크기 합에 상한이 있다
@TestPropertySource(properties = { "teamplespace.editor.sample-presentation-enabled=true",
		"teamplespace.export.fonts-max-bytes=250000" })
class PresentationExportFontsHttpTests extends HttpIntegrationSupport {

	private int z = 50;

	// 글꼴 하나는 150KB쯤이라 상한 250KB에는 하나만 들어간다
	@Test
	void onlyFontsOfThisProjectWithinTheLimitAreEmbedded() throws Exception {
		Browser owner = signup("글꼴 내보내기 소유자");
		Browser outsider = signup("글꼴 내보내기 외부인");
		String project = createProject(owner, "글꼴 발표");
		String other = createProject(outsider, "다른 글꼴 발표");
		String first = upload(owner, project, "first.ttf", font("가", "TeampleAaa"));
		String second = upload(owner, project, "second.ttf", font("나", "TeampleBbb"));
		String foreign = upload(outsider, other, "foreign.ttf", font("다", "TeampleCcc"));
		String slide = sample(owner, project).get("slideIds").get(1).asString();
		for (String family : List.of(first, second, foreign, UUID.randomUUID().toString())) {
			text(owner, slide, "ProjectFont-" + family);
		}
		String document = document(owner, project);

		try (PDDocument pdf = Loader.loadPDF(export(owner, document, "pdf"))) {
			Set<String> names = fontNames(pdf);
			// 문서에 먼저 나온 글꼴만 담기고 상한을 넘는 글꼴과 다른 프로젝트, 없는 글꼴은 Pretendard다
			assertThat(names).anyMatch(name -> name.endsWith("TeampleAaa-Regular"));
			assertThat(names).noneMatch(name -> name.contains("TeampleBbb") || name.contains("TeampleCcc"));
			assertThat(names).anyMatch(name -> name.endsWith("Pretendard-Regular"));
		}
		// PPTX는 파일을 담지 않고 이름만 적어 상한과 상관없이 이 프로젝트 글꼴의 이름을 적는다
		assertThat(pptxFonts(export(owner, document, "pptx"))).containsExactly("TeampleAaa", "TeampleBbb", "Pretendard",
				"Pretendard");
	}

	@Test
	void secondFontIsEmbeddedWhenItIsTheOnlyOneUsed() throws Exception {
		Browser owner = signup("글꼴 단독 소유자");
		String project = createProject(owner, "글꼴 단독 발표");
		upload(owner, project, "first.ttf", font("가", "TeampleAaa"));
		String second = upload(owner, project, "second.ttf", font("나", "TeampleBbb"));
		String slide = sample(owner, project).get("slideIds").get(1).asString();
		text(owner, slide, "ProjectFont-" + second);
		try (PDDocument pdf = Loader.loadPDF(export(owner, document(owner, project), "pdf"))) {
			assertThat(fontNames(pdf)).anyMatch(name -> name.endsWith("TeampleBbb-Regular"));
		}
	}

	// Pretendard의 글자 몇 개만 떼고 글꼴 이름을 바꾼 TTF. 이름 글자 수는 같아야 한다
	private static byte[] font(String characters, String name) throws Exception {
		try (InputStream in = PresentationExportFontsHttpTests.class.getResourceAsStream("/fonts/Pretendard-Regular.ttf");
				TrueTypeFont font = new TTFParser().parse(new RandomAccessReadBuffer(in))) {
			TTFSubsetter subsetter = new TTFSubsetter(font);
			characters.codePoints().forEach(subsetter::add);
			subsetter.setPrefix("Project-");
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			subsetter.writeToStream(out);
			byte[] bytes = out.toByteArray();
			assertThat(name).hasSize("Pretendard".length());
			replace(bytes, "Pretendard".getBytes(StandardCharsets.UTF_16BE), name.getBytes(StandardCharsets.UTF_16BE));
			replace(bytes, "Pretendard".getBytes(StandardCharsets.US_ASCII), name.getBytes(StandardCharsets.US_ASCII));
			return bytes;
		}
	}

	private static void replace(byte[] bytes, byte[] from, byte[] to) {
		for (int i = 0; i <= bytes.length - from.length; i++) {
			if (java.util.Arrays.equals(bytes, i, i + from.length, from, 0, from.length)) {
				System.arraycopy(to, 0, bytes, i, to.length);
			}
		}
	}

	private String upload(Browser browser, String project, String name, byte[] bytes) throws Exception {
		String csrf = browser.bootstrap().get("csrfToken").asString();
		var response = browser.raw("POST", "/v1/projects/" + project + "/design-fonts?fileName=" + name, bytes,
				Map.of("Origin", "http://localhost:5174", "X-CSRF-Token", csrf, "Content-Type", "application/octet-stream"));
		assertThat(response.statusCode()).isEqualTo(200);
		return json.readTree(response.body()).get("id").asString();
	}

	private JsonNode sample(Browser browser, String project) throws Exception {
		browser.post("/projects/" + project + "/sample-presentation", null, 204);
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation");
	}

	private String document(Browser browser, String project) throws Exception {
		return browser.get("/projects/" + project + "/sync-snapshot?scope=editor").get("presentation").get("id").asString();
	}

	private void text(Browser owner, String slide, String family) throws Exception {
		ObjectNode body = json.createObjectNode();
		body.put("generation", 1);
		body.put("clientMutationId", UUID.randomUUID().toString());
		ObjectNode element = body.putObject("element");
		element.put("id", UUID.randomUUID().toString()).put("type", "text");
		element.putObject("geometry").put("x", 20).put("y", 10 + z * 3).put("width", 280).put("height", 150)
			.put("rotation", 0).put("z", z++);
		element.set("content", json.readTree("{\"text\":\"가나다\"}"));
		element.set("style", json.readTree("{\"fontFamily\":\"" + family + "\",\"fontSize\":24,\"fontWeight\":400,"
				+ "\"color\":\"#141820\",\"align\":\"left\",\"lineHeight\":1.4}"));
		owner.request("POST", "/slides/" + slide + "/elements", body, 200, UUID.randomUUID().toString());
	}

	private byte[] export(Browser browser, String document, String format) throws Exception {
		var response = browser.raw("GET", "/v1/presentations/" + document + "/export?format=" + format, null, Map.of());
		assertThat(response.statusCode()).isEqualTo(200);
		return response.body();
	}

	// 담긴 글꼴 이름에서 여섯 글자 표시를 뺀다
	private static Set<String> fontNames(PDDocument pdf) throws Exception {
		Set<String> names = new HashSet<>();
		for (PDPage page : pdf.getPages()) {
			for (var name : page.getResources().getFontNames()) {
				PDFont font = page.getResources().getFont(name);
				names.add(font.getName().substring(7));
			}
		}
		return names;
	}

	private static List<String> pptxFonts(byte[] bytes) throws Exception {
		List<String> fonts = new java.util.ArrayList<>();
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(bytes))) {
			for (var slide : ppt.getSlides()) {
				for (XSLFShape shape : slide.getShapes()) {
					if (shape instanceof XSLFTextShape text) {
						for (XSLFTextParagraph paragraph : text.getTextParagraphs()) {
							for (XSLFTextRun run : paragraph.getTextRuns()) {
								if (run.getRawText().contains("가나다")) {
									fonts.add(run.getFontFamily());
								}
							}
						}
					}
				}
			}
		}
		return fonts;
	}

}
