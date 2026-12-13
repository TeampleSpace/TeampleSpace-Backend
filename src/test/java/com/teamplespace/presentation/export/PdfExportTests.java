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
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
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

	static final UUID WEBP = UUID.fromString("0193a000-0000-7000-8000-0000000000c2");

	// 1x1 무손실 WebP
	static final byte[] WEBP_BYTES = Base64.getDecoder().decode("UklGRhoAAABXRUJQVlA4TA0AAAAvAAAAEAcQERGIiP4HAA==");

	static final UUID BROKEN = new UUID(0, 2);

	static final UUID HUGE = new UUID(0, 3);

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

	static ObjectNode picture(UUID id) throws Exception {
		ObjectNode element = (ObjectNode) example("presentation.json").get("slides").get(1).get("elements").get(4).deepCopy();
		((ObjectNode) element.get("content")).put("fileObjectId", id.toString());
		return element;
	}

	static ObjectNode gradient(int angle, int x, int width) throws Exception {
		ObjectNode element = (ObjectNode) example("presentation.json").get("slides").get(0).get("elements").get(0).deepCopy();
		((ObjectNode) element.get("geometry")).put("x", x).put("y", 0).put("width", width).put("height", 720);
		((ObjectNode) element.get("style"))
			.set("gradient", JSON.readTree("{\"startColor\":\"#FF0000\",\"endColor\":\"#0000FF\",\"angle\":" + angle + "}"));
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
				at(chart("bar"), 20, 40), at(chart("line"), 440, 40), at(chart("pie"), 860, 40),
				at(example("element-chart.json").put("type", "sticker"), 440, 400)));
		return presentation(slides.toArray(ObjectNode[]::new));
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

	// 투명한 요소의 이미지는 묶음 그림 안에 있어 안쪽까지 센다
	static int images(PDPage page) throws Exception {
		return images(page.getResources());
	}

	static int images(PDResources resources) throws Exception {
		int count = 0;
		for (COSName name : resources.getXObjectNames()) {
			PDXObject object = resources.getXObject(name);
			count += object instanceof PDFormXObject form ? images(form.getResources()) : 1;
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
			// 표와 차트는 다음 이슈에서 그린다. 그때까지 모르는 종류처럼 같은 자리의 자리 표시다
			assertThat(count(squeezed(text(pdf, 4)), UNSUPPORTED)).isEqualTo(1);
			assertThat(squeezed(text(pdf, 4))).doesNotContain("자료조사");
			assertThat(count(squeezed(text(pdf, 5)), UNSUPPORTED)).isEqualTo(4);
			assertThat(images(pdf.getPage(1))).isPositive();
			assertThat(images(pdf.getPage(4))).isPositive();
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

	// 화면의 CSS 각도처럼 0도는 아래에서 위로, 90도는 왼쪽에서 오른쪽으로 시작색이 끝색이 된다
	// 투명도는 화면처럼 요소 전체에 한 겹으로 걸린다. 채우기와 테두리가 겹친 곳도 테두리 색만 비친다
	@Test
	void opacityAppliesOnceToTheWholeElement() throws Exception {
		ObjectNode element = at(shape("rect"), 100, 100);
		((ObjectNode) element.get("geometry")).put("width", 400).put("height", 300).put("rotation", 0);
		ObjectNode style = (ObjectNode) element.get("style");
		style.put("fill", "#FF0000").put("stroke", "#0000FF").put("strokeWidth", 40).put("strokeDash", "solid").put("cornerRadius", 0)
			.put("opacity", 0.5).remove(List.of("gradient", "flipX"));
		try (PDDocument pdf = open(export(presentation(slide(null, element))))) {
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			// 테두리 안쪽 절반은 채우기 위에 겹친다. 한 겹이면 파랑만 반쯤 비쳐 초록이 흰 바탕의 절반쯤 남는다
			Color overlap = new Color(page.getRGB(Math.round(110 * 0.75f), Math.round(250 * 0.75f)));
			assertThat(overlap.getGreen()).isBetween(110, 145);
			assertThat(overlap.getBlue()).isGreaterThan(230);
			Color inside = new Color(page.getRGB(Math.round(300 * 0.75f), Math.round(250 * 0.75f)));
			assertThat(inside.getRed()).isGreaterThan(230);
			assertThat(inside.getGreen()).isBetween(110, 145);
		}
	}

	// 그림자 글자는 그려지지만 복사와 검색에는 한 번만 잡힌다
	@Test
	void textShadowIsDrawnButExtractedOnce() throws Exception {
		ObjectNode element = at(text("그림자 글", 700, 400), 100, 100);
		((ObjectNode) element.get("style")).put("color", "#FFFFFF").set("shadow",
				JSON.readTree("{\"color\":\"#000000\",\"blur\":0,\"offsetX\":20,\"offsetY\":20,\"opacity\":1}"));
		try (PDDocument pdf = open(export(presentation(slide(null, element))))) {
			assertThat(count(squeezed(text(pdf, 1)), "그림자글")).isEqualTo(1);
			// 흰 글자라 어두운 점은 그림자에서만 나온다
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			int dark = 0;
			for (int y = 0; y < page.getHeight(); y++) {
				for (int x = 0; x < page.getWidth(); x++) {
					dark += new Color(page.getRGB(x, y)).getRed() < 200 ? 1 : 0;
				}
			}
			assertThat(dark).isGreaterThan(50);
		}
	}

	@Test
	void gradientAnglesFollowTheScreen() throws Exception {
		try (PDDocument pdf = open(export(presentation(slide(null, gradient(0, 0, 640), gradient(90, 640, 640)))))) {
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			assertThat(new Color(page.getRGB(240, 530)).getRed()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(240, 10)).getBlue()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(490, 270)).getRed()).isGreaterThan(200);
			assertThat(new Color(page.getRGB(950, 270)).getBlue()).isGreaterThan(200);
		}
	}

	@Test
	void webpIsDrawnAndMissingBrokenOrHugeImagesBecomePlaceholders() throws Exception {
		ObjectNode presentation = presentation(slide(null, at(picture(PICTURE), 0, 0), at(picture(WEBP), 640, 0),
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
		try (PDDocument pdf = open(export(presentation(slide(null, pictures.toArray(ObjectNode[]::new)))))) {
			assertThat(images(pdf.getPage(0))).isEqualTo(10);
			assertThat(count(squeezed(text(pdf, 1)), MISSING_IMAGE)).isEqualTo(1);
		}
	}

}
