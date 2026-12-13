package com.teamplespace.presentation.export;

import java.awt.Color;
import java.awt.geom.AffineTransform;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.FilterOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.text.DecimalFormat;
import java.text.DecimalFormatSymbols;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.function.DoubleUnaryOperator;
import java.util.function.Function;

import javax.imageio.ImageIO;
import javax.imageio.ImageReadParam;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.apache.fontbox.ttf.OTFParser;
import org.apache.fontbox.ttf.OpenTypeFont;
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
import org.apache.pdfbox.pdmodel.PDResources;
import org.apache.pdfbox.pdmodel.common.PDRectangle;
import org.apache.pdfbox.pdmodel.common.function.PDFunctionType2;
import org.apache.pdfbox.pdmodel.font.PDType0Font;
import org.apache.pdfbox.pdmodel.graphics.color.PDDeviceRGB;
import org.apache.pdfbox.pdmodel.graphics.image.JPEGFactory;
import org.apache.pdfbox.pdmodel.graphics.image.LosslessFactory;
import org.apache.pdfbox.pdmodel.graphics.image.PDImageXObject;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShading;
import org.apache.pdfbox.pdmodel.graphics.shading.PDShadingType2;
import org.apache.pdfbox.pdmodel.graphics.state.PDExtendedGraphicsState;
import org.apache.pdfbox.pdmodel.graphics.state.RenderingMode;
import org.apache.pdfbox.pdmodel.interactive.annotation.PDAppearanceStream;
import org.apache.pdfbox.util.Matrix;

import tools.jackson.databind.JsonNode;

// 발표 문서를 모양이 고정된 PDF로 만든다. 캔버스 1px을 0.75pt로 보고 문서 좌표에 직접 그린다
// 모르는 요소 종류는 같은 자리에 자리 표시를 두고 모르는 속성은 무시한다
final class PdfExport {

	private static final float PT_PER_PX = 0.75f;

	// 원과 둥근 모서리를 베지어 곡선으로 그릴 때 쓰는 값
	private static final float CURVE = 0.5522848f;

	// Pretendard의 hhea 높이와 밑줄, 취소선 위치를 글자 크기에 대한 비율로 옮겼다
	private static final float ASCENT = 1950 / 2048f;

	private static final float DESCENT = 494 / 2048f;

	private static final float UNDERLINE = 258 / 2048f;

	private static final float STRIKE = 652 / 2048f;

	private static final float RULE = 139 / 2048f;

	// 기울임 글꼴이 없어 글자를 14도쯤 기울여 근사한다
	private static final float ITALIC = 0.25f;

	// 400부터 900까지 100마다 한 파일이다
	private static final String[] WEIGHTS = { "Regular", "Medium", "SemiBold", "Bold", "ExtraBold", "Black" };

	// 풀어서 담는 PNG와 WebP의 픽셀 상한. 상한 근처 PNG 열 장이 든 가장 큰 문서가 힙 400MB에서 끝나고 한 장을 줄여 담는 데 길어야 0.7초쯤 걸린다
	static final long IMAGE_PIXELS_MAX = 40_000_000;

	// 한 번의 내보내기에서 풀어 담는 픽셀의 합 상한. 파일 크기 합으로는 푸는 시간이 묶이지 않아 따로 둔다
	static final long DECODED_PIXELS_MAX = 400_000_000;

	// ponytail: 풀어서 담는 이미지는 긴 변을 슬라이드 폭의 두 배로 줄여 읽는다. 인쇄 품질이 모자라면 올린다
	private static final int IMAGE_SIDE_MAX = 2560;

	private static final Color PLACEHOLDER_FILL = new Color(0xF2F4F7);

	private static final Color PLACEHOLDER_LINE = new Color(0xC4CAD3);

	private static final Color PLACEHOLDER_TEXT = new Color(0x6B7280);

	private final PDDocument pdf;

	private final Function<String, byte[]> images;

	private final Font[] fonts = new Font[WEIGHTS.length];

	private final Map<String, Optional<PDImageXObject>> pictures = new HashMap<>();

	private long decoded;

	private final Map<Float, PDExtendedGraphicsState> alphas = new HashMap<>();

	private final DecimalFormat numbers = new DecimalFormat("#,##0.##", DecimalFormatSymbols.getInstance(Locale.ROOT));

	private PDPageContentStream out;

	// 묶음 그림의 범위. 캔버스 좌표다
	private PDRectangle canvas;

	// 그림자 가림막을 그리는 동안에는 모든 색을 이 색(흰색)으로 칠한다
	private Color shadow;

	private final Function<String, byte[]> fontFiles;

	// Pretendard가 아닌 글꼴 이름마다 담은 글꼴. 받지 못했거나 담지 못하면 비어 있다
	private final Map<String, Optional<Font>> families = new HashMap<>();

	private PdfExport(PDDocument pdf, Function<String, byte[]> images, Function<String, byte[]> fontFiles) {
		this.pdf = pdf;
		this.images = images;
		this.fontFiles = fontFiles;
	}

	static void write(JsonNode presentation, Function<String, byte[]> images, OutputStream output)
			throws IOException {
		write(presentation, images, family -> null, output);
	}

	// images는 문서에 적힌 파일 식별자 문자열로 원본 바이트를 돌려주고 없으면 null을 돌려준다
	// fonts는 Pretendard가 아닌 글꼴 이름으로 글꼴 파일 바이트를 돌려주고 없으면 null을 돌려준다
	// 모든 쪽을 다 그린 뒤에 output에 쓰기 시작하므로 그리다 실패하면 output은 비어 있다
	static void write(JsonNode presentation, Function<String, byte[]> images, Function<String, byte[]> fonts,
			OutputStream output) throws IOException {
		// 받은 글꼴 파일을 담다가 실패하면 Pretendard만으로 다시 만든다
		if (!render(presentation, images, fonts, output)) {
			render(presentation, images, family -> null, output);
		}
	}

	// 받은 글꼴 때문에 실패하면 output에 쓰기 전에 false를 돌려준다
	private static boolean render(JsonNode presentation, Function<String, byte[]> images, Function<String, byte[]> fonts,
			OutputStream output) throws IOException {
		// 큰 이미지가 힙에 쌓이지 않게 PDF 조각을 임시 파일에 둔다
		try (PDDocument pdf = new PDDocument(IOUtils.createTempFileOnlyStreamCache())) {
			PdfExport export = new PdfExport(pdf, images, fonts);
			// PDFBox는 글꼴을 줄여 담은 뒤에 쓰기 시작해 글꼴 때문에 실패하면 output은 비어 있다
			Written written = new Written(output);
			try {
				export.slides(presentation);
				pdf.save(written);
			}
			catch (IOException | RuntimeException ex) {
				if (written.any || export.families.values().stream().noneMatch(Optional::isPresent)) {
					throw ex;
				}
				return false;
			}
			return true;
		}
	}

