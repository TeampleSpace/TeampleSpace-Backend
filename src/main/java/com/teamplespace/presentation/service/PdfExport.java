package com.teamplespace.presentation.service;

import java.awt.Color;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.function.Function;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.cos.COSArray;
import org.apache.pdfbox.cos.COSBoolean;
import org.apache.pdfbox.cos.COSDictionary;
import org.apache.pdfbox.cos.COSFloat;
import org.apache.pdfbox.cos.COSName;
import org.apache.pdfbox.io.IOUtils;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.function.PDFunctionType2;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShadingType2;
import org.apache.pdfbox.util.Matrix;

import tools.jackson.databind.JsonNode;

// 발표 문서를 모양이 고정된 PDF로 만든다. 캔버스 1px을 0.75pt로 보고 문서 좌표에 직접 그린다
// 편집기 고도화 전 문서 형식(글상자, 사각형과 원, 이미지)을 그리고 그 밖의 요소 종류는 같은 자리에 자리 표시를 둔다. 모르는 속성은 무시한다
public final class PdfExport {

	private static final float PT_PER_PX = 0.75f;

	// 원과 둥근 모서리를 베지어 곡선으로 그릴 때 쓰는 값
	private static final float CURVE = 0.5522848f;

	// Pretendard의 hhea 높이를 글자 크기에 대한 비율로 옮겼다
	private static final float ASCENT = 1950 / 2048f;

	private static final float DESCENT = 494 / 2048f;

	// 400부터 900까지 100마다 한 파일이다
	private static final String[] WEIGHTS = { "Regular", "Medium", "SemiBold", "Bold", "ExtraBold", "Black" };

	// 풀어서 담는 PNG와 WebP의 픽셀 상한. 상한 근처 PNG 열 장이 든 가장 큰 문서가 힙 400MB에서 끝나고 한 장을 줄여 담는 데 0.3초쯤 걸린다
	static final long IMAGE_PIXELS_MAX = 40_000_000;

	// 한 번의 내보내기에서 풀어 담는 픽셀의 합 상한. 파일 크기 합으로는 푸는 시간이 묶이지 않아 따로 둔다
	static final long DECODED_PIXELS_MAX = 400_000_000;

	// ponytail: 풀어서 담는 이미지는 긴 변을 슬라이드 폭의 두 배로 줄여 읽는다. 인쇄 품질이 모자라면 올린다
	private static final int IMAGE_SIDE_MAX = 2560;

	static final String MISSING_IMAGE = "이미지를 불러오지 못했어요";

	static final String UNSUPPORTED = "아직 PDF로 내보내지 않는 요소예요";

	private static final Color PLACEHOLDER_FILL = new Color(0xF2F4F7);

	private static final Color PLACEHOLDER_LINE = new Color(0xC4CAD3);

	private static final Color PLACEHOLDER_TEXT = new Color(0x6B7280);

	private final PDDocument pdf;

	private final Function<UUID, byte[]> images;

	private final Font[] fonts = new Font[WEIGHTS.length];

	private final Map<UUID, Optional<PDImageXObject>> pictures = new HashMap<>();

	private long decoded;

	private PDPageContentStream out;

	private PdfExport(PDDocument pdf, Function<UUID, byte[]> images) {
		this.pdf = pdf;
		this.images = images;
	}

	// images는 파일 식별자로 원본 바이트를 돌려주고 없으면 null을 돌려준다
	// 모든 쪽을 다 그린 뒤에 output에 쓰기 시작하므로 그리다 실패하면 output은 비어 있다
	public static void write(JsonNode presentation, Function<UUID, byte[]> images, OutputStream output)
			throws IOException {
		// 큰 이미지가 힙에 쌓이지 않게 PDF 조각을 임시 파일에 둔다
		try (PDDocument pdf = new PDDocument(IOUtils.createTempFileOnlyStreamCache())) {
			new PdfExport(pdf, images).slides(presentation);
			pdf.save(output);
		}
	}

