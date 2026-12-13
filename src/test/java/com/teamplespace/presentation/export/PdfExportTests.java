package com.teamplespace.presentation.export;

import static org.assertj.core.api.Assertions.assertThat;

import java.awt.Color;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Function;

import javax.imageio.ImageIO;

import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TTFSubsetter;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.Loader;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.font.PDFont;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.PDXObject;
import org.apache.pdfbox.pdmodel.graphics.form.PDFormXObject;
import org.apache.pdfbox.rendering.PDFRenderer;
import org.apache.pdfbox.text.PDFTextStripper;
import org.apache.pdfbox.text.PDFTextStripperByArea;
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

	static final String PROJECT_FONT = "ProjectFont-" + new UUID(9, 1);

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

	static ObjectNode chart(String kind, int width, String categories, String series) throws Exception {
		ObjectNode element = chart(kind);
		ObjectNode content = (ObjectNode) element.get("content");
		content.set("categories", JSON.readTree(categories));
		content.set("series", JSON.readTree(series));
		((ObjectNode) element.get("geometry")).put("width", width);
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

	// Pretendard에서 몇 글자만 떼어 이름을 바꾼 TTF를 프로젝트 글꼴로 쓴다
	static byte[] projectFont(String characters) throws Exception {
		try (InputStream in = PdfExport.class.getResourceAsStream("/fonts/Pretendard-Regular.ttf");
				TrueTypeFont font = new TTFParser().parse(new RandomAccessReadBuffer(in))) {
			TTFSubsetter subsetter = new TTFSubsetter(font);
			characters.codePoints().forEach(subsetter::add);
			subsetter.setPrefix("Project-");
			ByteArrayOutputStream out = new ByteArrayOutputStream();
			subsetter.writeToStream(out);
			return out.toByteArray();
		}
	}

	static byte[] export(ObjectNode presentation, Function<String, byte[]> fonts) throws Exception {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		PdfExport.write(presentation, id -> image(UUID.fromString(id)), fonts, out);
		return out.toByteArray();
	}

	// 담긴 글꼴 이름에서 여섯 글자 표시를 뺀다
	static Set<String> fontNames(PDDocument pdf) throws Exception {
		Set<String> names = new HashSet<>();
		for (PDPage page : pdf.getPages()) {
			for (COSName name : page.getResources().getFontNames()) {
				PDFont font = page.getResources().getFont(name);
				assertThat(font.isEmbedded()).isTrue();
				names.add(font.getName().substring(7));
			}
		}
		return names;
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

	static List<String> words(String text) {
		return List.of(text.strip().split("\\s+"));
	}

	// 캔버스 좌표의 점. 1배로 그린 쪽은 캔버스의 0.75배다
	static Color pixel(BufferedImage page, int x, int y) {
		return new Color(page.getRGB(Math.round(x * 0.75f), Math.round(y * 0.75f)));
	}

	// 캔버스 좌표의 사각형 안 글을 꺼낸다
	static String area(PDDocument pdf, int x, int y, int w, int h) throws Exception {
		PDFTextStripperByArea stripper = new PDFTextStripperByArea();
		stripper.addRegion("area", new Rectangle2D.Float(x * 0.75f, y * 0.75f, w * 0.75f, h * 0.75f));
		stripper.extractRegions(pdf.getPage(0));
		return squeezed(stripper.getTextForRegion("area"));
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
			// 표와 차트는 글로 꺼낼 수 있고 모르는 종류만 자리 표시다
			assertThat(squeezed(text(pdf, 4))).contains("역할", "자료조사", "12월20일").doesNotContain(UNSUPPORTED);
			assertThat(squeezed(text(pdf, 5))).contains("주간설문응답", "1주", "찬성", "반대");
			assertThat(count(squeezed(text(pdf, 5)), UNSUPPORTED)).isEqualTo(1);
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

	// 서식 구간은 줄바꿈과 목록 항목을 걸쳐도 이어지고 이모지 쌍 가운데에서 시작해도 글이 깨지지 않는다
	@Test
	void rangesCrossLinesAndSurrogatePairs() throws Exception {
		ObjectNode lines = at(text("가나\n다라", 400, 400), 40, 40);
		((ObjectNode) lines.get("content")).set("ranges", JSON.readTree("[{\"start\":1,\"end\":4,\"bold\":true}]"));
		ObjectNode items = at(text("가나\n다라", 400, 400), 40, 200);
		((ObjectNode) items.get("style")).put("list", "number");
		((ObjectNode) items.get("content")).set("ranges", JSON.readTree("[{\"start\":1,\"end\":4,\"bold\":true}]"));
		ObjectNode emoji = at(text("가\uD83D\uDE00나", 400, 400), 40, 360);
		((ObjectNode) emoji.get("content")).set("ranges", JSON.readTree("[{\"start\":2,\"end\":4,\"bold\":true}]"));
		try (PDDocument pdf = open(export(presentation(slide(null, lines, items, emoji))))) {
			assertThat(fonts(pdf)).containsExactlyInAnyOrder("Pretendard-Regular", "Pretendard-Bold");
			String text = squeezed(text(pdf, 1));
			assertThat(count(text, "가나")).isEqualTo(3);
			assertThat(count(text, "다라")).isEqualTo(2);
		}
	}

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
			Color overlap = new Color(page.getRGB(Math.round(130 * 0.75f), Math.round(250 * 0.75f)));
			assertThat(overlap.getGreen()).isBetween(110, 145);
			assertThat(overlap.getBlue()).isGreaterThan(230);
			Color inside = new Color(page.getRGB(Math.round(300 * 0.75f), Math.round(250 * 0.75f)));
			assertThat(inside.getRed()).isGreaterThan(230);
			assertThat(inside.getGreen()).isBetween(110, 145);
		}
	}

	// 테두리는 굵기 전체가 요소 상자 안쪽에 보이고 짧은 변의 절반보다 굵어지지 않는다
	@Test
	void borderStaysInsideTheElementBox() throws Exception {
		ObjectNode rect = at(shape("rect"), 100, 100);
		((ObjectNode) rect.get("geometry")).put("width", 400).put("height", 300).put("rotation", 0);
		((ObjectNode) rect.get("style")).put("fill", "#FF0000").put("stroke", "#0000FF").put("strokeWidth", 40)
			.put("strokeDash", "solid").put("cornerRadius", 0).remove(List.of("gradient", "flipX"));
		ObjectNode thick = rect.deepCopy();
		((ObjectNode) thick.get("style")).put("strokeWidth", 1000);
		try (PDDocument pdf = open(export(presentation(slide(null, rect), slide(null, thick))))) {
			PDFRenderer renderer = new PDFRenderer(pdf);
			BufferedImage page = renderer.renderImage(0, 1);
			assertThat(pixel(page, 136, 250).getBlue()).isGreaterThan(200);
			assertThat(pixel(page, 136, 250).getRed()).isLessThan(60);
			assertThat(pixel(page, 146, 250).getRed()).isGreaterThan(200);
			assertThat(pixel(page, 96, 250).getGreen()).isGreaterThan(230);
			BufferedImage clamped = renderer.renderImage(1, 1);
			assertThat(pixel(clamped, 300, 250).getBlue()).isGreaterThan(200);
			assertThat(pixel(clamped, 96, 250).getGreen()).isGreaterThan(230);
			assertThat(pixel(clamped, 300, 96).getGreen()).isGreaterThan(230);
		}
	}

	// 그리기 규칙: 가운데 정렬 목록의 표식은 글과 함께 움직이고 글상자는 뒤집지 않는다. 점선은 4w와 3w, 화살촉은 선 길이의 절반까지이고 몸통은 밑변에서 끝난다. 그림자 거리는 슬라이드 기준이다
	@Test
	void drawingRulesMatchTheScreen() throws Exception {
		ObjectNode centered = at(text("가나", 400, 700), 100, 100);
		((ObjectNode) centered.get("style")).put("align", "center").put("list", "bullet").put("verticalAlign", "top");
		ObjectNode flipped = at(text("가나", 400, 700), 100, 400);
		((ObjectNode) flipped.get("style")).put("flipX", true).put("verticalAlign", "top");
		ObjectNode dashed = line(100, 400, "dash", "none");
		ObjectNode arrow = line(600, 40, "solid", "arrow");
		ObjectNode rect = at(shape("rect"), 900, 100);
		((ObjectNode) rect.get("geometry")).put("width", 200).put("height", 100).put("rotation", 90);
		((ObjectNode) rect.get("style")).put("fill", "#FFFFFF").put("strokeWidth", 0).remove(List.of("gradient", "flipX"));
		((ObjectNode) rect.get("style")).set("shadow",
				JSON.readTree("{\"color\":\"#000000\",\"blur\":0,\"offsetX\":40,\"offsetY\":0,\"opacity\":1}"));
		try (PDDocument pdf = open(export(presentation(slide(null, centered, flipped, dashed, arrow, rect))))) {
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			assertThat(dark(page, 100, 100, 150, 220)).isZero();
			assertThat(dark(page, 380, 100, 440, 220)).isPositive();
			assertThat(dark(page, 100, 400, 200, 520)).isPositive();
			assertThat(dark(page, 700, 400, 800, 520)).isZero();
			assertThat(pixel(page, 120, 600).getRed()).isLessThan(60);
			assertThat(pixel(page, 155, 600).getRed()).isGreaterThan(230);
			assertThat(pixel(page, 190, 600).getRed()).isLessThan(60);
			assertThat(pixel(page, 615, 610).getRed()).isGreaterThan(230);
			assertThat(pixel(page, 624, 603).getRed()).isLessThan(60);
			assertThat(pixel(page, 1070, 150).getRed()).isLessThan(60);
			assertThat(pixel(page, 1000, 270).getRed()).isGreaterThan(230);
		}
	}

	static ObjectNode line(int x, int width, String dash, String end) throws Exception {
		ObjectNode line = at(shape("line"), x, 550);
		((ObjectNode) line.get("geometry")).put("width", width).put("height", 100).put("rotation", 0);
		((ObjectNode) line.get("style")).put("stroke", "#0000FF").put("strokeWidth", 10).put("strokeDash", dash).put("lineEnd", end)
			.remove(List.of("gradient", "flipX"));
		return line;
	}

	// 캔버스 좌표의 사각형 안에서 어두운 점의 수를 센다
	static int dark(BufferedImage page, int left, int top, int right, int bottom) {
		int dark = 0;
		for (int y = Math.round(top * 0.75f); y < Math.round(bottom * 0.75f); y++) {
			for (int x = Math.round(left * 0.75f); x < Math.round(right * 0.75f); x++) {
				dark += new Color(page.getRGB(x, y)).getRed() < 128 ? 1 : 0;
			}
		}
		return dark;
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

	// 화면의 CSS 각도처럼 0도는 아래에서 위로, 90도는 왼쪽에서 오른쪽으로 시작색이 끝색이 된다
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

	// 표는 상자에서 잘라 바깥 테두리는 안쪽 절반만 보인다. 칸을 넘친 글은 세로 정렬과 상관없이 첫 줄부터 놓고 칸에서 잘린다
	@Test
	void tableFollowsScreenRules() throws Exception {
		ObjectNode table = at(example("element-table.json"), 100, 100);
		((ObjectNode) table.get("geometry")).put("width", 400).put("height", 200);
		ObjectNode content = (ObjectNode) table.get("content");
		content.set("cells", JSON.readTree("[[{\"text\":\"머리\"},{\"text\":\"글\"}],"
				+ "[{\"text\":\"첫줄\\n둘\\n셋\\n넷\\n다섯\\n여섯\\n일곱\\n여덟\"},{\"text\":\"\"}]]"));
		content.remove(List.of("columnWidths", "rowHeights"));
		((ObjectNode) table.get("style")).put("borderColor", "#FF0000").put("borderWidth", 20).put("headerFill", "#0000FF")
			.remove(List.of("verticalAlign", "lineHeight"));
		try (PDDocument pdf = open(export(presentation(slide(null, table))))) {
			BufferedImage page = new PDFRenderer(pdf).renderImage(0, 1);
			assertThat(pixel(page, 94, 250).getGreen()).isGreaterThan(230);
			// 바깥 테두리는 굵기 전체가 상자 안쪽에 보인다
			assertThat(pixel(page, 116, 250).getRed()).isGreaterThan(200);
			assertThat(pixel(page, 116, 250).getGreen()).isLessThan(60);
			assertThat(pixel(page, 280, 116).getRed()).isGreaterThan(200);
			assertThat(pixel(page, 280, 128).getBlue()).isGreaterThan(200);
			assertThat(pixel(page, 280, 128).getRed()).isLessThan(60);
			// 넘친 글은 표 아래로 그려지지 않는다
			int dark = 0;
			for (int y = 305; y < 360; y++) {
				for (int x = 105; x < 170; x++) {
					dark += pixel(page, x, y).getRed() < 200 ? 1 : 0;
				}
			}
			assertThat(dark).isZero();
			// 세로 정렬이 없으면 가운데이고 머리글 행은 굵게 쓴다
			assertThat(area(pdf, 100, 140, 200, 30)).isEqualTo("머리");
			assertThat(area(pdf, 100, 200, 200, 36)).isEqualTo("첫줄");
			assertThat(fonts(pdf)).contains("Pretendard-Bold", "Pretendard-Regular");
		}
	}

	// 눈금은 1, 2, 5 간격이고 눈금 글자는 간격의 소수 자릿수에, 값 글자는 둘째 자리까지 맞춘다
	@Test
	void chartTicksAndValuesFollowScreenRules() throws Exception {
		ObjectNode bar = chart("bar", 600, "[\"가\",\"나\",\"다\"]", "[{\"name\":\"매출\",\"values\":[1200,-300,0]}]");
		ObjectNode line = chart("line", 600, "[\"가\",\"나\"]", "[{\"name\":\"비율\",\"values\":[0.1,0.25]}]");
		try (PDDocument pdf = open(export(presentation(slide(null, at(bar, 0, 0)), slide(null, at(line, 0, 0)))))) {
			assertThat(words(text(pdf, 1))).contains("1,500", "1,000", "500", "0", "-500", "1,200", "-300", "매출")
				.doesNotContain("2,000", "-1,000");
			assertThat(words(text(pdf, 2))).contains("0.0", "0.1", "0.2", "0.3", "0.25").doesNotContain("0.4");
		}
	}

	// 범례는 이름이 빈 계열을 빼고 두 줄까지만 그린다. 제목은 한 줄로 말줄임한다
	// 눈금 간격이 0으로 떨어지는 극소값도 내보내기가 실패하지 않는다
	@Test
	void chartWithTinyValuesStillExports() throws Exception {
		ObjectNode tiny = chart("bar", 600, "[\"가\"]", "[{\"name\":\"값\",\"values\":[1e-323]}]");
		try (PDDocument pdf = open(export(presentation(slide(null, at(tiny, 0, 0)))))) {
			assertThat(words(text(pdf, 1))).contains("0.000000");
		}
	}

	@Test
	void chartLegendKeepsTwoLinesAndTitleIsShortened() throws Exception {
		StringBuilder series = new StringBuilder("[{\"name\":\"\",\"values\":[1]}");
		for (String name : List.of("가가가가가", "나나나나나", "다다다다다", "라라라라라", "마마마마마", "바바바바바")) {
			series.append(",{\"name\":\"").append(name).append("\",\"values\":[1]}");
		}
		ObjectNode chart = chart("bar", 300, "[\"항목\"]", series.append("]").toString());
		((ObjectNode) chart.get("content")).put("title", "아주 긴 제목이라서 한 줄에 다 들어가지 않는 차트 제목");
		try (PDDocument pdf = open(export(presentation(slide(null, at(chart, 0, 0)))))) {
			String page = squeezed(text(pdf, 1));
			assertThat(page).contains("가가가가가", "나나나나나", "다다다다다", "라라라라라", "\u2026")
				.doesNotContain("마마마마마", "바바바바바", "차트제목");
		}
	}

	// 원은 퍼센트를 정수로 반올림하고 5%보다 작은 조각에는 적지 않는다. 모두 0이면 조각 없이 테두리만 그린다
	@Test
	void pieShowsRoundedPercentsForLargeSlicesOnly() throws Exception {
		ObjectNode pie = chart("pie", 400, "[\"가\",\"나\",\"다\"]", "[{\"name\":\"비율\",\"values\":[1,1.4,97.6]}]");
		ObjectNode zero = chart("pie", 400, "[\"가\",\"나\"]", "[{\"name\":\"비율\",\"values\":[0,0]}]");
		try (PDDocument pdf = open(export(presentation(slide(null, at(pie, 0, 0)), slide(null, at(zero, 0, 0)))))) {
			assertThat(words(text(pdf, 1))).contains("98%", "가", "나", "다").doesNotContain("1%", "97.6", "비율");
			assertThat(text(pdf, 2)).doesNotContain("%");
		}
	}

	// 프로젝트 글꼴은 글상자, 표, 차트에 담기고 그 글꼴에 없는 글자는 Pretendard로 그린다
	@Test
	void projectFontIsEmbeddedAndMissingGlyphsUsePretendard() throws Exception {
		byte[] font = projectFont(" 가나");
		ObjectNode text = at(text("가나 다라", 400, 400), 40, 40);
		((ObjectNode) text.get("style")).put("fontFamily", PROJECT_FONT);
		ObjectNode table = at(example("element-table.json"), 40, 200);
		((ObjectNode) table.get("content")).set("cells", JSON.readTree("[[{\"text\":\"가나\"}]]"));
		((ObjectNode) table.get("content")).remove(List.of("columnWidths", "rowHeights"));
		((ObjectNode) table.get("style")).put("fontFamily", PROJECT_FONT);
		try (PDDocument pdf = open(export(presentation(slide(null, text, table)), family -> family.equals(PROJECT_FONT) ? font : null))) {
			assertThat(squeezed(text(pdf, 1))).contains("가나다라");
			// 머리글 행은 굵게 그려도 같은 프로젝트 글꼴이다
			assertThat(fontNames(pdf)).containsExactlyInAnyOrder("Project-Pretendard-Regular", "Pretendard-Regular");
		}
	}

	// 굵기 파일이 하나뿐인 프로젝트 글꼴은 화면처럼 테두리를 더해 굵게 그린다
	@Test
	void boldProjectFontIsSynthesized() throws Exception {
		byte[] font = projectFont("가나");
		ObjectNode bold = at(text("가나", 700, 400), 40, 40);
		((ObjectNode) bold.get("style")).put("fontFamily", PROJECT_FONT);
		ObjectNode regular = at(text("가나", 400, 400), 40, 200);
		((ObjectNode) regular.get("style")).put("fontFamily", PROJECT_FONT);
		try (PDDocument pdf = open(export(presentation(slide(null, bold), slide(null, regular)),
				family -> family.equals(PROJECT_FONT) ? font : null))) {
			assertThat(fontNames(pdf)).containsExactly("Project-Pretendard-Regular");
			assertThat(new String(pdf.getPage(0).getContents().readAllBytes())).contains("2 Tr");
			assertThat(new String(pdf.getPage(1).getContents().readAllBytes())).doesNotContain("2 Tr");
		}
	}

	// 없는 글꼴, 깨진 파일, 담지 못하는 형식은 Pretendard로 그리고 변환은 실패하지 않는다
	@Test
	void unusableProjectFontsFallBackToPretendard() throws Exception {
		byte[] whole = projectFont("가나");
		byte[] broken = Arrays.copyOf(whole, whole.length / 2);
		// CFF 모양의 OTF는 PDFBox가 담지 못한다
		byte[] cff = whole.clone();
		System.arraycopy("OTTO".getBytes(StandardCharsets.US_ASCII), 0, cff, 0, 4);
		String directory = new String(cff, 0, 12 + 16 * ((cff[4] & 0xFF) << 8 | cff[5] & 0xFF), StandardCharsets.ISO_8859_1);
		int glyf = directory.indexOf("glyf");
		System.arraycopy("CFF ".getBytes(StandardCharsets.US_ASCII), 0, cff, glyf, 4);
		// 글리프 자료가 깨진 글꼴은 열리고 폭도 재지만 PDF에 줄여 담을 때 실패한다
		byte[] glyphs = whole.clone();
		ByteBuffer table = ByteBuffer.wrap(glyphs);
		Arrays.fill(glyphs, table.getInt(glyf + 8), table.getInt(glyf + 8) + table.getInt(glyf + 12), (byte) 0xFF);
		Map<String, byte[]> fonts = Map.of("ProjectFont-broken", broken, "ProjectFont-cff", cff, "ProjectFont-noise",
				new byte[] { 1, 2, 3 }, "ProjectFont-glyphs", glyphs);
		List<ObjectNode> elements = new ArrayList<>();
		int y = 0;
		for (String family : List.of("ProjectFont-broken", "ProjectFont-cff", "ProjectFont-noise", "ProjectFont-missing",
				"ProjectFont-glyphs")) {
			ObjectNode element = at(text("가나", 400, 400), 40, y += 80);
			((ObjectNode) element.get("style")).put("fontFamily", family);
			elements.add(element);
		}
		try (PDDocument pdf = open(export(presentation(slide(null, elements.toArray(ObjectNode[]::new))), fonts::get))) {
			assertThat(fontNames(pdf)).containsExactly("Pretendard-Regular");
			assertThat(count(squeezed(text(pdf, 1)), "가나")).isEqualTo(5);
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