	private static final class Written extends FilterOutputStream {

		private boolean any;

		Written(OutputStream out) {
			super(out);
		}

		@Override
		public void write(int b) throws IOException {
			any = true;
			out.write(b);
		}

		@Override
		public void write(byte[] b, int off, int len) throws IOException {
			any = true;
			out.write(b, off, len);
		}
	}

	private void slides(JsonNode presentation) throws IOException {
		float width = (float) presentation.get("canvas").get("width").asDouble();
		float height = (float) presentation.get("canvas").get("height").asDouble();
		canvas = new PDRectangle(width, height);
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
				background(slide.get("background"), width, height);
				for (JsonNode element : slide.get("elements")) {
					if (!element.hasNonNull("deletedAt")) {
						element(element);
					}
				}
			}
		}
	}

	private void background(JsonNode background, float width, float height) throws IOException {
		if (background == null || background.isNull()) {
			return;
		}
		switch (background.get("type").asString()) {
			case "color" -> {
				out.setNonStrokingColor(color(background.get("color")));
				out.addRect(0, 0, width, height);
				out.fill();
			}
			case "gradient" -> {
				out.saveGraphicsState();
				out.addRect(0, 0, width, height);
				out.clip();
				out.shadingFill(shading(background, 0, 0, width, height));
				out.restoreGraphicsState();
			}
			case "image" -> {
				PDImageXObject picture = picture(background.get("fileObjectId"));
				if (picture == null) {
					return;
				}
				boolean contain = string(background, "fit", "cover").equals("contain");
				float scaleX = width / picture.getWidth();
				float scaleY = height / picture.getHeight();
				float scale = contain ? Math.min(scaleX, scaleY) : Math.max(scaleX, scaleY);
				float drawnWidth = picture.getWidth() * scale;
				float drawnHeight = picture.getHeight() * scale;
				out.saveGraphicsState();
				out.addRect(0, 0, width, height);
				out.clip();
				place(picture, (width - drawnWidth) / 2, (height - drawnHeight) / 2, drawnWidth, drawnHeight);
				out.restoreGraphicsState();
			}
			default -> {
			}
		}
	}

	// 화면처럼 투명도는 그림자까지 묶은 요소 전체에, 그림자 투명도는 그림자 모양 전체에 한 겹으로 건다
	private void element(JsonNode element) throws IOException {
		JsonNode style = element.get("style");
		JsonNode drop = style.get("shadow");
		group(number(style, "opacity", 1), () -> {
			if (drop != null && !drop.isNull()) {
				// 번짐은 그리지 않고 같은 모양을 옮겨 그림자 색으로 칠한다
				shadow(color(drop.get("color")), (float) drop.get("opacity").asDouble(), () -> draw(element, Color.WHITE,
						(float) drop.get("offsetX").asDouble(), (float) drop.get("offsetY").asDouble()));
			}
			draw(element, null, 0, 0);
		});
	}

	// 모양을 흰색으로 그린 가림막 사이로 그림자 색을 한 겹 칠한다. 가림막 안의 글은 복사와 검색에 잡히지 않는다
	private void shadow(Color color, float alpha, Drawing shape) throws IOException {
		PDAppearanceStream mask = form(shape);
		mask.getCOSObject().getCOSDictionary(COSName.GROUP).setItem(COSName.CS, COSName.DEVICERGB);
		COSDictionary softMask = new COSDictionary();
		softMask.setItem(COSName.TYPE, COSName.MASK);
		softMask.setItem(COSName.S, COSName.LUMINOSITY);
		softMask.setItem(COSName.G, mask);
		PDExtendedGraphicsState state = new PDExtendedGraphicsState();
		state.getCOSObject().setItem(COSName.SMASK, softMask);
		state.setNonStrokingAlphaConstant(alpha);
		out.saveGraphicsState();
		out.setGraphicsStateParameters(state);
		out.setNonStrokingColor(color);
		out.addRect(canvas.getLowerLeftX(), canvas.getLowerLeftY(), canvas.getWidth(), canvas.getHeight());
		out.fill();
		out.restoreGraphicsState();
	}

	private interface Drawing {

		void run() throws IOException;

	}

	// alpha가 1보다 작으면 묶음 그림에 따로 그린 뒤 한 번에 비치게 얹는다. 겹친 곳이 더 진해지지 않는다
	private void group(float alpha, Drawing drawing) throws IOException {
		if (alpha >= 1) {
			drawing.run();
			return;
		}
		PDAppearanceStream form = form(drawing);
		out.saveGraphicsState();
		out.setGraphicsStateParameters(alpha(alpha));
		out.drawForm(form);
		out.restoreGraphicsState();
	}

	// 캔버스 좌표의 묶음 그림을 만든다
	private PDAppearanceStream form(Drawing drawing) throws IOException {
		PDAppearanceStream form = new PDAppearanceStream(pdf);
		form.setResources(new PDResources());
		form.setBBox(canvas);
		COSDictionary group = new COSDictionary();
		group.setItem(COSName.S, COSName.TRANSPARENCY);
		form.getCOSObject().setItem(COSName.GROUP, group);
		PDPageContentStream page = out;
		try (PDPageContentStream inner = new PDPageContentStream(pdf, form,
				form.getStream().createOutputStream(COSName.FLATE_DECODE))) {
			out = inner;
			drawing.run();
		}
		finally {
			out = page;
		}
		return form;
	}

	private void draw(JsonNode element, Color tint, float dx, float dy) throws IOException {
		JsonNode geometry = element.get("geometry");
		JsonNode content = element.get("content");
		JsonNode style = element.get("style");
		float x = (float) geometry.get("x").asDouble();
		float y = (float) geometry.get("y").asDouble();
		float w = (float) geometry.get("width").asDouble();
		float h = (float) geometry.get("height").asDouble();
		// 요소 가운데를 기준으로 뒤집고 돌린다. 그림자 거리는 슬라이드 기준이고 글상자는 뒤집지 않는다
		AffineTransform transform = AffineTransform.getTranslateInstance(x + w / 2 + dx, y + h / 2 + dy);
		transform.rotate(Math.toRadians(geometry.get("rotation").asDouble()));
		boolean text = element.get("type").asString().equals("text");
		transform.scale(!text && flag(style, "flipX", false) ? -1 : 1, !text && flag(style, "flipY", false) ? -1 : 1);
		transform.translate(-(x + w / 2), -(y + h / 2));
		out.saveGraphicsState();
		out.transform(new Matrix(transform));
		shadow = tint;
		switch (element.get("type").asString()) {
			case "text" -> textBox(x, y, w, h, content.get("text").asString(), content.get("ranges"), TextStyle.of(style));
			case "shape" -> shape(content, style, x, y, w, h);
			case "image" -> image(content, x, y, w, h);
			case "table" -> table(content, style, x, y, w, h);
			case "chart" -> chart(content, style, x, y, w, h);
			default -> placeholder(x, y, w, h, PptxExport.NOT_SUPPORTED);
		}
		shadow = null;
		out.restoreGraphicsState();
	}

	private PDExtendedGraphicsState alpha(float opacity) {
		return alphas.computeIfAbsent(opacity, value -> {
			PDExtendedGraphicsState state = new PDExtendedGraphicsState();
			state.setStrokingAlphaConstant(value);
			state.setNonStrokingAlphaConstant(value);
			return state;
		});
	}

	private Color paint(Color color) {
		return color == null || shadow == null ? color : shadow;
	}

	// 도형

	private void shape(JsonNode content, JsonNode style, float x, float y, float w, float h) throws IOException {
		String kind = content.get("shape").asString();
		float width = (float) style.get("strokeWidth").asDouble();
		Color stroke = width > 0 ? paint(color(style.get("stroke"))) : null;
		if (kind.equals("line")) {
			line(style, stroke, width, x, y + h / 2, x + w);
			return;
		}
		Color fill = paint(color(style.get("fill")));
		// 테두리는 굵기 전체가 상자 안쪽에 보이게 외곽선을 굵기 절반만큼 들인다. 짧은 변의 절반보다 굵지 않다
		float line = stroke == null ? 0 : Math.min(width, Math.min(w, h) / 2);
		JsonNode gradient = style.get("gradient");
		if (gradient != null && !gradient.isNull()) {
			fill = shadow;
			if (shadow == null) {
				out.saveGraphicsState();
				outline(kind, content, style, x, y, w, h, line);
				out.clip();
				// 그라디언트 기준은 들이기 전 상자다
				out.shadingFill(shading(gradient, x, y, w, h));
				out.restoreGraphicsState();
			}
		}
		if (fill == null && stroke == null) {
			return;
		}
		outline(kind, content, style, x, y, w, h, line);
		if (fill != null) {
			out.setNonStrokingColor(fill);
		}
		if (stroke != null) {
			out.setStrokingColor(stroke);
			out.setLineWidth(line);
			out.setMiterLimit(4);
			dash(style, line);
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

	// 외곽선은 상자를 네 변에서 line의 절반만큼 들인 상자에 맞춘다. cornerRadius는 바깥 가장자리의 반경이다
	private void outline(String kind, JsonNode content, JsonNode style, float x, float y, float w, float h, float line)
			throws IOException {
		float radius = number(style, "cornerRadius", 0);
		float ix = x + line / 2;
		float iy = y + line / 2;
		float iw = w - line;
		float ih = h - line;
		switch (kind) {
			case "ellipse" -> rounded(ix, iy, iw, ih, iw / 2, ih / 2, 0);
			case "triangle" -> polygon(ix, iy, iw, ih, new double[] { 0.5, 0, 1, 1, 0, 1 });
			case "star" -> polygon(ix, iy, iw, ih, around((int) number(content, "points", 5), number(content, "innerRatio", 0.5f)));
			case "polygon" -> polygon(ix, iy, iw, ih, around((int) number(content, "sides", 6), 1));
			case "bubble" -> {
				// 몸통이 위 80%, 꼬리가 아래 20%다. 외곽선 반경은 들인 상자 너비의 1/6과 들인 몸통 높이의 절반까지다
				float r = Math.min(Math.max(0, radius - line / 2), Math.min(iw / 6, ih * 0.4f));
				rounded(ix, iy, iw, ih, r, r, ih * 0.2f);
			}
			default -> {
				float r = Math.max(0, Math.min(radius, Math.min(w, h) / 2) - line / 2);
				rounded(ix, iy, iw, ih, r, r, 0);
			}
		}
	}

	// 모서리 반지름이 변의 절반이면 타원이 된다. tail이 있으면 아래 왼쪽에 말풍선 꼬리를 붙인다
	private void rounded(float x, float y, float w, float h, float rx, float ry, float tail) throws IOException {
		float right = x + w;
		float bottom = y + h - tail;
		float cx = rx * CURVE;
		float cy = ry * CURVE;
		out.moveTo(x + rx, y);
		out.lineTo(right - rx, y);
		out.curveTo(right - rx + cx, y, right, y + ry - cy, right, y + ry);
		out.lineTo(right, bottom - ry);
		out.curveTo(right, bottom - ry + cy, right - rx + cx, bottom, right - rx, bottom);
		if (tail > 0) {
			// 꼬리 밑변은 너비의 1/6에서 5/12 사이이고 꼬리 끝은 밑변 왼쪽 끝의 바로 아래다
			float start = x + w / 6;
			out.lineTo(x + w * 5 / 12, bottom);
			out.lineTo(start, y + h);
			out.lineTo(start, bottom);
		}
		out.lineTo(x + rx, bottom);
		out.curveTo(x + rx - cx, bottom, x, bottom - ry + cy, x, bottom - ry);
		out.lineTo(x, y + ry);
		out.curveTo(x, y + ry - cy, x + rx - cx, y, x + rx, y);
		out.closePath();
	}

	// 0과 1 사이 비율로 적은 꼭짓점을 상자에 옮긴다
	private void polygon(float x, float y, float w, float h, double[] points) throws IOException {
		out.moveTo(x + (float) points[0] * w, y + (float) points[1] * h);
		for (int i = 2; i < points.length; i += 2) {
			out.lineTo(x + (float) points[i] * w, y + (float) points[i + 1] * h);
		}
		out.closePath();
	}

	// 첫 꼭짓점이 위인 정다각형이나 별을 만들고 상자에 꽉 차게 늘인다. inner가 1보다 작으면 별이다
	private static double[] around(int count, float inner) {
		int corners = inner < 1 ? count * 2 : count;
		double[] points = new double[corners * 2];
		for (int i = 0; i < corners; i++) {
			double angle = -Math.PI / 2 + i * 2 * Math.PI / corners;
			double radius = i % 2 == 1 && inner < 1 ? inner : 1;
			points[i * 2] = radius * Math.cos(angle);
			points[i * 2 + 1] = radius * Math.sin(angle);
		}
		for (int axis = 0; axis < 2; axis++) {
			double min = Double.MAX_VALUE;
			double max = -Double.MAX_VALUE;
			for (int i = axis; i < points.length; i += 2) {
				min = Math.min(min, points[i]);
				max = Math.max(max, points[i]);
			}
			for (int i = axis; i < points.length; i += 2) {
				points[i] = (points[i] - min) / (max - min);
			}
		}
		return points;
	}

	// 선은 상자 왼쪽 가운데에서 오른쪽 가운데로 굵기 그대로 긋는다. 화살촉은 굵기의 3배이고 선 길이의 절반까지다
	private void line(JsonNode style, Color stroke, float width, float from, float y, float to) throws IOException {
		if (stroke == null) {
			return;
		}
		float head = Math.min(Math.max(width, 2) * 3, (to - from) / 2);
		boolean start = string(style, "lineStart", "none").equals("arrow");
		boolean end = string(style, "lineEnd", "none").equals("arrow");
		// 몸통은 화살촉 밑변에서 끝난다
		float bodyFrom = start ? from + head : from;
		float bodyTo = end ? to - head : to;
		if (bodyTo > bodyFrom) {
			out.setStrokingColor(stroke);
			out.setLineWidth(width);
			dash(style, width);
			out.moveTo(bodyFrom, y);
			out.lineTo(bodyTo, y);
			out.stroke();
		}
		out.setNonStrokingColor(stroke);
		if (start) {
			arrow(from, y, head);
		}
		if (end) {
			arrow(to, y, -head);
		}
	}

	private void arrow(float tip, float y, float head) throws IOException {
		out.moveTo(tip, y);
		out.lineTo(tip + head, y - Math.abs(head) / 2);
		out.lineTo(tip + head, y + Math.abs(head) / 2);
		out.closePath();
		out.fill();
	}

	// 선 끝은 butt다. dash는 선 4w와 틈 3w, dot은 선 1w와 틈 1w다
	private void dash(JsonNode style, float width) throws IOException {
		out.setLineCapStyle(0);
		switch (string(style, "strokeDash", "solid")) {
			case "dash" -> out.setLineDashPattern(new float[] { width * 4, width * 3 }, 0);
			case "dot" -> out.setLineDashPattern(new float[] { width, width }, 0);
			default -> {
			}
		}
	}

	// 화면의 CSS linear-gradient와 같은 각도로 상자 네 꼭짓점을 덮는 선을 구한다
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
		if (shadow != null) {
			out.setNonStrokingColor(shadow);
			out.addRect(x, y, w, h);
			out.fill();
			return;
		}
		PDImageXObject picture = picture(content.get("fileObjectId"));
		if (picture == null) {
			placeholder(x, y, w, h, PptxExport.IMAGE_FAILED);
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
		place(picture, x - cropX * fullWidth, y - cropY * fullHeight, fullWidth, fullHeight);
		out.restoreGraphicsState();
	}

	// 뒤집힌 좌표에서 이미지가 바로 서도록 위아래를 다시 뒤집어 그린다
	private void place(PDImageXObject picture, float x, float y, float w, float h) throws IOException {
		out.drawImage(picture, new Matrix(w, 0, 0, -h, x, y + h));
	}

	// 화면처럼 점선 상자에 안내 문구를 그린다. 자리 표시는 요소 대신이라 그림자를 그리지 않는다
	private void placeholder(float x, float y, float w, float h, String text) throws IOException {
		if (shadow != null) {
			return;
		}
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
		textBox(x, y, w, h, text, null, label("Pretendard", 14, 400, PLACEHOLDER_TEXT, "center"));
	}

	private PDImageXObject picture(JsonNode fileObjectId) {
		return pictures.computeIfAbsent(fileObjectId.asString(), key -> Optional.ofNullable(load(images.apply(key)))).orElse(null);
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

	// 표. 규칙은 프론트 화면과 같다

	private void table(JsonNode content, JsonNode style, float x, float y, float w, float h) throws IOException {
		JsonNode cells = content.get("cells");
		float[] columns = edges(content.get("columnWidths"), cells.get(0).size(), x, w);
		float[] rows = edges(content.get("rowHeights"), cells.size(), y, h);
		boolean header = flag(content, "headerRow", false);
		float size = (float) style.get("fontSize").asDouble();
		// 넘친 글은 표 상자에서 잘라 낸다
		out.addRect(x, y, w, h);
		out.clip();
		for (int r = 0; r < cells.size(); r++) {
			boolean head = header && r == 0;
			for (int c = 0; c < cells.get(r).size(); c++) {
				JsonNode cell = cells.get(r).get(c);
				Color fill = cell.has("fill") ? color(cell.get("fill"))
						: head && style.hasNonNull("headerFill") ? color(style.get("headerFill")) : color(style.get("fill"));
				Color ink = cell.hasNonNull("color") ? color(cell.get("color"))
						: head && style.hasNonNull("headerColor") ? color(style.get("headerColor")) : color(style.get("color"));
				float left = columns[c];
				float top = rows[r];
				float width = columns[c + 1] - left;
				float height = rows[r + 1] - top;
				out.saveGraphicsState();
				if (paint(fill) != null) {
					out.setNonStrokingColor(paint(fill));
					out.addRect(left, top, width, height);
					out.fill();
				}
				// 넘친 글은 안쪽 여백 자리까지 보이고 칸 경계에서 잘린다
				out.addRect(left, top, width, height);
				out.clip();
				TextStyle text = new TextStyle(style.get("fontFamily").asString(), size, flag(cell, "bold", head) ? 700 : 400, ink,
						string(cell, "align", string(style, "align", "left")), number(style, "lineHeight", 1.4f), false, false,
						false, "none", string(style, "verticalAlign", "middle"), 0);
				// 안쪽 여백은 좌우 12, 상하 8이다
				textBox(left + 12, top + 8, width - 24, height - 16, cell.get("text").asString(), null, text, true);
				out.restoreGraphicsState();
			}
		}
		Color border = paint(color(style.get("borderColor")));
		float borderWidth = number(style, "borderWidth", 0);
		if (border != null && borderWidth > 0) {
			out.setStrokingColor(border);
			out.setLineWidth(borderWidth);
			for (int i = 1; i < columns.length - 1; i++) {
				out.moveTo(columns[i], y);
				out.lineTo(columns[i], y + h);
			}
			for (int i = 1; i < rows.length - 1; i++) {
				out.moveTo(x, rows[i]);
				out.lineTo(x + w, rows[i]);
			}
			// 바깥 네 변은 굵기 전체가 상자 안쪽에 보이게 굵기 절반만큼 들인다
			out.addRect(x + borderWidth / 2, y + borderWidth / 2, w - borderWidth, h - borderWidth);
			out.stroke();
		}
	}

	// 상대 비율을 쌓아 칸 경계 좌표로 바꾼다. 없으면 균등이다
	private static float[] edges(JsonNode ratios, int count, float start, float length) {
		boolean given = ratios != null && ratios.isArray() && ratios.size() == count;
		double total = 0;
		for (int i = 0; i < count; i++) {
			total += given ? ratios.get(i).asDouble() : 1;
		}
		float[] edges = new float[count + 1];
		double sum = 0;
		edges[0] = start;
		for (int i = 0; i < count; i++) {
			sum += given ? ratios.get(i).asDouble() : 1;
			edges[i + 1] = start + (float) (sum / total * length);
		}
		return edges;
	}

	// 차트. 규칙은 프론트 화면과 같다. 차트 안에서는 자르지 않고 요소 상자에서만 자른다

	private void chart(JsonNode content, JsonNode style, float x, float y, float w, float h) throws IOException {
		float size = (float) style.get("fontSize").asDouble();
		Color ink = color(style.get("color"));
		JsonNode palette = style.get("palette");
		JsonNode series = content.get("series");
		String kind = content.get("kind").asString();
		boolean values = flag(style, "showValues", false);
		String family = style.get("fontFamily").asString();
		TextStyle text = label(family, size, 400, ink, "left");
		out.addRect(x, y, w, h);
		out.clip();
		// 바깥 여백은 16이다
		float left = x + 16;
		float width = w - 32;
		float top = y + 16;
		float bottom = y + h - 16;
		String title = string(content, "title", "");
		if (!title.isEmpty()) {
			TextStyle heading = label(family, size * 1.25f, 600, ink, "left");
			textBox(left, top, width, heading.size() * 1.4f, fit(title, width, heading), null, heading);
			top += heading.size() * 1.4f + 8;
		}
		boolean pie = kind.equals("pie");
		if (flag(style, "showLegend", true)) {
			bottom = legend(pie ? content.get("categories") : series, pie, palette, left, width, bottom, text);
		}
		if (pie) {
			pie(series.get(0).get("values"), palette, left, top, width, bottom - top, text, values);
		}
		else {
			axes(kind.equals("line"), content.get("categories"), series, palette, left, top, width, bottom - top, text,
					values);
		}
	}

	// 이름이 빈 항목은 빼고 아래에 가운데 맞춘 줄로 두 줄까지 놓는다. 색은 빼기 전의 순서로 정한다. 남은 그림 영역의 아랫변을 돌려준다
	private float legend(JsonNode items, boolean pie, JsonNode palette, float x, float w, float bottom, TextStyle text)
			throws IOException {
		float swatch = text.size() * 0.7f;
		float rowHeight = text.size() * 1.6f;
		float[] widths = new float[items.size()];
		List<List<Integer>> rows = new ArrayList<>();
		List<Float> rowWidths = new ArrayList<>();
		for (int i = 0; i < items.size(); i++) {
			String name = pie ? items.get(i).asString() : items.get(i).get("name").asString();
			if (name.isEmpty()) {
				continue;
			}
			widths[i] = swatch + 6 + width(glyphs(name, 0, null, text));
			if (!rows.isEmpty() && rowWidths.getLast() + 16 + widths[i] <= w) {
				rowWidths.set(rowWidths.size() - 1, rowWidths.getLast() + 16 + widths[i]);
			}
			else if (rows.size() < 2) {
				rows.add(new ArrayList<>());
				rowWidths.add(widths[i]);
			}
			else {
				break;
			}
			rows.getLast().add(i);
		}
		if (rows.isEmpty()) {
			return bottom;
		}
		float top = bottom - rows.size() * rowHeight;
		for (int r = 0; r < rows.size(); r++) {
			float left = x + (w - rowWidths.get(r)) / 2;
			float rowTop = top + r * rowHeight;
			for (int i : rows.get(r)) {
				String name = pie ? items.get(i).asString() : items.get(i).get("name").asString();
				out.setNonStrokingColor(paint(color(palette.get(i % palette.size()))));
				out.addRect(left, rowTop + (rowHeight - swatch) / 2, swatch, swatch);
				out.fill();
				textBox(left + swatch + 6, rowTop, widths[i] - swatch - 6 + 1, rowHeight, name, null, text);
				left += widths[i] + 16;
			}
		}
		return top - 8;
	}

	private void axes(boolean line, JsonNode categories, JsonNode series, JsonNode palette, float x, float y, float w,
			float h, TextStyle text, boolean values) throws IOException {
		float size = text.size();
		Color ink = text.color();
		double min = 0;
		double max = 0;
		for (JsonNode item : series) {
			for (JsonNode value : item.get("values")) {
				min = Math.min(min, value.asDouble());
				max = Math.max(max, value.asDouble());
			}
		}
		boolean negative = min < 0;
		if (min == max) {
			max = 1;
		}
		double step = step(max - min);
		// 나눗셈의 작은 오차로 눈금이 한 칸 더 생기지 않게 한다
		long first = (long) Math.floor(min / step + 1e-9);
		long last = Math.max(first + 1, (long) Math.ceil(max / step - 1e-9));
		double low = first * step;
		double high = last * step;
		int decimals = Math.max(0, (int) -Math.floor(Math.log10(step) + 1e-9));
		DecimalFormat format = new DecimalFormat(decimals == 0 ? "#,##0" : "#,##0." + "0".repeat(decimals),
				DecimalFormatSymbols.getInstance(Locale.ROOT));
		TextStyle tickText = text.aligned("right");
		float labels = 0;
		for (long k = first; k <= last; k++) {
			labels = Math.max(labels, width(glyphs(format.format(k * step), 0, null, tickText)));
		}
		// 눈금 글자, 항목 이름, 값 글자 자리를 뺀 곳이 그래프 영역이다
		float valueSpace = values ? size * 1.2f + (line ? 6 : 4) : 0;
		float left = x + labels + 8;
		float right = x + w;
		float top = y + valueSpace;
		float names = y + h - size * 1.6f;
		float bottom = names - (values && !line && negative ? valueSpace : 0);
		DoubleUnaryOperator at = value -> bottom - (value - low) / (high - low) * (bottom - top);
		float zero = (float) at.applyAsDouble(0);
		out.saveGraphicsState();
		out.setStrokingColor(paint(ink));
		out.setLineWidth(1);
		out.setGraphicsStateParameters(alpha(0.15f));
		for (long k = first; k <= last; k++) {
			if (k != 0) {
				float tick = (float) at.applyAsDouble(k * step);
				out.moveTo(left, tick);
				out.lineTo(right, tick);
			}
		}
		out.stroke();
		out.setGraphicsStateParameters(alpha(0.4f));
		out.moveTo(left, zero);
		out.lineTo(right, zero);
		out.stroke();
		out.restoreGraphicsState();
		for (long k = first; k <= last; k++) {
			float tick = (float) at.applyAsDouble(k * step);
			textBox(x, tick - size, labels, size * 2, format.format(k * step), null, tickText);
		}
		float slot = (right - left) / categories.size();
		TextStyle centered = text.aligned("center");
		for (int i = 0; i < categories.size(); i++) {
			textBox(left + i * slot, names, slot, size * 1.6f, fit(categories.get(i).asString(), slot, centered), null,
					centered);
		}
		// 막대는 칸 가운데 70%를 계열 수로 나눈다
		float bar = slot * 0.7f / series.size();
		for (int s = 0; s < series.size(); s++) {
			JsonNode list = series.get(s).get("values");
			Color color = paint(color(palette.get(s % palette.size())));
			out.setNonStrokingColor(color);
			out.setStrokingColor(color);
			out.setLineWidth(2);
			for (int i = 0; i < list.size(); i++) {
				float point = (float) at.applyAsDouble(list.get(i).asDouble());
				if (!line) {
					out.addRect(left + i * slot + slot * 0.15f + s * bar, Math.min(point, zero), bar, Math.abs(point - zero));
				}
				else if (i == 0) {
					out.moveTo(left + slot / 2, point);
				}
				else {
					out.lineTo(left + (i + 0.5f) * slot, point);
				}
			}
			if (line) {
				out.stroke();
				for (int i = 0; i < list.size(); i++) {
					float point = (float) at.applyAsDouble(list.get(i).asDouble());
					rounded(left + (i + 0.5f) * slot - 3, point - 3, 6, 6, 3, 3, 0);
					out.fill();
				}
			}
			else {
				out.fill();
			}
			for (int i = 0; values && i < list.size(); i++) {
				double value = list.get(i).asDouble();
				float point = (float) at.applyAsDouble(value);
				float center = line ? left + (i + 0.5f) * slot : left + i * slot + slot * 0.15f + (s + 0.5f) * bar;
				// 막대 끝에서 4, 점 위 6 떨어진 바깥쪽에 적는다. 음수 막대만 아래에 적는다
				float gap = line ? 6 : 4;
				float labelTop = !line && value < 0 ? point + gap : point - gap - size * 1.2f;
				centered(numbers.format(value), center, labelTop, size * 1.2f, centered);
			}
		}
	}

	// 눈금 간격을 1, 2, 5에 10의 거듭제곱을 곱한 값에서 네 칸 남짓이 되게 고른다
	private static double step(double range) {
		// 극소값에서 간격이 0이 되지 않게 눈금은 0.000001보다 촘촘하지 않다
		double raw = Math.max(range / 4, 1e-6);
		double magnitude = Math.pow(10, Math.floor(Math.log10(raw)));
		double unit = raw / magnitude;
		return (unit <= 1 ? 1 : unit <= 2 ? 2 : unit <= 5 ? 5 : 10) * magnitude;
	}

	// 첫 계열만 12시에서 시계 방향으로 그린다. 합이 0이면 테두리만 그린다
	private void pie(JsonNode list, JsonNode palette, float x, float y, float w, float h, TextStyle text, boolean values)
			throws IOException {
		float size = text.size();
		Color ink = text.color();
		float radius = Math.max(1, Math.min(w, h) / 2);
		float cx = x + w / 2;
		float cy = y + h / 2;
		double total = 0;
		for (JsonNode value : list) {
			total += Math.max(0, value.asDouble());
		}
		if (total <= 0) {
			out.saveGraphicsState();
			out.setStrokingColor(paint(ink));
			out.setGraphicsStateParameters(alpha(0.15f));
			out.setLineWidth(1);
			rounded(cx - radius, cy - radius, radius * 2, radius * 2, radius, radius, 0);
			out.stroke();
			out.restoreGraphicsState();
			return;
		}
		double angle = -Math.PI / 2;
		TextStyle center = text.aligned("center");
		for (int i = 0; i < list.size(); i++) {
			double share = Math.max(0, list.get(i).asDouble()) / total;
			if (share <= 0) {
				continue;
			}
			double sweep = share * 2 * Math.PI;
			out.setNonStrokingColor(paint(color(palette.get(i % palette.size()))));
			out.moveTo(cx, cy);
			out.lineTo(cx + radius * (float) Math.cos(angle), cy + radius * (float) Math.sin(angle));
			arc(cx, cy, radius, angle, angle + sweep);
			out.closePath();
			out.fill();
			// 원의 5%보다 작은 조각은 퍼센트를 적지 않는다
			if (values && share >= 0.05) {
				double middle = angle + sweep / 2;
				centered(Math.round(share * 100) + "%", cx + radius * 0.65f * (float) Math.cos(middle),
						cy + radius * 0.65f * (float) Math.sin(middle) - size * 0.6f, size * 1.2f, center);
			}
			angle += sweep;
		}
	}

	// 지금 점에서 이어 원호를 90도 이하 베지어 곡선으로 나눠 그린다
	private void arc(float cx, float cy, float r, double from, double to) throws IOException {
		int parts = Math.max(1, (int) Math.ceil((to - from) / (Math.PI / 2) - 1e-9));
		double step = (to - from) / parts;
		double k = 4.0 / 3 * Math.tan(step / 4);
		for (int i = 0; i < parts; i++) {
			double a = from + i * step;
			double b = a + step;
			out.curveTo(cx + r * (float) (Math.cos(a) - k * Math.sin(a)), cy + r * (float) (Math.sin(a) + k * Math.cos(a)),
					cx + r * (float) (Math.cos(b) + k * Math.sin(b)), cy + r * (float) (Math.sin(b) - k * Math.cos(b)),
					cx + r * (float) Math.cos(b), cy + r * (float) Math.sin(b));
		}
	}

	// 한 줄 글을 cx 가운데에 놓는다. 넘쳐도 줄을 바꾸거나 자르지 않는다
	private void centered(String value, float cx, float top, float height, TextStyle style) throws IOException {
		float width = width(glyphs(value, 0, null, style)) + 1;
		textBox(cx - width / 2, top, width, height, value, null, style);
	}

	// 한 줄에 넘치면 말줄임한다
	private String fit(String value, float max, TextStyle style) throws IOException {
		List<Glyph> glyphs = glyphs(value, 0, null, style);
		if (width(glyphs) <= max) {
			return value;
		}
		float room = max - width(glyphs("…", 0, null, style));
		StringBuilder kept = new StringBuilder();
		float used = 0;
		for (Glyph glyph : glyphs) {
			if (used + glyph.advance() > room) {
				break;
			}
			kept.append(glyph.text());
			used += glyph.advance();
		}
		return kept + "…";
	}

	// 글

	private record TextStyle(String family, float size, int weight, Color color, String align, float lineHeight,
			boolean italic, boolean underline, boolean strike, String list, String verticalAlign, float spacing) {

		static TextStyle of(JsonNode style) {
			float size = (float) style.get("fontSize").asDouble();
			return new TextStyle(style.get("fontFamily").asString(), size, style.get("fontWeight").asInt(),
					PdfExport.color(style.get("color")),
					style.get("align").asString(), (float) style.get("lineHeight").asDouble(), flag(style, "italic", false),
					flag(style, "underline", false), flag(style, "strike", false), string(style, "list", "none"),
					string(style, "verticalAlign", "top"), number(style, "letterSpacing", 0) * size);
		}

		TextStyle aligned(String value) {
			return new TextStyle(family, size, weight, color, value, lineHeight, italic, underline, strike, list,
					verticalAlign, spacing);
		}
	}

	// 차트와 자리 표시처럼 서식 구간이 없는 짧은 글
	private static TextStyle label(String family, float size, int weight, Color color, String align) {
		return new TextStyle(family, size, weight, color, align, 1.3f, false, false, false, "none", "middle", 0);
	}

	// 같은 서식으로 이어 쓰는 글자 묶음의 서식
	private record Run(Font font, Color color, boolean italic, boolean underline, boolean strike, boolean embolden) {
	}

	private record Glyph(String text, Run run, float advance) {

		boolean space() {
			return text.equals(" ");
		}
	}

	private static final class Font {

		private final PDType0Font pdf;

		// 글자 크기에 대한 비율. 기준선 위 높이, 아래 깊이, 밑줄과 취소선 위치, 두 선의 두께다
		private final float ascent;

		private final float descent;

		private final float underline;

		private final float strike;

		private final float rule;

		// 프로젝트 글꼴은 파일 하나라 굵기를 화면처럼 꾸며 낸다
		private final boolean single;

		private final Map<Integer, Float> widths = new HashMap<>();

		Font(PDType0Font pdf, float ascent, float descent, float underline, float strike, float rule, boolean single) {
			this.pdf = pdf;
			this.ascent = ascent;
			this.descent = descent;
			this.underline = underline;
			this.strike = strike;
			this.rule = rule;
			this.single = single;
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

	private Font font(int weight) throws IOException {
		// 100에서 400은 Regular이고 그 위는 가장 가까운 굵기 파일이다
		int index = Math.clamp(weight / 100 - 4, 0, WEIGHTS.length - 1);
		if (fonts[index] == null) {
			try (InputStream in = PdfExport.class.getResourceAsStream("/fonts/Pretendard-" + WEIGHTS[index] + ".ttf")) {
				TrueTypeFont font = new TTFParser().parse(new RandomAccessReadBuffer(in));
				pdf.registerTrueTypeFontForClosing(font);
				// ponytail: 합자 표를 빼고 담는다. PDFBox가 글을 쓸 때마다 합자 규칙을 다시 만들어 30장에 1분이 걸렸다. 합자 차이는 화면과 거의 없다
				font.getTableMap().remove("GSUB");
				// 쓰인 글자만 PDF에 담는다
				fonts[index] = new Font(PDType0Font.load(pdf, font, true), ASCENT, DESCENT, UNDERLINE, STRIKE, RULE, false);
			}
		}
		return fonts[index];
	}

	// Pretendard가 아닌 글꼴은 fonts로 받은 파일을 담고, 받지 못하거나 담지 못하면 Pretendard로 그린다
	private Font font(String family, int weight) throws IOException {
		if (!family.equals("Pretendard")) {
			Optional<Font> font = families.get(family);
			if (font == null) {
				font = Optional.ofNullable(project(fontFiles.apply(family)));
				families.put(family, font);
			}
			if (font.isPresent()) {
				return font.get();
			}
		}
		return font(weight);
	}

	private Font project(byte[] bytes) {
		if (bytes == null) {
			return null;
		}
		TrueTypeFont font = null;
		try {
			boolean open = bytes.length > 4 && bytes[0] == 'O' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'O';
			font = open ? new OTFParser().parse(new RandomAccessReadBuffer(bytes))
					: new TTFParser().parse(new RandomAccessReadBuffer(bytes));
			// ponytail: PDFBox 3.0은 CFF 모양의 OTF를 담지 못해 Pretendard로 그린다. PDFBox가 담게 되면 연다
			if (font instanceof OpenTypeFont otf && otf.isPostScript()) {
				font.close();
				return null;
			}
			font.getTableMap().remove("GSUB");
			float unit = font.getUnitsPerEm();
			Font loaded = new Font(PDType0Font.load(pdf, font, true), font.getHorizontalHeader().getAscender() / unit,
					-font.getHorizontalHeader().getDescender() / unit, -font.getPostScript().getUnderlinePosition() / unit,
					font.getOS2Windows().getStrikeoutPosition() / unit, font.getPostScript().getUnderlineThickness() / unit,
					true);
			pdf.registerTrueTypeFontForClosing(font);
			return loaded;
		}
		catch (IOException | RuntimeException ex) {
			IOUtils.closeQuietly(font);
			return null;
		}
	}

	// 글상자 하나를 그린다. 표 칸과 차트 글자도 같은 규칙으로 그린다
	private void textBox(float x, float y, float w, float h, String text, JsonNode ranges, TextStyle style)
			throws IOException {
		textBox(x, y, w, h, text, ranges, style, false);
	}

	// keepTop이면 글이 상자보다 높을 때 세로 정렬과 상관없이 위에서부터 놓는다. 표 칸의 첫 줄이 늘 보이게 한다
	private void textBox(float x, float y, float w, float h, String text, JsonNode ranges, TextStyle style,
			boolean keepTop) throws IOException {
		// 서식 구간은 UTF-16 위치라 글자 위치마다 구간을 적어 둔다
		JsonNode[] at = new JsonNode[text.length()];
		if (ranges != null && ranges.isArray()) {
			for (JsonNode range : ranges) {
				int start = Math.min(range.get("start").asInt(), text.length());
				Arrays.fill(at, start, Math.max(start, Math.min(range.get("end").asInt(), text.length())), range);
			}
		}
		String[] paragraphs = text.split("\n", -1);
		boolean list = !style.list().equals("none");
		// 들여쓰기는 글자 크기의 1.5배이고 번호 목록은 항목이 10개 이상이면 2배, 100개 이상이면 2.5배다
		boolean numbered = style.list().equals("number");
		float indent = !list ? 0 : style.size() * (!numbered || paragraphs.length < 10 ? 1.5f : paragraphs.length < 100 ? 2 : 2.5f);
		List<List<Glyph>> lines = new ArrayList<>();
		List<String> markers = new ArrayList<>();
		int offset = 0;
		for (int p = 0; p < paragraphs.length; p++) {
			List<List<Glyph>> wrapped = wrap(glyphs(paragraphs[p], offset, at, style), w - indent);
			for (int i = 0; i < wrapped.size(); i++) {
				lines.add(wrapped.get(i));
				markers.add(list && i == 0 ? marker(style.list(), p) : null);
			}
			offset += paragraphs[p].length() + 1;
		}
		float lineHeight = style.lineHeight() * style.size();
		float room = keepTop ? Math.max(0, h - lines.size() * lineHeight) : h - lines.size() * lineHeight;
		float top = y + switch (style.verticalAlign()) {
			case "middle" -> room / 2;
			case "bottom" -> room;
			default -> 0;
		};
		// 줄 높이에서 글자 높이를 뺀 나머지를 위아래로 반씩 나눈다
		// 줄 높이와 밑줄은 글상자 글꼴의 값을 쓴다. 없는 글자를 Pretendard로 그려도 화면처럼 그대로다
		Font primary = font(style.family(), style.weight());
		float baseline = (lineHeight - (primary.ascent + primary.descent) * style.size()) / 2 + primary.ascent * style.size();
		for (int i = 0; i < lines.size(); i++) {
			float base = top + i * lineHeight + baseline;
			List<Glyph> line = lines.get(i);
			int end = line.size();
			while (end > 0 && line.get(end - 1).space()) {
				end--;
			}
			line = line.subList(0, end);
			float free = w - indent - width(line);
			float left = x + indent + switch (style.align()) {
				case "center" -> free / 2;
				case "right" -> free;
				default -> 0;
			};
			// 표식은 첫 줄 글이 시작하는 자리에서 들여쓰기만큼 왼쪽에 두어 글과 함께 움직인다
			if (markers.get(i) != null) {
				show(glyphs(markers.get(i), 0, null, style), left - indent, base, style, primary);
			}
			show(line, left, base, style, primary);
		}
	}

	private static String marker(String list, int index) {
		return list.equals("number") ? (index + 1) + "." : "\u2022";
	}

	// 글자마다 서식과 폭을 정한다. 글꼴에 없는 글자는 건너뛴다
	private List<Glyph> glyphs(String text, int offset, JsonNode[] at, TextStyle style) throws IOException {
		List<Glyph> glyphs = new ArrayList<>();
		for (int i = 0; i < text.length();) {
			int codePoint = text.codePointAt(i);
			JsonNode range = at == null ? null : at[offset + i];
			boolean bold = range != null && flag(range, "bold", false);
			Color color = range != null && range.hasNonNull("color") ? color(range.get("color")) : style.color();
			int weight = bold ? Math.max(style.weight(), 700) : style.weight();
			Font font = font(style.family(), weight);
			float width = font.width(codePoint);
			// 프로젝트 글꼴에 없는 글자는 화면처럼 Pretendard로 그린다
			if (Float.isNaN(width) && font.single) {
				font = font(weight);
				width = font.width(codePoint);
			}
			Run run = new Run(font, color, style.italic() || range != null && flag(range, "italic", false),
					style.underline() || range != null && flag(range, "underline", false),
					style.strike() || range != null && flag(range, "strike", false), font.single && weight >= 600);
			if (!Float.isNaN(width)) {
				glyphs.add(new Glyph(Character.toString(codePoint), run, width / 1000 * style.size() + style.spacing()));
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

	// 같은 서식이 이어지는 글자를 한 번에 쓴다. 글자로 넣어 선택과 검색이 된다
	private void show(List<Glyph> line, float x, float baseline, TextStyle style, Font primary) throws IOException {
		for (int i = 0; i < line.size();) {
			Run run = line.get(i).run();
			StringBuilder text = new StringBuilder();
			float width = 0;
			int j = i;
			for (; j < line.size() && line.get(j).run().equals(run); j++) {
				text.append(line.get(j).text());
				width += line.get(j).advance();
			}
			Color color = paint(run.color());
			if (run.embolden()) {
				// 크롬처럼 글자 크기의 1/24에서 1/32 두께로 테두리를 더해 굵게 만든다
				float ratio = 1 / 24f + Math.clamp((style.size() - 9) / 27, 0, 1) * (1 / 32f - 1 / 24f);
				out.saveGraphicsState();
				out.setRenderingMode(RenderingMode.FILL_STROKE);
				out.setStrokingColor(color);
				out.setLineWidth(style.size() * ratio);
			}
			out.beginText();
			out.setFont(run.font().pdf, style.size());
			out.setNonStrokingColor(color);
			out.setCharacterSpacing(style.spacing());
			// 뒤집힌 좌표에서 글자가 바로 서도록 글자만 다시 뒤집는다
			out.setTextMatrix(new Matrix(1, 0, run.italic() ? ITALIC : 0, -1, x, baseline));
			out.showText(text.toString());
			out.endText();
			if (run.embolden()) {
				out.restoreGraphicsState();
			}
			if (run.underline()) {
				rule(x, baseline + primary.underline * style.size(), width, primary.rule * style.size());
			}
			if (run.strike()) {
				rule(x, baseline - primary.strike * style.size(), width, primary.rule * style.size());
			}
			x += width;
			i = j;
		}
	}

	private void rule(float x, float y, float width, float thickness) throws IOException {
		out.addRect(x, y - thickness / 2, width, thickness);
		out.fill();
	}

	// 값 읽기

	private static Color color(JsonNode node) {
		return node == null || node.isNull() ? null : Color.decode(node.asString());
	}

	private static boolean flag(JsonNode node, String field, boolean fallback) {
		return node.hasNonNull(field) ? node.get(field).asBoolean() : fallback;
	}

	private static float number(JsonNode node, String field, float fallback) {
		return node.hasNonNull(field) ? (float) node.get(field).asDouble() : fallback;
	}

	private static String string(JsonNode node, String field, String fallback) {
		return node.hasNonNull(field) ? node.get(field).asString() : fallback;
	}

}