	private void slides(JsonNode presentation) throws IOException {
		float width = (float) presentation.get("canvas").get("width").asDouble();
		float height = (float) presentation.get("canvas").get("height").asDouble();
		PDRectangle size = new PDRectangle(width * PT_PER_PX, height * PT_PER_PX);
		JsonNode slides = presentation.get("slides");
		// 쪽이 없는 PDF는 열지 못하는 뷰어가 있어 빈 발표도 빈 쪽 하나로 만든다
		if (slides.isEmpty()) {
			pdf.addPage(new PDPage(size));
		}
		for (JsonNode slide : slides) {
			PDPage page = new PDPage(size);
			pdf.addPage(page);
			try (PDPageContentStream stream = new PDPageContentStream(pdf, page)) {
				out = stream;
				// 원점을 왼쪽 위로 옮기고 아래쪽을 양수로 두어 캔버스 좌표를 그대로 쓴다
				out.transform(new Matrix(PT_PER_PX, 0, 0, -PT_PER_PX, 0, height * PT_PER_PX));
				for (JsonNode element : slide.get("elements")) {
					if (!element.hasNonNull("deletedAt")) {
						element(element);
					}
				}
			}
		}
	}

	private void element(JsonNode element) throws IOException {
		JsonNode geometry = element.get("geometry");
		JsonNode content = element.get("content");
		float x = (float) geometry.get("x").asDouble();
		float y = (float) geometry.get("y").asDouble();
		float w = (float) geometry.get("width").asDouble();
		float h = (float) geometry.get("height").asDouble();
		out.saveGraphicsState();
		// 요소 가운데를 기준으로 시계 방향으로 돌린다
		out.transform(Matrix.getRotateInstance(Math.toRadians(geometry.get("rotation").asDouble()), x + w / 2, y + h / 2));
		out.transform(Matrix.getTranslateInstance(-(x + w / 2), -(y + h / 2)));
		switch (element.get("type").asString()) {
			case "text" -> textBox(x, y, w, content.get("text").asString(), TextStyle.of(element.get("style")));
			case "shape" -> {
				String kind = content.get("shape").asString();
				if (kind.equals("rect") || kind.equals("ellipse")) {
					shape(kind, element.get("style"), x, y, w, h);
				}
				else {
					placeholder(x, y, w, h, UNSUPPORTED);
				}
			}
			case "image" -> image(content, x, y, w, h);
			default -> placeholder(x, y, w, h, UNSUPPORTED);
		}
		out.restoreGraphicsState();
	}

	// 도형

	private void shape(String kind, JsonNode style, float x, float y, float w, float h) throws IOException {
		float width = (float) style.get("strokeWidth").asDouble();
		Color stroke = width > 0 ? color(style.get("stroke")) : null;
		Color fill = color(style.get("fill"));
		// 화면의 SVG처럼 상자 밖으로 나간 테두리 절반은 가린다
		out.addRect(x, y, w, h);
		out.clip();
		JsonNode gradient = style.get("gradient");
		if (gradient != null && !gradient.isNull()) {
			// 화면처럼 그라데이션이 있으면 채우기 색 대신 쓴다
			fill = null;
			out.saveGraphicsState();
			outline(kind, style, x, y, w, h);
			out.clip();
			out.shadingFill(shading(gradient, x, y, w, h));
			out.restoreGraphicsState();
		}
		if (fill == null && stroke == null) {
			return;
		}
		outline(kind, style, x, y, w, h);
		if (fill != null) {
			out.setNonStrokingColor(fill);
		}
		if (stroke != null) {
			out.setStrokingColor(stroke);
			out.setLineWidth(width);
		}
		if (fill != null && stroke != null) {
			out.fillAndStroke();
		}
		else if (fill != null) {
			out.fill();
		}
		else {
			out.stroke();
		}
	}

	private void outline(String kind, JsonNode style, float x, float y, float w, float h) throws IOException {
		if (kind.equals("ellipse")) {
			rounded(x, y, w, h, w / 2, h / 2);
			return;
		}
		float radius = Math.min(number(style, "cornerRadius", 0), Math.min(w / 2, h / 2));
		rounded(x, y, w, h, radius, radius);
	}

