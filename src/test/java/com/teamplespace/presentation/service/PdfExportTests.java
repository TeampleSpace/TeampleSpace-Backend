package com.teamplespace.presentation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.text.PDFTextStripper;
import org.junit.jupiter.api.Test;

import com.teamplespace.contracts.ContractSchemas;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ArrayNode;
import tools.jackson.databind.node.ObjectNode;

// 문서 JSON을 PDF로 만들고 PDFBox로 다시 열어 쪽, 글꼴, 글자를 확인한다
class PdfExportTests {

	static {
		System.setProperty("java.awt.headless", "true");
	}

	static final Path EXAMPLES = ContractSchemas.CONTRACTS.resolve("examples");

	static final ObjectMapper JSON = new ObjectMapper();

	static final UUID PICTURE = UUID.fromString("0193a000-0000-7000-8000-0000000000c1");

	static final UUID WEBP = UUID.fromString("0193a000-0000-7000-8000-0000000000c2");

	// 1x1 무손실 WebP
	static final byte[] WEBP_BYTES = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");

	static ObjectNode example(String name) throws Exception {
		return (ObjectNode) JSON.readTree(Files.readString(EXAMPLES.resolve(name)));
	}

	static byte[] image(UUID id) {
		try {
			if (id.equals(PICTURE)) {
				return Files.readAllBytes(EXAMPLES.resolve("assets").resolve(PICTURE + ".png"));
			}
			return id.equals(WEBP) ? WEBP_BYTES : null;
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	static ObjectNode presentation(ObjectNode... slides) throws Exception {
		ObjectNode presentation = example("presentation.json");
		ArrayNode ids = presentation.putArray("slideIds");
		ArrayNode list = presentation.putArray("slides");
		for (ObjectNode slide : slides) {
			ids.add(slide.get("id"));
			list.add(slide);
		}
		return presentation;
	}

	static ObjectNode slide(JsonNode background, ObjectNode... elements) {
		ObjectNode slide = JSON.createObjectNode();
		slide.put("id", UUID.randomUUID().toString());
		if (background != null) {
			slide.set("background", background);
		}
		ArrayNode list = slide.putArray("elements");
		for (ObjectNode element : elements) {
			element.put("slideId", slide.get("id").asString());
			list.add(element);
		}
		return slide;
	}

	static ObjectNode text(String text, int weight, float width) throws Exception {
		ObjectNode element = example("element-text-ranges.json");
		((ObjectNode) element.get("content")).put("text", text).remove("ranges");
		ObjectNode style = (ObjectNode) element.get("style");
		style.put("fontWeight", weight).put("list", "none").put("letterSpacing", 0);
		((ObjectNode) element.get("geometry")).put("width", width);
		return element;
	}

	static ObjectNode at(ObjectNode element, int x, int y) {
		((ObjectNode) element.get("geometry")).put("x", x).put("y", y);
		return element;
	}

	static ObjectNode shape(String kind) throws Exception {
		ObjectNode element = example("element-shape-star.json");
		ObjectNode content = ((ObjectNode) element.get("content")).put("shape", kind);
		if (!kind.equals("star")) {
			content.remove(List.of("points", "innerRatio"));
		}
		((ObjectNode) element.get("geometry")).put("width", 200).put("height", 140).put("rotation", 15);
		((ObjectNode) element.get("style")).put("cornerRadius", 24).put("flipX", true);
		return element;
	}

	static ObjectNode chart(String kind) throws Exception {
		ObjectNode element = example("element-chart.json");
		((ObjectNode) element.get("content")).put("kind", kind);
		((ObjectNode) element.get("geometry")).put("width", 380).put("height", 300);
		((ObjectNode) element.get("style")).put("showValues", true);
		if (kind.equals("pie")) {
			((ArrayNode) element.get("content").get("series").get(1).get("values")).set(2, 0);
			((ArrayNode) element.get("content").get("series").get(0).get("values")).set(2, 20);
		}
		return element;
	}

	// 문서 예제의 두 장 뒤에 모든 요소 종류와 배경 세 가지를 담은 장을 더한다
	static ObjectNode everything() throws Exception {
		ObjectNode base = example("presentation.json");
		List<ObjectNode> slides = new ArrayList<>();
		base.get("slides").forEach(slide -> slides.add((ObjectNode) slide));
		slides.get(0).set(
				"background", JSON.readTree("{\"type\":\"gradient\",\"startColor\":\"#285BDD\",\"endColor\":\"#141820\",\"angle\":135}"));
		ObjectNode crop = (ObjectNode) slides.get(1).get("elements").get(4).deepCopy();
		((ObjectNode) crop.get("style")).put("flipY", true).put("opacity", 0.6);
		slides.add(slide(JSON.readTree("{\"type\":\"color\",\"color\":\"#F4F6FA\"}"),
				at(example("element-shape-common-style.json"), 40, 40),
				at(example("element-shape-line-arrow.json"), 420, 60),
				at(example("element-shape-star.json"), 900, 40),
				at(shape("ellipse"), 40, 300), at(shape("triangle"), 280, 300), at(shape("polygon"), 520, 300),
				at(shape("bubble"), 760, 300), at(shape("rect"), 1000, 300), at(shape("line"), 40, 560)));
		ObjectNode table = at(example("element-table.json"), 40, 40);
		((ObjectNode) table.get("style")).set("shadow",
				JSON.readTree("{\"color\":\"#000000\",\"blur\":12,\"offsetX\":6,\"offsetY\":6,\"opacity\":0.3}"));
		slides.add(slide(null, table, at(example("element-text-ranges.json"), 40, 400), at(crop, 820, 360)));
		slides.add(slide(JSON.readTree("{\"type\":\"image\",\"fileObjectId\":\"" + PICTURE + "\",\"url\":\"/x\",\"fit\":\"contain\"}"),
				at(chart("bar"), 20, 40), at(chart("line"), 440, 40), at(chart("pie"), 860, 40)));
		return presentation(slides.toArray(ObjectNode[]::new));
	}

	static byte[] export(ObjectNode presentation) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		PdfExport.write(presentation, PdfExportTests::image, out);
		return out.toByteArray();
	}

	static PDDocument open(byte[] pdf) throws Exception {
		return Loader.loadPDF(pdf);
	}

	static String text(PDDocument pdf, int page) throws Exception {
		PDFTextStripper stripper = new PDFTextStripper();
		stripper.setStartPage(page);
		stripper.setEndPage(page);
		return stripper.getText(pdf);
	}

	static String squeezed(String text) {
		return text.replaceAll("\\s+", "");
	}

	static Set<String> fonts(PDDocument pdf) throws Exception {
		Set<String> names = new HashSet<>();
		for (PDPage page : pdf.getPages()) {
			for (COSName name : page.getResources().getFontNames()) {
				PDFont font = page.getResources().getFont(name);
				assertThat(font).isInstanceOf(PDType0Font.class);
				assertThat(font.isEmbedded()).isTrue();
				// 쓰인 글자만 담은 글꼴은 이름 앞에 여섯 글자 표시가 붙는다
				assertThat(font.getName()).matches("[A-Z]{6}\\+Pretendard-\\w+");
				names.add(font.getName().substring(7));
			}
		}
		return names;
	}

	@Test
	void everyElementKindBecomesPagesWithEmbeddedFontsAndText() throws Exception {
		ObjectNode presentation = everything();
		try (PDDocument pdf = open(export(presentation))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(5);
			for (PDPage page : pdf.getPages()) {
				assertThat(page.getMediaBox().getWidth()).isEqualTo(960f);
				assertThat(page.getMediaBox().getHeight()).isEqualTo(540f);
			}
			assertThat(fonts(pdf)).contains("Pretendard-Regular", "Pretendard-Bold");

			// 글상자의 글은 개행과 줄바꿈 자리만 빼고 그대로 꺼낼 수 있다
			JsonNode slides = presentation.get("slides");
			for (int i = 0; i < slides.size(); i++) {
				String page = squeezed(text(pdf, i + 1)).replace("\u2022", "");
				for (JsonNode element : slides.get(i).get("elements")) {
					if (element.get("type").asString().equals("text")) {
						String expected = element.get("content").get("text").asString().replace("\uD83D\uDE00", "");
						assertThat(page).contains(squeezed(expected));
					}
				}
			}
			String table = squeezed(text(pdf, 4));
			assertThat(table).contains("역할", "담당", "마감", "자료조사", "김민지", "12월18일", "슬라이드제작", "이도윤", "12월20일");
			String charts = squeezed(text(pdf, 5));
			assertThat(charts).contains("주간설문응답", "1주", "2주", "3주", "찬성", "반대", "55.5");
			assertThat(pdf.getPage(1).getResources().getXObjectNames()).isNotEmpty();
			assertThat(pdf.getPage(4).getResources().getXObjectNames()).isNotEmpty();
		}
	}

	@Test
	void emptyPresentationAndEmptySlideStillMakeAFile() throws Exception {
		try (PDDocument pdf = open(export(presentation()))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(1);
			assertThat(text(pdf, 1)).isBlank();
		}
		try (PDDocument pdf = open(export(presentation(slide(null), slide(null))))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(2);
			assertThat(text(pdf, 2)).isBlank();
		}
	}

	@Test
	void glyphsMissingFromTheFontAreSkipped() throws Exception {
		ObjectNode element = text("가나 \uD83D\uDE00 漢字 \u2713 다라\u0007 끝", 400, 800);
		try (PDDocument pdf = open(export(presentation(slide(null, element))))) {
			String page = squeezed(text(pdf, 1));
			assertThat(page).contains("가나", "다라", "끝").doesNotContain("\uD83D\uDE00", "漢");
		}
	}

	@Test
	void linesBreakAtSpacesAndOnlyLongWordsBreakByCharacter() throws Exception {
		ObjectNode words = at(text("가나다 라마바", 400, 100), 40, 40);
		ObjectNode longWord = at(text("가나다라마바사아자차카타파하", 400, 100), 40, 300);
		try (PDDocument pdf = open(export(presentation(slide(null, words), slide(null, longWord))))) {
			assertThat(text(pdf, 1).strip().split("\\R")).containsExactly("가나다", "라마바");
			String[] pieces = text(pdf, 2).strip().split("\\R");
			assertThat(pieces).hasSizeGreaterThan(1);
			assertThat(String.join("", pieces)).isEqualTo("가나다라마바사아자차카타파하");
		}
	}

	@Test
	void weightsPickTheNearestFileAndOtherFamiliesUsePretendard() throws Exception {
		List<ObjectNode> elements = new ArrayList<>();
		int y = 0;
		for (int weight : List.of(100, 300, 500, 600, 800, 900)) {
			ObjectNode element = at(text("굵기 " + weight, weight, 400), 40, y += 60);
			((ObjectNode) element.get("style")).put("fontFamily", "Noto Serif KR");
			elements.add(element);
		}
		ObjectNode bold = at(text("굵게 보통", 400, 400), 40, y + 60);
		((ObjectNode) bold.get("content")).set("ranges", JSON.readTree("[{\"start\":0,\"end\":2,\"bold\":true}]"));
		elements.add(bold);
		try (PDDocument pdf = open(
				export(presentation(slide(null, elements.toArray(ObjectNode[]::new)))))) {
			assertThat(fonts(pdf)).containsExactlyInAnyOrder("Pretendard-Regular", "Pretendard-Medium",
					"Pretendard-SemiBold", "Pretendard-Bold", "Pretendard-ExtraBold", "Pretendard-Black");
		}
	}

	@Test
	void unreadableOrMissingImagesBecomePlaceholders() throws Exception {
		ObjectNode missing = (ObjectNode) example("presentation.json").get("slides").get(1).get("elements").get(4).deepCopy();
		((ObjectNode) missing.get("content")).put("fileObjectId", UUID.randomUUID().toString());
		ObjectNode webp = missing.deepCopy();
		((ObjectNode) webp.get("content")).put("fileObjectId", WEBP.toString());
		JsonNode background = JSON.readTree("{\"type\":\"image\",\"fileObjectId\":\"" + WEBP + "\",\"url\":\"/x\"}");
		try (PDDocument pdf = open(
				export(presentation(slide(background, missing, at(webp, 40, 40)))))) {
			assertThat(squeezed(text(pdf, 1))).contains("이미지를불러오지못했어요");
		}
	}

}
