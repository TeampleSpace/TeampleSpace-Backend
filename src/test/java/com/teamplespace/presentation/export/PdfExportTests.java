package com.teamplespace.presentation.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.rendering.PDFRenderer;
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

	static final UUID WEBP = new UUID(0, 1);

	static final UUID BROKEN = new UUID(0, 2);

	static final UUID HUGE = new UUID(0, 3);

	// 1x1 무손실 WebP
	static final byte[] WEBP_BYTES = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");

	static final String MISSING_IMAGE = "이미지를불러오지못했어요";

	static final String UNSUPPORTED = "아직파일에옮기지못하는요소예요";

	static ObjectNode example(String name) throws Exception {
		return (ObjectNode) JSON.readTree(Files.readString(EXAMPLES.resolve(name)));
	}

	static byte[] image(UUID id) {
		try {
			if (id.equals(PICTURE)) {
				return Files.readAllBytes(EXAMPLES.resolve("assets").resolve(PICTURE + ".png"));
			}
			if (id.equals(WEBP)) {
				return WEBP_BYTES;
			}
			if (id.equals(BROKEN)) {
				return new byte[] { (byte) 0x89, 'P', 'N', 'G', 1, 2, 3 };
			}
			if (id.getMostSignificantBits() == 5) {
				return many();
			}
			return id.equals(HUGE) ? huge() : null;
		}
		catch (Exception ex) {
			throw new IllegalStateException(ex);
		}
	}

	// 상한을 넘는 4200만 픽셀의 정상 PNG. 상한이 없으면 그려진다
	static byte[] huge() throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(7000, 6000, BufferedImage.TYPE_BYTE_BINARY), "png", out);
		return out.toByteArray();
	}

	static byte[] many;

	// 상한 바로 아래 3968만 픽셀 PNG. 파일은 작아도 풀 때는 픽셀 수만큼 일한다
	static synchronized byte[] many() throws Exception {
		if (many == null) {
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			ImageIO.write(new BufferedImage(6400, 6200, BufferedImage.TYPE_BYTE_BINARY), "png", out);
			many = out.toByteArray();
		}
		return many;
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

	static ObjectNode slide(ObjectNode... elements) {
		ObjectNode slide = JSON.createObjectNode();
		slide.put("id", UUID.randomUUID().toString());
		ArrayNode list = slide.putArray("elements");
		for (ObjectNode element : elements) {
			element.put("slideId", slide.get("id").asString());
			list.add(element);
		}
		return slide;
	}

	static ObjectNode element(int slide, int index) throws Exception {
		return (ObjectNode) example("presentation.json").get("slides").get(slide).get("elements").get(index).deepCopy();
	}

	// 문서 예제의 제목 글상자를 바탕으로 글과 굵기, 폭을 바꾼다
	static ObjectNode text(String text, int weight, int width) throws Exception {
		ObjectNode element = element(1, 0);
		((ObjectNode) element.get("content")).put("text", text);
		((ObjectNode) element.get("style")).put("fontWeight", weight).put("fontSize", 28);
		((ObjectNode) element.get("geometry")).put("width", width).put("height", 120);
		return element;
	}

	static ObjectNode picture(UUID id) throws Exception {
		ObjectNode element = element(1, 4);
		((ObjectNode) element.get("content")).put("fileObjectId", id.toString());
		return element;
	}

	static ObjectNode at(ObjectNode element, int x, int y) {
		((ObjectNode) element.get("geometry")).put("x", x).put("y", y);
		return element;
	}

	static ObjectNode gradient(int angle, int x, int width) throws Exception {
		ObjectNode element = element(0, 0);
		((ObjectNode) element.get("geometry")).put("x", x).put("y", 0).put("width", width).put("height", 720);
		((ObjectNode) element.get("style"))
			.set("gradient", JSON.readTree("{\"startColor\":\"#FF0000\",\"endColor\":\"#0000FF\",\"angle\":" + angle + "}"));
		return element;
	}

	static byte[] export(ObjectNode presentation) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		PdfExport.write(presentation, id -> image(UUID.fromString(id)), out);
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

	static int count(String text, String part) {
		return text.split(part, -1).length - 1;
	}

	static int images(PDPage page) {
		int count = 0;
		for (COSName ignored : page.getResources().getXObjectNames()) {
			count++;
		}
		return count;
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
	void sharedExampleBecomesPagesWithEmbeddedFontsAndText() throws Exception {
		ObjectNode presentation = example("presentation.json");
		try (PDDocument pdf = open(export(presentation))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(2);
			for (PDPage page : pdf.getPages()) {
				assertThat(page.getMediaBox().getWidth()).isEqualTo(960f);
				assertThat(page.getMediaBox().getHeight()).isEqualTo(540f);
			}
			assertThat(fonts(pdf)).containsExactlyInAnyOrder("Pretendard-Regular", "Pretendard-Medium", "Pretendard-Bold");
			// 글상자의 글은 개행과 줄바꿈 자리만 빼고 그대로 꺼낼 수 있다
			for (int i = 0; i < 2; i++) {
				String page = squeezed(text(pdf, i + 1));
				for (JsonNode element : presentation.get("slides").get(i).get("elements")) {
					if (element.get("type").asString().equals("text")) {
						assertThat(page).contains(squeezed(element.get("content").get("text").asString()));
					}
				}
				assertThat(page).doesNotContain(MISSING_IMAGE, UNSUPPORTED);
			}
			assertThat(images(pdf.getPage(1))).isEqualTo(1);
		}
	}

	@Test
	void emptyPresentationAndEmptySlideStillMakeAFile() throws Exception {
		try (PDDocument pdf = open(export(presentation()))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(1);
			assertThat(text(pdf, 1)).isBlank();
		}
		try (PDDocument pdf = open(export(presentation(slide(), slide())))) {
			assertThat(pdf.getNumberOfPages()).isEqualTo(2);
			assertThat(text(pdf, 2)).isBlank();
		}
	}

	@Test
	void glyphsMissingFromTheFontAreSkipped() throws Exception {
		ObjectNode element = text("가나 😀 漢字 ✓ 다라\u0007 끝", 400, 800);
		try (PDDocument pdf = open(export(presentation(slide(element))))) {
			String page = squeezed(text(pdf, 1));
			assertThat(page).contains("가나", "다라", "끝").doesNotContain("😀", "漢");
		}
	}

	@Test
	void linesBreakAtSpacesAndOnlyLongWordsBreakByCharacter() throws Exception {
		ObjectNode words = at(text("가나다 라마바", 400, 100), 40, 40);
		ObjectNode longWord = at(text("가나다라마바사아자차카타파하", 400, 100), 40, 300);
		try (PDDocument pdf = open(export(presentation(slide(words), slide(longWord))))) {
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
		for (int weight : List.of(100, 300, 500, 600, 700, 800, 900)) {
			ObjectNode element = at(text("굵기 " + weight, weight, 400), 40, y += 60);
			((ObjectNode) element.get("style")).put("fontFamily", "Noto Serif KR");
			elements.add(element);
		}
		try (PDDocument pdf = open(export(presentation(slide(elements.toArray(ObjectNode[]::new)))))) {
			assertThat(fonts(pdf)).containsExactlyInAnyOrder("Pretendard-Regular", "Pretendard-Medium",
					"Pretendard-SemiBold", "Pretendard-Bold", "Pretendard-ExtraBold", "Pretendard-Black");
		}
	}

	// 화면의 CSS 각도처럼 0도는 아래에서 위로, 90도는 왼쪽에서 오른쪽으로 시작색이 끝색이 된다
	@Test
	void gradientAnglesFollowTheScreen() throws Exception {
		try (PDDocument pdf = open(export(presentation(slide(gradient(0, 0, 640), gradient(90, 640, 640)))))) {
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			assertThat(new Color(page.getRGB(240, 530)).getRed()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(240, 10)).getBlue()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(490, 270)).getRed()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(950, 270)).getBlue()).isGreaterThan(200);
		}
	}

	@Test
	void webpIsDrawnAndMissingBrokenOrHugeImagesBecomePlaceholders() throws Exception {
		ObjectNode presentation = presentation(slide(at(picture(PICTURE), 0, 0), at(picture(WEBP), 640, 0),
				at(picture(UUID.randomUUID()), 0, 360), at(picture(BROKEN), 640, 360), at(picture(HUGE), 320, 200)));
		try (PDDocument pdf = open(export(presentation))) {
			assertThat(images(pdf.getPage(0))).isEqualTo(2);
			assertThat(count(squeezed(text(pdf, 1)), MISSING_IMAGE)).isEqualTo(3);
		}
	}

	// 한 번에 풀어 담는 픽셀 합이 상한을 넘으면 뒤의 이미지는 자리 표시가 된다
	@Test
	void imagesPastTheDecodedPixelBudgetBecomePlaceholders() throws Exception {
		List<ObjectNode> pictures = new ArrayList<>();
		for (int i = 0; i < 11; i++) {
			pictures.add(at(picture(new UUID(5, i)), i * 100, 0));
		}
		try (PDDocument pdf = open(export(presentation(slide(pictures.toArray(ObjectNode[]::new)))))) {
			assertThat(images(pdf.getPage(0))).isEqualTo(10);
			assertThat(count(squeezed(text(pdf, 1)), MISSING_IMAGE)).isEqualTo(1);
		}
	}

	// 편집기 고도화로 더해진 요소와 속성은 아직 그리지 않지만 변환은 실패하지 않는다
	@Test
	void laterElementsAndPropertiesBecomePlaceholdersOrAreIgnored() throws Exception {
		ObjectNode unknown = example("element-chart.json").put("type", "sticker");
		ObjectNode slide = slide(at(example("element-table.json"), 0, 0), at(example("element-chart.json"), 0, 300),
				at(example("element-shape-line-arrow.json"), 800, 40), at(example("element-shape-star.json"), 900, 200),
				at(unknown, 800, 500), at(example("element-shape-common-style.json"), 400, 400),
				at(example("element-text-ranges.json"), 400, 560));
		slide.set("background", JSON.readTree("{\"type\":\"color\",\"color\":\"#000000\"}"));
		try (PDDocument pdf = open(export(presentation(slide)))) {
			String page = squeezed(text(pdf, 1));
			assertThat(count(page, UNSUPPORTED)).isEqualTo(5);
			assertThat(page).contains("팀목표", "발표준비");
		}
	}

}