	// 모서리 반지름이 변의 절반이면 타원이 된다
	private void rounded(float x, float y, float w, float h, float rx, float ry) throws IOException {
		float right = x + w;
		float bottom = y + h;
		float cx = rx * CURVE;
		float cy = ry * CURVE;
		out.moveTo(x + rx, y);
		out.lineTo(right - rx, y);
		out.curveTo(right - rx + cx, y, right, y + ry - cy, right, y + ry);
		out.lineTo(right, bottom - ry);
		out.curveTo(right, bottom - ry + cy, right - rx + cx, bottom, right - rx, bottom);
		out.lineTo(x + rx, bottom);
		out.curveTo(x + rx - cx, bottom, x, bottom - ry + cy, x, bottom - ry);
		out.lineTo(x, y + ry);
		out.curveTo(x, y + ry - cy, x + rx - cx, y, x + rx, y);
		out.closePath();
	}

	// 화면 SlideRenderer의 gradientLine과 같은 선이다. CSS 각도라 0도는 위쪽이고 상자 네 꼭짓점이 양 끝 색 안에 든다
	private static PDShadingType2 shading(JsonNode gradient, float x, float y, float w, float h) {
		double radians = Math.toRadians(gradient.get("angle").asDouble());
		float dx = (float) Math.sin(radians);
		float dy = (float) -Math.cos(radians);
		float length = (w * Math.abs(dx) + h * Math.abs(dy)) / 2;
		float cx = x + w / 2;
		float cy = y + h / 2;
		COSDictionary function = new COSDictionary();
		function.setInt(COSName.FUNCTION_TYPE, 2);
		function.setItem(COSName.DOMAIN, floats(0, 1));
		function.setItem(COSName.C0, rgb(color(gradient.get("startColor"))));
		function.setItem(COSName.C1, rgb(color(gradient.get("endColor"))));
		function.setInt(COSName.N, 1);
		PDShadingType2 shading = new PDShadingType2(new COSDictionary());
		shading.setShadingType(PDShading.SHADING_TYPE2);
		shading.setColorSpace(PDDeviceRGB.INSTANCE);
		shading.setCoords(floats(cx - dx * length, cy - dy * length, cx + dx * length, cy + dy * length));
		shading.setFunction(new PDFunctionType2(function));
		COSArray extend = new COSArray();
		extend.add(COSBoolean.TRUE);
		extend.add(COSBoolean.TRUE);
		shading.setExtend(extend);
		return shading;
	}

	private static COSArray floats(float... values) {
		COSArray array = new COSArray();
		for (float value : values) {
			array.add(new COSFloat(value));
		}
		return array;
	}

	private static COSArray rgb(Color color) {
		return floats(color.getRed() / 255f, color.getGreen() / 255f, color.getBlue() / 255f);
	}

	// 이미지

	private void image(JsonNode content, float x, float y, float w, float h) throws IOException {
		PDImageXObject picture = picture(content.get("fileObjectId"));
		if (picture == null) {
			placeholder(x, y, w, h, MISSING_IMAGE);
			return;
		}
		JsonNode crop = content.get("crop");
		boolean cropped = crop != null && !crop.isNull();
		float cropX = cropped ? number(crop, "x", 0) : 0;
		float cropY = cropped ? number(crop, "y", 0) : 0;
		float fullWidth = w / (cropped ? number(crop, "width", 1) : 1);
		float fullHeight = h / (cropped ? number(crop, "height", 1) : 1);
		// 잘라 낸 영역이 상자를 채우도록 원본을 키워 옮기고 상자 밖은 가린다
		out.saveGraphicsState();
		out.addRect(x, y, w, h);
		out.clip();
		// 뒤집힌 좌표에서 이미지가 바로 서도록 위아래를 다시 뒤집어 그린다
		out.drawImage(picture, new Matrix(fullWidth, 0, 0, -fullHeight, x - cropX * fullWidth,
				y - cropY * fullHeight + fullHeight));
		out.restoreGraphicsState();
	}

	// 화면처럼 점선 상자 가운데에 안내 문구를 그린다
	private void placeholder(float x, float y, float w, float h, String text) throws IOException {
		out.saveGraphicsState();
		out.setNonStrokingColor(PLACEHOLDER_FILL);
		out.addRect(x, y, w, h);
		out.fill();
		out.setStrokingColor(PLACEHOLDER_LINE);
		out.setLineWidth(1);
		out.setLineDashPattern(new float[] { 4, 3 }, 0);
		out.addRect(x + 0.5f, y + 0.5f, w - 1, h - 1);
		out.stroke();
		out.restoreGraphicsState();
		TextStyle style = new TextStyle(14, 400, PLACEHOLDER_TEXT, "center", 1.4f);
		textBox(x, y + (h - style.lineHeight() * style.size()) / 2, w, text, style);
	}

	private PDImageXObject picture(JsonNode fileObjectId) {
		UUID id = UUID.fromString(fileObjectId.asString());
		return pictures.computeIfAbsent(id, key -> Optional.ofNullable(load(images.apply(key)))).orElse(null);
	}

	// 없거나 읽지 못하거나 너무 큰 파일은 null로 돌려 자리 표시로 그린다
	private PDImageXObject load(byte[] bytes) {
		if (bytes == null) {
			return null;
		}
		try {
			// JPEG는 풀지 않고 그대로 담는다
			if (bytes.length > 2 && (bytes[0] & 0xFF) == 0xFF && (bytes[1] & 0xFF) == 0xD8) {
				return JPEGFactory.createFromByteArray(pdf, bytes);
			}
			BufferedImage image = read(bytes);
			return image == null ? null : LosslessFactory.createFromImage(pdf, image);
		}
		catch (IOException | RuntimeException ex) {
			return null;
		}
	}

	// 가로와 세로를 먼저 읽어 상한을 넘으면 풀지 않는다. 움직이는 이미지는 첫 장면만 읽는다
	private BufferedImage read(byte[] bytes) throws IOException {
		try (ImageInputStream stream = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
			Iterator<ImageReader> readers = ImageIO.getImageReaders(stream);
			if (!readers.hasNext()) {
				return null;
			}
			ImageReader reader = readers.next();
			try {
				reader.setInput(stream);
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				long pixels = (long) width * height;
				if (pixels > IMAGE_PIXELS_MAX || decoded + pixels > DECODED_PIXELS_MAX) {
					return null;
				}
				decoded += pixels;
				int step = Math.max(1, Math.ceilDiv(Math.max(width, height), IMAGE_SIDE_MAX));
				ImageReadParam parameters = reader.getDefaultReadParam();
				parameters.setSourceSubsampling(step, step, 0, 0);
				return reader.read(0, parameters);
			}
			finally {
				reader.dispose();
			}
		}
	}

	// 글

	private record TextStyle(float size, int weight, Color color, String align, float lineHeight) {

		static TextStyle of(JsonNode style) {
			return new TextStyle((float) style.get("fontSize").asDouble(), style.get("fontWeight").asInt(),
					PdfExport.color(style.get("color")), style.get("align").asString(),
					(float) style.get("lineHeight").asDouble());
		}
	}

	private record Glyph(String text, float advance) {

		boolean space() {
			return text.equals(" ");
		}
	}

	private static final class Font {

		private final PDType0Font pdf;

		private final Map<Integer, Float> widths = new HashMap<>();

		Font(PDType0Font pdf) {
			this.pdf = pdf;
		}

		// 1000 단위 글자 폭. 글꼴에 없는 글자는 NaN이다
		float width(int codePoint) {
			Float width = widths.get(codePoint);
			if (width == null) {
				try {
					width = pdf.getStringWidth(Character.toString(codePoint));
				}
				catch (IllegalArgumentException | IOException ex) {
					width = Float.NaN;
				}
				widths.put(codePoint, width);
			}
			return width;
		}
	}

	// 글꼴을 고르는 유일한 자리. 지금은 글꼴 이름과 상관없이 Pretendard에서 가장 가까운 굵기를 쓴다
	private Font font(int weight) throws IOException {
		// 100에서 400은 Regular이고 그 위는 100마다 다음 파일이다
		int index = Math.clamp(weight / 100 - 4, 0, WEIGHTS.length - 1);
		if (fonts[index] == null) {
			try (InputStream in = PdfExport.class.getResourceAsStream("/fonts/Pretendard-" + WEIGHTS[index] + ".ttf")) {
				TrueTypeFont font = new TTFParser().parse(new RandomAccessReadBuffer(in));
				pdf.registerTrueTypeFontForClosing(font);
				// ponytail: 합자 표를 빼고 담는다. PDFBox가 글을 쓸 때마다 합자 규칙을 다시 만들어 30장에 1분이 걸렸다
				font.getTableMap().remove("GSUB");
				// 쓰인 글자만 PDF에 담는다
				fonts[index] = new Font(PDType0Font.load(pdf, font, true));
			}
		}
		return fonts[index];
	}

	// 글상자를 위에서부터 그린다. 글자로 넣어 선택과 검색이 된다
	private void textBox(float x, float y, float w, String text, TextStyle style) throws IOException {
		Font font = font(style.weight());
		float lineHeight = style.lineHeight() * style.size();
		// 줄 높이에서 글자 높이를 뺀 나머지를 위아래로 반씩 나눈다
		float baseline = (lineHeight - (ASCENT + DESCENT) * style.size()) / 2 + ASCENT * style.size();
		int row = 0;
		for (String paragraph : text.split("\n", -1)) {
			for (List<Glyph> line : wrap(glyphs(paragraph, font, style.size()), w)) {
				int end = line.size();
				while (end > 0 && line.get(end - 1).space()) {
					end--;
				}
				line = line.subList(0, end);
				float free = w - width(line);
				float left = x + switch (style.align()) {
					case "center" -> free / 2;
					case "right" -> free;
					default -> 0;
				};
				show(line, font, left, y + row++ * lineHeight + baseline, style);
			}
		}
	}

	// 글꼴에 없는 글자는 건너뛴다
	private static List<Glyph> glyphs(String text, Font font, float size) {
		List<Glyph> glyphs = new ArrayList<>();
		for (int i = 0; i < text.length();) {
			int codePoint = text.codePointAt(i);
			float width = font.width(codePoint);
			if (!Float.isNaN(width)) {
				glyphs.add(new Glyph(Character.toString(codePoint), width / 1000 * size));
			}
			i += Character.charCount(codePoint);
		}
		return glyphs;
	}

	// 띄어쓰기에서 줄을 바꾸고 한 줄보다 긴 낱말만 글자 단위로 나눈다. 화면의 keep-all과 overflow-wrap anywhere와 같은 규칙이다
	private static List<List<Glyph>> wrap(List<Glyph> glyphs, float max) {
		List<List<Glyph>> lines = new ArrayList<>();
		List<Glyph> line = new ArrayList<>();
		float used = 0;
		boolean words = false;
		for (int i = 0; i < glyphs.size();) {
			int start = i;
			while (i < glyphs.size() && glyphs.get(i).space()) {
				i++;
			}
			int word = i;
			while (i < glyphs.size() && !glyphs.get(i).space()) {
				i++;
			}
			float width = width(glyphs.subList(start, i));
			// 줄 끝 띄어쓰기는 넘쳐도 줄을 바꾸지 않고 바뀌는 자리의 띄어쓰기는 지운다
			if (words && word < i && used + width > max + 0.01f) {
				lines.add(line);
				line = new ArrayList<>();
				used = 0;
				start = word;
				width = width(glyphs.subList(start, i));
			}
			if (used + width <= max + 0.01f || word == i) {
				line.addAll(glyphs.subList(start, i));
				used += width;
			}
			else {
				for (Glyph glyph : glyphs.subList(start, i)) {
					if (!line.isEmpty() && used + glyph.advance() > max + 0.01f) {
						lines.add(line);
						line = new ArrayList<>();
						used = 0;
					}
					line.add(glyph);
					used += glyph.advance();
				}
			}
			words |= word < i;
		}
		lines.add(line);
		return lines;
	}

	private static float width(List<Glyph> glyphs) {
		float width = 0;
		for (Glyph glyph : glyphs) {
			width += glyph.advance();
		}
		return width;
	}

	private void show(List<Glyph> line, Font font, float x, float baseline, TextStyle style) throws IOException {
		if (line.isEmpty()) {
			return;
		}
		StringBuilder text = new StringBuilder();
		line.forEach(glyph -> text.append(glyph.text()));
		out.beginText();
		out.setFont(font.pdf, style.size());
		out.setNonStrokingColor(style.color());
		// 뒤집힌 좌표에서 글자가 바로 서도록 글자만 다시 뒤집는다
		out.setTextMatrix(new Matrix(1, 0, 0, -1, x, baseline));
		out.showText(text.toString());
		out.endText();
	}

	// 값 읽기

	private static Color color(JsonNode node) {
		return node == null || node.isNull() ? null : Color.decode(node.asString());
	}

	private static float number(JsonNode node, String field, float fallback) {
		return node.hasNonNull(field) ? (float) node.get(field).asDouble() : fallback;
	}

}
