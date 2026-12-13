package com.teamplespace.presentation.export;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.OutputStream;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;

import org.apache.poi.common.usermodel.fonts.FontGroup;
import org.apache.poi.sl.usermodel.AutoNumberingScheme;
import org.apache.poi.sl.usermodel.Insets2D;
import org.apache.poi.sl.usermodel.LineDecoration.DecorationShape;
import org.apache.poi.sl.usermodel.LineDecoration.DecorationSize;
import org.apache.poi.sl.usermodel.PictureData.PictureType;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.sl.usermodel.StrokeStyle.LineCap;
import org.apache.poi.sl.usermodel.StrokeStyle.LineDash;
import org.apache.poi.sl.usermodel.TableCell.BorderEdge;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.sl.usermodel.TextShape.TextAutofit;
import org.apache.poi.sl.usermodel.VerticalAlignment;
import org.apache.poi.ss.util.CellRangeAddress;
import org.apache.poi.xddf.usermodel.XDDFColor;
import org.apache.poi.xddf.usermodel.XDDFLineProperties;
import org.apache.poi.xddf.usermodel.XDDFSolidFillProperties;
import org.apache.poi.xddf.usermodel.chart.AxisCrosses;
import org.apache.poi.xddf.usermodel.chart.AxisPosition;
import org.apache.poi.xddf.usermodel.chart.BarDirection;
import org.apache.poi.xddf.usermodel.chart.ChartTypes;
import org.apache.poi.xddf.usermodel.chart.LegendPosition;
import org.apache.poi.xddf.usermodel.chart.MarkerStyle;
import org.apache.poi.xddf.usermodel.chart.XDDFBarChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFCategoryAxis;
import org.apache.poi.xddf.usermodel.chart.XDDFCategoryDataSource;
import org.apache.poi.xddf.usermodel.chart.XDDFChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFDataSourcesFactory;
import org.apache.poi.xddf.usermodel.chart.XDDFLineChartData;
import org.apache.poi.xddf.usermodel.chart.XDDFValueAxis;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFChart;
import org.apache.poi.xslf.usermodel.XSLFFreeformShape;
import org.apache.poi.xslf.usermodel.XSLFNotes;
import org.apache.poi.xslf.usermodel.XSLFPictureData;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFRelation;
import org.apache.poi.xslf.usermodel.XSLFShape;
import org.apache.poi.xslf.usermodel.XSLFSimpleShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTableCell;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.openxmlformats.schemas.drawingml.x2006.chart.CTDLbls;
import org.openxmlformats.schemas.drawingml.x2006.chart.CTPlotArea;
import org.openxmlformats.schemas.drawingml.x2006.main.CTBlipFillProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTGeomGuide;
import org.openxmlformats.schemas.drawingml.x2006.main.CTGradientFillProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTGradientStop;
import org.openxmlformats.schemas.drawingml.x2006.main.CTOuterShadowEffect;
import org.openxmlformats.schemas.drawingml.x2006.main.CTPresetGeometry2D;
import org.openxmlformats.schemas.drawingml.x2006.main.CTRelativeRect;
import org.openxmlformats.schemas.drawingml.x2006.main.CTSRgbColor;
import org.openxmlformats.schemas.drawingml.x2006.main.CTShapeProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTTextBody;
import org.openxmlformats.schemas.drawingml.x2006.main.CTTextCharacterProperties;
import org.openxmlformats.schemas.presentationml.x2006.main.CTBackgroundProperties;
import org.openxmlformats.schemas.presentationml.x2006.main.CTConnector;
import org.openxmlformats.schemas.presentationml.x2006.main.CTPicture;
import org.openxmlformats.schemas.presentationml.x2006.main.CTShape;
import org.openxmlformats.schemas.presentationml.x2006.main.CTSlide;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 발표 문서를 PowerPoint에서 고칠 수 있는 PPTX로 만든다. 캔버스 1px을 0.75pt로 옮긴다
// 표와 차트는 PowerPoint의 표와 차트로 만든다. 묶음은 낱개 요소로 두고 잠금은 옮기지 않는다
final class PptxExport {

	// 가로와 세로는 배경 맞춤 계산에만 쓰는 픽셀 수다
	record Image(byte[] bytes, PictureType type, int width, int height) {
	}

	static final double PT = 0.75;

	static final String IMAGE_FAILED = "이미지를 불러오지 못했어요";

	static final String NOT_SUPPORTED = "아직 파일에 옮기지 못하는 요소예요";

	private static final int EMU_PER_PT = 12700;

	// PowerPoint는 굵기를 숫자로 받지 못해 보통과 굵게 외의 굵기는 글꼴 이름으로 고른다
	private static final Map<Integer, String> WEIGHT_NAMES = Map.of(100, "Thin", 200, "ExtraLight", 300, "Light", 500,
			"Medium", 600, "SemiBold", 800, "ExtraBold", 900, "Black");

	private PptxExport() {
	}

	// 슬라이드와 요소는 문서의 순서와 쌓임 순서로 이미 정렬돼 있다. 이미지는 읽은 것만, 노트는 슬라이드 ID로 받는다
	static void write(JsonNode presentation, Map<String, Image> images, Map<String, String> notes, OutputStream out)
			throws IOException {
		write(presentation, images, notes, Map.of(), out);
	}

	// fonts는 글꼴 이름에서 PowerPoint에 적을 이름을 돌려준다. 없는 이름은 그대로 적는다
	static void write(JsonNode presentation, Map<String, Image> images, Map<String, String> notes,
			Map<String, String> fonts, OutputStream out) throws IOException {
		try (XMLSlideShow ppt = new XMLSlideShow()) {
			JsonNode canvas = presentation.get("canvas");
			double width = canvas.get("width").asDouble() * PT;
			double height = canvas.get("height").asDouble() * PT;
			ppt.setPageSize(new Dimension((int) Math.round(width), (int) Math.round(height)));
			for (JsonNode slide : presentation.get("slides")) {
				XSLFSlide target = ppt.createSlide();
				if (slide.has("background")) {
					background(ppt, target, slide.get("background"), images, width / height);
				}
				for (JsonNode element : slide.get("elements")) {
					switch (element.get("type").asString()) {
						case "text" -> text(target, element, fonts);
						case "shape" -> shape(target, element);
						case "image" -> image(ppt, target, element,
								images.get(element.get("content").get("fileObjectId").asString()));
						case "table" -> table(target, element, fonts);
						case "chart" -> chart(ppt, target, element);
						default -> placeholder(target, element, NOT_SUPPORTED);
					}
				}
				String note = notes.get(slide.path("id").asString(""));
				if (note != null) {
					notes(ppt, target, note);
				}
			}
			ppt.write(out);
		}
	}

	// 개행마다 문단을 나누고 서식 구간의 경계에서 글자 묶음을 나눈다. 구간 위치와 Java 문자열 위치는 같은 UTF-16 단위다
	private static void text(XSLFSlide slide, JsonNode element, Map<String, String> fonts) {
		JsonNode style = element.get("style");
		XSLFTextShape box = slide.createTextBox();
		common(box, element);
		box.setWordWrap(true);
		box.setTextAutofit(TextAutofit.NONE);
		box.setInsets(new Insets2D(0, 0, 0, 0));
		box.setVerticalAlignment(switch (style.path("verticalAlign").asString("top")) {
			case "middle" -> VerticalAlignment.MIDDLE;
			case "bottom" -> VerticalAlignment.BOTTOM;
			default -> VerticalAlignment.TOP;
		});
		double size = style.get("fontSize").asDouble() * PT;
		String list = style.path("list").asString("none");
		JsonNode ranges = element.get("content").path("ranges");
		String whole = element.get("content").get("text").asString();
		String[] lines = whole.split("\n", -1);
		// 들여쓰기는 글자 크기의 1.5배이고 번호 목록은 항목이 10개 이상이면 2배, 100개 이상이면 2.5배다
		double indent = size * (!list.equals("number") || lines.length < 10 ? 1.5 : lines.length < 100 ? 2 : 2.5);
		int start = 0;
		for (int index = 0; index < lines.length; index++) {
			XSLFTextParagraph paragraph = index == 0 ? box.getTextParagraphs().get(0) : box.addNewTextParagraph();
			paragraph.setTextAlign(TextAlign.valueOf(style.get("align").asString().toUpperCase()));
			// 음수는 배수가 아니라 포인트 고정 줄 간격이다
			paragraph.setLineSpacing(-style.get("lineHeight").asDouble() * size);
			paragraph.setSpaceBefore(0d);
			paragraph.setSpaceAfter(0d);
			if (!list.equals("none")) {
				if (list.equals("bullet")) {
					paragraph.setBulletCharacter("•");
				}
				else {
					paragraph.setBulletAutoNumber(AutoNumberingScheme.arabicPeriod, 1);
				}
				paragraph.setLeftMargin(indent);
				paragraph.setIndent(-indent);
			}
			int end = start + lines[index].length();
			TreeSet<Integer> cuts = new TreeSet<>(List.of(start, end));
			for (JsonNode range : ranges) {
				for (String edge : List.of("start", "end")) {
					int at = range.get(edge).asInt();
					// 경계가 이모지 같은 서로게이트 쌍 가운데면 글자가 깨지지 않게 쌍 뒤로 옮긴다
					if (at > 0 && at < whole.length() && Character.isLowSurrogate(whole.charAt(at))
							&& Character.isHighSurrogate(whole.charAt(at - 1))) {
						at++;
					}
					if (at > start && at < end) {
						cuts.add(at);
					}
				}
			}
			List<Integer> points = new ArrayList<>(cuts);
			if (points.size() == 1) {
				// 빈 줄에도 글자 묶음을 두어 줄 높이가 글자 크기를 따르게 한다
				points.add(end);
			}
			for (int i = 0; i + 1 < points.size(); i++) {
				XSLFTextRun run = i == 0 && !paragraph.getTextRuns().isEmpty() ? paragraph.getTextRuns().get(0)
						: paragraph.addNewTextRun();
				run(run, lines[index].substring(points.get(i) - start, points.get(i + 1) - start), style, fonts,
						covering(ranges, points.get(i)), size);
			}
			start = end + 1;
		}
	}

	private static JsonNode covering(JsonNode ranges, int at) {
		for (JsonNode range : ranges) {
			if (range.get("start").asInt() <= at && at < range.get("end").asInt()) {
				return range;
			}
		}
		return null;
	}

	// 구간의 굵게는 700으로 그리고 글상자 굵기가 700 이상이면 그대로 둔다
	private static void run(XSLFTextRun run, String text, JsonNode style, Map<String, String> fonts, JsonNode range,
			double size) {
		run.setText(text);
		int weight = style.get("fontWeight").asInt();
		if (flag(range, "bold")) {
			weight = Math.max(weight, 700);
		}
		String family = style.get("fontFamily").asString();
		String font = fonts.containsKey(family) ? fonts.get(family)
				: WEIGHT_NAMES.containsKey(weight) ? family + " " + WEIGHT_NAMES.get(weight) : family;
		run.setFontFamily(font, FontGroup.LATIN);
		run.setFontFamily(font, FontGroup.EAST_ASIAN);
		run.setFontSize(size);
		run.setBold(weight == 700);
		run.setItalic(flag(style, "italic") || flag(range, "italic"));
		run.setUnderlined(flag(style, "underline") || flag(range, "underline"));
		run.setStrikethrough(flag(style, "strike") || flag(range, "strike"));
		String color = range != null && range.has("color") ? range.get("color").asString() : style.get("color").asString();
		run.setFontColor(color(color, opacity(style)));
		if (style.has("letterSpacing")) {
			run.setCharacterSpacing(style.get("letterSpacing").asDouble() * size);
		}
	}

	private static void shape(XSLFSlide slide, JsonNode element) {
		JsonNode content = element.get("content");
		JsonNode style = element.get("style");
		String kind = content.get("shape").asString();
		double radius = style.path("cornerRadius").asDouble(0);
		XSLFSimpleShape shape;
		switch (kind) {
			case "star", "polygon" -> {
				// 꼭짓점 수가 미리 정해진 도형과 맞지 않아 직접 그린다. 꼭짓점이 상자를 채우도록 늘인다
				XSLFFreeformShape free = slide.createFreeform();
				free.setPath(kind.equals("star") ? outline(content.path("points").asInt(5), content.path("innerRatio").asDouble(0.5))
						: outline(content.path("sides").asInt(6), 1));
				shape = free;
			}
			// PowerPoint처럼 선은 연결선 도형으로 적는다
			case "line" -> shape = slide.createConnector();
			case "rect", "ellipse", "triangle", "bubble" -> {
				XSLFAutoShape auto = slide.createAutoShape();
				auto.setShapeType(switch (kind) {
					case "ellipse" -> ShapeType.ELLIPSE;
					case "triangle" -> ShapeType.TRIANGLE;
					case "bubble" -> ShapeType.WEDGE_ROUND_RECT_CALLOUT;
					default -> radius > 0 ? ShapeType.ROUND_RECT : ShapeType.RECT;
				});
				shape = auto;
			}
			default -> {
				placeholder(slide, element, NOT_SUPPORTED);
				return;
			}
		}
		common(shape, element);
		CTShapeProperties properties = properties(shape);
		JsonNode geometry = element.get("geometry");
		double width = geometry.get("width").asDouble();
		double height = geometry.get("height").asDouble();
		boolean stroked = style.path("stroke").isString() && style.path("strokeWidth").asDouble(0) > 0;
		// 테두리는 굵기 전체가 상자 안쪽에 보이게 외곽선을 굵기 절반만큼 들인다. 선은 굵기를 줄이지 않는다
		double visible = !stroked ? 0
				: kind.equals("line") ? style.get("strokeWidth").asDouble()
						: Math.min(style.get("strokeWidth").asDouble(), Math.min(width, height) / 2);
		double innerWidth = width - visible;
		double innerHeight = height - visible;
		if (!kind.equals("line")) {
			Rectangle2D box = shape.getAnchor();
			shape.setAnchor(new Rectangle2D.Double(box.getX() + visible / 2 * PT, box.getY() + visible / 2 * PT,
					innerWidth * PT, innerHeight * PT));
		}
		if (kind.equals("bubble")) {
			// PowerPoint의 말풍선은 상자가 몸통이라 들인 상자의 위 80%에 두고 꼬리를 아래로 뺀다
			// 몸통 가운데는 요소 가운데에서 위로 들인 높이의 10%이고 뒤집기와 회전을 따라 옮긴다
			double offset = (flag(style, "flipY") ? 1 : -1) * innerHeight * 0.1;
			double angle = Math.toRadians(geometry.path("rotation").asDouble(0));
			double centerX = geometry.get("x").asDouble() + width / 2 - offset * Math.sin(angle);
			double centerY = geometry.get("y").asDouble() + height / 2 + offset * Math.cos(angle);
			double bodyHeight = innerHeight * 0.8;
			shape.setAnchor(new Rectangle2D.Double((centerX - innerWidth / 2) * PT, (centerY - bodyHeight / 2) * PT,
					innerWidth * PT, bodyHeight * PT));
			// 꼬리 끝은 들인 상자 너비의 1/6, 아랫변이다. 조정값은 몸통 가운데에서 몸통 크기에 대한 비율이다
			// 외곽선 반경은 cornerRadius에서 굵기 절반을 뺀 값이고 너비의 1/6과 몸통 높이의 절반까지다
			double r = Math.min(Math.max(0, radius - visible / 2), Math.min(innerWidth / 6, bodyHeight / 2));
			CTPresetGeometry2D preset = properties.getPrstGeom();
			var guides = preset.isSetAvLst() ? preset.getAvLst() : preset.addNewAvLst();
			// PowerPoint는 말풍선의 조정값이 일부만 있으면 파일을 복구하므로 셋을 모두 적는다
			guide(guides.addNewGd(), "adj1", -33333);
			guide(guides.addNewGd(), "adj2", 75000);
			guide(guides.addNewGd(), "adj3", Math.round(r / Math.min(innerWidth, bodyHeight) * 100000));
		}
		if (kind.equals("line")) {
			// 선은 상자의 세로 가운데에 긋는다. 가운데가 같아 회전 결과도 같다
			Rectangle2D box = shape.getAnchor();
			shape.setAnchor(new Rectangle2D.Double(box.getX(), box.getCenterY(), box.getWidth(), 0));
			// 화살촉은 채운 삼각형이고 크기는 중간이다
			if (style.path("lineStart").asString("none").equals("arrow")) {
				shape.setLineHeadDecoration(DecorationShape.TRIANGLE);
				shape.setLineHeadWidth(DecorationSize.MEDIUM);
				shape.setLineHeadLength(DecorationSize.MEDIUM);
			}
			if (style.path("lineEnd").asString("none").equals("arrow")) {
				shape.setLineTailDecoration(DecorationShape.TRIANGLE);
				shape.setLineTailWidth(DecorationSize.MEDIUM);
				shape.setLineTailLength(DecorationSize.MEDIUM);
			}
		}
		else if (shape.getShapeType() == ShapeType.ROUND_RECT) {
			// 외곽선 반경은 cornerRadius에서 굵기 절반을 뺀 값이고 들인 상자의 짧은 변 절반까지다
			double shorter = Math.min(innerWidth, innerHeight);
			double r = Math.min(Math.max(0, radius - visible / 2), shorter / 2);
			CTPresetGeometry2D preset = properties.getPrstGeom();
			guide((preset.isSetAvLst() ? preset.getAvLst() : preset.addNewAvLst()).addNewGd(), "adj",
					Math.round(r / shorter * 100000));
		}
		double opacity = opacity(style);
		if (kind.equals("line")) {
			shape.setFillColor(null);
		}
		else if (style.has("gradient")) {
			gradient(properties.isSetGradFill() ? properties.getGradFill() : properties.addNewGradFill(), style.get("gradient"),
					opacity);
		}
		else {
			shape.setFillColor(style.path("fill").isString() ? color(style.get("fill").asString(), opacity) : null);
		}
		if (!stroked) {
			shape.setLineColor(null);
			return;
		}
		shape.setLineColor(color(style.get("stroke").asString(), opacity));
		shape.setLineWidth(visible * PT);
		// 선 끝은 butt다. dash는 선 4w와 틈 3w, sysDot은 선 1w와 틈 1w다
		shape.setLineCap(LineCap.FLAT);
		switch (style.path("strokeDash").asString("solid")) {
			case "dash" -> shape.setLineDash(LineDash.DASH);
			case "dot" -> shape.setLineDash(LineDash.SYS_DOT);
			default -> {
			}
		}
	}

	private static void guide(CTGeomGuide guide, String name, long value) {
		guide.setName(name);
		guide.setFmla("val " + value);
	}

	// 첫 꼭짓점이 위인 정다각형이나 별. ratio가 1이면 정다각형이다
	private static Path2D outline(int corners, double ratio) {
		Path2D path = new Path2D.Double();
		int steps = ratio == 1 ? corners : corners * 2;
		for (int i = 0; i < steps; i++) {
			double radius = i % 2 == 0 ? 1 : ratio;
			double angle = -Math.PI / 2 + 2 * Math.PI * i / steps;
			double x = 100 + 100 * radius * Math.cos(angle);
			double y = 100 + 100 * radius * Math.sin(angle);
			if (i == 0) {
				path.moveTo(x, y);
			}
			else {
				path.lineTo(x, y);
			}
		}
		path.closePath();
		return path;
	}

	// 화면은 CSS처럼 위가 0도이고 시계 방향이다. PowerPoint는 오른쪽이 0도라 90도를 뺀다
	private static void gradient(CTGradientFillProperties fill, JsonNode gradient, double opacity) {
		fill.setRotWithShape(true);
		var stops = fill.addNewGsLst();
		int position = 0;
		for (String name : List.of("startColor", "endColor")) {
			CTGradientStop stop = stops.addNewGs();
			stop.setPos(position);
			CTSRgbColor color = stop.addNewSrgbClr();
			color.setVal(rgb(gradient.get(name).asString()));
			if (opacity < 1) {
				color.addNewAlpha().setVal(percent(opacity));
			}
			position = 100000;
		}
		var linear = fill.addNewLin();
		linear.setAng((int) Math.round(((gradient.get("angle").asDouble() - 90) % 360 + 360) % 360 * 60000));
		linear.setScaled(false);
	}

	// 같은 파일을 여러 번 넣어도 POI가 내용으로 찾아 파일에는 한 번만 담는다
	private static void image(XMLSlideShow ppt, XSLFSlide slide, JsonNode element, Image image) {
		if (image == null) {
			placeholder(slide, element, IMAGE_FAILED);
			return;
		}
		JsonNode content = element.get("content");
		XSLFPictureShape picture = slide.createPicture(ppt.addPicture(image.bytes(), image.type()));
		common(picture, element);
		CTPicture xml = (CTPicture) picture.getXmlObject();
		xml.getNvPicPr().getCNvPr().setDescr(content.get("alt").asString());
		if (content.has("crop")) {
			// 자르기는 네 변에서 잘라 낼 비율을 10만분율로 적는다
			JsonNode crop = content.get("crop");
			CTRelativeRect source = xml.getBlipFill().isSetSrcRect() ? xml.getBlipFill().getSrcRect()
					: xml.getBlipFill().addNewSrcRect();
			source.setL(percent(crop.get("x").asDouble()));
			source.setT(percent(crop.get("y").asDouble()));
			source.setR(percent(1 - crop.get("x").asDouble() - crop.get("width").asDouble()));
			source.setB(percent(1 - crop.get("y").asDouble() - crop.get("height").asDouble()));
		}
		double opacity = opacity(element.get("style"));
		if (opacity < 1) {
			xml.getBlipFill().getBlip().addNewAlphaModFix().setAmt(percent(opacity));
		}
	}

	// 배경 이미지를 읽지 못했으면 배경 없이 둔다. cover는 넘치는 쪽을 잘라 내고 contain은 모자라는 쪽에 여백을 둔다
	// 표는 요소 상자를 채우고 열과 행은 비율로 나눈다. 바깥 테두리가 상자 안에 보이게 표를 굵기 절반만큼 들인다
	// PowerPoint 표는 글이 넘치면 행이 늘어나고 회전, 뒤집기, 그림자, 투명도 한 겹은 옮기지 않는다
	private static void table(XSLFSlide slide, JsonNode element, Map<String, String> fonts) {
		JsonNode content = element.get("content");
		JsonNode style = element.get("style");
		JsonNode rows = content.get("cells");
		int columns = rows.get(0).size();
		boolean bordered = style.path("borderColor").isString() && style.path("borderWidth").asDouble(0) > 0;
		double border = bordered ? style.get("borderWidth").asDouble() : 0;
		JsonNode geometry = element.get("geometry");
		double width = (geometry.get("width").asDouble() - border) * PT;
		double height = (geometry.get("height").asDouble() - border) * PT;
		XSLFTable table = slide.createTable(rows.size(), columns);
		table.setAnchor(new Rectangle2D.Double((geometry.get("x").asDouble() + border / 2) * PT,
				(geometry.get("y").asDouble() + border / 2) * PT, width, height));
		List<Double> widths = ratios(content.get("columnWidths"), columns);
		List<Double> heights = ratios(content.get("rowHeights"), rows.size());
		for (int c = 0; c < columns; c++) {
			table.setColumnWidth(c, width * widths.get(c));
		}
		double opacity = opacity(style);
		double size = style.get("fontSize").asDouble() * PT;
		boolean header = content.path("headerRow").asBoolean(false);
		for (int r = 0; r < rows.size(); r++) {
			table.setRowHeight(r, height * heights.get(r));
			boolean top = header && r == 0;
			for (int c = 0; c < columns; c++) {
				JsonNode cell = rows.get(r).get(c);
				XSLFTableCell target = table.getCell(r, c);
				JsonNode fill = cell.has("fill") ? cell.get("fill")
						: top && style.hasNonNull("headerFill") ? style.get("headerFill") : style.path("fill");
				target.setFillColor(fill.isString() ? color(fill.asString(), opacity) : null);
				target.setVerticalAlignment(switch (style.path("verticalAlign").asString("middle")) {
					case "top" -> VerticalAlignment.TOP;
					case "bottom" -> VerticalAlignment.BOTTOM;
					default -> VerticalAlignment.MIDDLE;
				});
				// 셀 안쪽 여백은 좌우 12, 상하 8이다
				target.setLeftInset(12 * PT);
				target.setRightInset(12 * PT);
				target.setTopInset(8 * PT);
				target.setBottomInset(8 * PT);
				for (BorderEdge edge : BorderEdge.values()) {
					if (bordered) {
						target.setBorderColor(edge, color(style.get("borderColor").asString(), opacity));
						target.setBorderWidth(edge, border * PT);
					}
					else {
						target.setBorderColor(edge, null);
					}
				}
				// 셀 값이 먼저이고 머리글 행은 머리글 색과 굵기 700을 쓴다
				ObjectNode cellStyle = (ObjectNode) style.deepCopy();
				cellStyle.put("color", cell.hasNonNull("color") ? cell.get("color").asString()
						: top && style.hasNonNull("headerColor") ? style.get("headerColor").asString() : style.get("color").asString());
				cellStyle.put("fontWeight", cell.has("bold") ? cell.get("bold").asBoolean() ? 700 : 400 : top ? 700 : 400);
				String align = cell.hasNonNull("align") ? cell.get("align").asString() : style.path("align").asString("left");
				target.clearText();
				for (String line : cell.get("text").asString().split("\n", -1)) {
					XSLFTextParagraph paragraph = target.addNewTextParagraph();
					paragraph.setTextAlign(TextAlign.valueOf(align.toUpperCase()));
					paragraph.setLineSpacing(-style.path("lineHeight").asDouble(1.4) * size);
					paragraph.setSpaceBefore(0d);
					paragraph.setSpaceAfter(0d);
					run(paragraph.addNewTextRun(), line, cellStyle, fonts, null, size);
				}
			}
		}
	}

	// 값을 고칠 수 있는 차트. 값은 차트에 딸린 표에도 적는다. 원 차트는 첫 계열만 그린다
	// 눈금, 범례 줄바꿈, 이름이 빈 범례 항목, 투명도와 회전은 PowerPoint 차트 규칙을 따른다
	private static void chart(XMLSlideShow ppt, XSLFSlide slide, JsonNode element) {
		JsonNode content = element.get("content");
		JsonNode style = element.get("style");
		String kind = content.get("kind").asString();
		XSLFChart chart = ppt.createChart();
		// 차트 자리는 포인트가 아니라 EMU로 받는다
		JsonNode geometry = element.get("geometry");
		slide.addChart(chart, new Rectangle2D.Double(emu(geometry.get("x").asDouble()), emu(geometry.get("y").asDouble()),
				emu(geometry.get("width").asDouble()), emu(geometry.get("height").asDouble())));
		XDDFChartData data;
		if (kind.equals("pie")) {
			data = chart.createData(ChartTypes.PIE, null, null);
			data.setVaryColors(true);
		}
		else {
			XDDFCategoryAxis x = chart.createCategoryAxis(AxisPosition.BOTTOM);
			XDDFValueAxis y = chart.createValueAxis(AxisPosition.LEFT);
			y.setCrosses(AxisCrosses.AUTO_ZERO);
			data = chart.createData(kind.equals("bar") ? ChartTypes.BAR : ChartTypes.LINE, x, y);
			data.setVaryColors(false);
			if (data instanceof XDDFBarChartData bar) {
				bar.setBarDirection(BarDirection.COL);
				// 막대 묶음은 칸 너비의 70%다
				bar.setGapWidth(43);
			}
		}
		JsonNode categories = content.get("categories");
		String[] names = new String[categories.size()];
		for (int i = 0; i < names.length; i++) {
			names[i] = categories.get(i).asString();
		}
		XDDFCategoryDataSource source = XDDFDataSourcesFactory.fromArray(names,
				chart.formatRange(new CellRangeAddress(1, names.length, 0, 0)), 0);
		JsonNode palette = style.get("palette");
		int count = kind.equals("pie") ? 1 : content.get("series").size();
		for (int s = 0; s < count; s++) {
			JsonNode one = content.get("series").get(s);
			Double[] values = new Double[names.length];
			for (int i = 0; i < values.length; i++) {
				values[i] = one.get("values").get(i).asDouble();
			}
			XDDFChartData.Series series = data.addSeries(source, XDDFDataSourcesFactory.fromArray(values,
					chart.formatRange(new CellRangeAddress(1, names.length, s + 1, s + 1)), s + 1));
			series.setTitle(one.get("name").asString(), chart.setSheetTitle(one.get("name").asString(), s + 1));
			if (kind.equals("pie")) {
				for (int i = 0; i < names.length; i++) {
					series.getDataPoint(i).setFillProperties(solid(palette.get(i % palette.size()).asString()));
				}
			}
			else if (kind.equals("line")) {
				String color = palette.get(s % palette.size()).asString();
				// 선 굵기는 2다. 점은 PowerPoint 기본 크기의 채운 원이다
				XDDFLineProperties line = new XDDFLineProperties(solid(color));
				line.setWidth(2 * PT);
				series.setLineProperties(line);
				XDDFLineChartData.Series points = (XDDFLineChartData.Series) series;
				points.setSmooth(false);
				points.setMarkerStyle(MarkerStyle.CIRCLE);
				CTShapeProperties marker = points.getCTLineSer().getMarker().addNewSpPr();
				marker.addNewSolidFill().addNewSrgbClr().setVal(rgb(color));
				marker.addNewLn().addNewNoFill();
			}
			else {
				series.setFillProperties(solid(palette.get(s % palette.size()).asString()));
			}
		}
		chart.plot(data);
		if (content.hasNonNull("title") && !content.get("title").asString().isEmpty()) {
			chart.setTitleText(content.get("title").asString());
			chart.setTitleOverlay(false);
		}
		else {
			chart.setAutoTitleDeleted(true);
		}
		if (style.path("showLegend").asBoolean(true)) {
			chart.getOrAddLegend().setPosition(LegendPosition.BOTTOM);
		}
		if (style.path("showValues").asBoolean(false)) {
			CTPlotArea plot = chart.getCTChart().getPlotArea();
			CTDLbls labels = kind.equals("pie") ? plot.getPieChartArray(0).addNewDLbls()
					: kind.equals("bar") ? plot.getBarChartArray(0).addNewDLbls() : plot.getLineChartArray(0).addNewDLbls();
			labels.addNewShowLegendKey().setVal(false);
			// 원은 퍼센트, 막대와 선은 값을 적는다
			labels.addNewShowVal().setVal(!kind.equals("pie"));
			labels.addNewShowCatName().setVal(false);
			labels.addNewShowSerName().setVal(false);
			labels.addNewShowPercent().setVal(kind.equals("pie"));
			labels.addNewShowBubbleSize().setVal(false);
		}
		// 차트 글자의 글꼴과 크기, 색
		CTTextBody text = chart.getCTChartSpace().addNewTxPr();
		text.addNewBodyPr();
		text.addNewLstStyle();
		CTTextCharacterProperties font = text.addNewP().addNewPPr().addNewDefRPr();
		font.setSz((int) Math.round(style.get("fontSize").asDouble() * PT * 100));
		font.addNewLatin().setTypeface(style.get("fontFamily").asString());
		font.addNewEa().setTypeface(style.get("fontFamily").asString());
		font.addNewSolidFill().addNewSrgbClr().setVal(rgb(style.get("color").asString()));
	}

	private static XDDFSolidFillProperties solid(String hex) {
		return new XDDFSolidFillProperties(XDDFColor.from(rgb(hex)));
	}

	// 열 너비와 행 높이를 합이 1인 비율로 바꾼다. 값이 없으면 똑같이 나눈다
	private static List<Double> ratios(JsonNode sizes, int count) {
		List<Double> ratios = new ArrayList<>();
		double total = 0;
		for (int i = 0; i < count; i++) {
			double value = sizes == null || sizes.isNull() ? 1 : sizes.get(i).asDouble();
			ratios.add(value);
			total += value;
		}
		double sum = total;
		return ratios.stream().map(value -> value / sum).toList();
	}

	private static void background(XMLSlideShow ppt, XSLFSlide slide, JsonNode background, Map<String, Image> images,
			double slideRatio) {
		String type = background.get("type").asString();
		Image image = type.equals("image") ? images.get(background.get("fileObjectId").asString()) : null;
		if (type.equals("image") && image == null) {
			return;
		}
		CTBackgroundProperties properties = ((CTSlide) slide.getXmlObject()).getCSld().addNewBg().addNewBgPr();
		switch (type) {
			case "color" -> properties.addNewSolidFill().addNewSrgbClr().setVal(rgb(background.get("color").asString()));
			case "gradient" -> gradient(properties.addNewGradFill(), background, 1);
			default -> {
				XSLFPictureData data = ppt.addPicture(image.bytes(), image.type());
				CTBlipFillProperties fill = properties.addNewBlipFill();
				fill.addNewBlip().setEmbed(slide.addRelation(null, XSLFRelation.IMAGES, data).getRelationship().getId());
				CTRelativeRect stretch = fill.addNewStretch().addNewFillRect();
				double imageRatio = (double) image.width() / image.height();
				boolean wider = imageRatio > slideRatio;
				int side = percent((1 - (wider ? slideRatio / imageRatio : imageRatio / slideRatio)) / 2);
				if (!background.path("fit").asString("cover").equals("contain")) {
					CTRelativeRect crop = fill.addNewSrcRect();
					if (wider) {
						crop.setL(side);
						crop.setR(side);
					}
					else {
						crop.setT(side);
						crop.setB(side);
					}
				}
				else if (wider) {
					stretch.setT(side);
					stretch.setB(side);
				}
				else {
					stretch.setL(side);
					stretch.setR(side);
				}
			}
		}
		// 배경 속성은 효과 목록이 비어 있어도 있어야 한다
		properties.addNewEffectLst();
	}

	private static void notes(XMLSlideShow ppt, XSLFSlide slide, String text) {
		XSLFNotes notes = ppt.getNotesSlide(slide);
		// POI가 옮긴 머리글, 날짜, 바닥글, 쪽 번호 자리는 필드가 깨져 PowerPoint가 열지 못하므로 슬라이드 그림과 본문만 남긴다
		for (XSLFShape shape : new ArrayList<>(notes.getShapes())) {
			if (shape instanceof XSLFTextShape placeholder && placeholder.getTextType() != Placeholder.BODY
					&& placeholder.getTextType() != Placeholder.SLIDE_IMAGE) {
				notes.removeShape(placeholder);
			}
		}
		for (XSLFTextShape shape : notes.getPlaceholders()) {
			if (shape.getTextType() == Placeholder.BODY) {
				shape.setText(text);
				return;
			}
		}
	}

	// 옮기지 못한 요소와 이미지는 같은 자리와 크기에 회색 상자와 안내 글을 둔다
	private static void placeholder(XSLFSlide slide, JsonNode element, String label) {
		XSLFAutoShape box = slide.createAutoShape();
		box.setShapeType(ShapeType.RECT);
		place(box, element);
		box.setFillColor(new Color(0xF4, 0xF6, 0xF8));
		box.setLineColor(new Color(0xAA, 0xB2, 0xBD));
		box.setLineWidth(0.75);
		box.setLineDash(LineDash.DASH);
		box.setVerticalAlignment(VerticalAlignment.MIDDLE);
		XSLFTextParagraph paragraph = box.getTextParagraphs().isEmpty() ? box.addNewTextParagraph()
				: box.getTextParagraphs().get(0);
		paragraph.setTextAlign(TextAlign.CENTER);
		XSLFTextRun run = paragraph.addNewTextRun();
		run.setText(label);
		run.setFontSize(10d);
		run.setFontColor(new Color(0x6B, 0x74, 0x80));
	}

	// 위치, 크기, 회전, 뒤집기, 그림자. 투명도는 요소마다 색에 담는다
	private static void common(XSLFSimpleShape shape, JsonNode element) {
		JsonNode style = element.get("style");
		place(shape, element);
		// 글상자는 화면처럼 뒤집지 않는다
		if (!element.get("type").asString().equals("text")) {
			shape.setFlipHorizontal(flag(style, "flipX"));
			shape.setFlipVertical(flag(style, "flipY"));
		}
		if (!style.has("shadow")) {
			return;
		}
		JsonNode shadow = style.get("shadow");
		CTShapeProperties properties = properties(shape);
		CTOuterShadowEffect effect = (properties.isSetEffectLst() ? properties.getEffectLst() : properties.addNewEffectLst())
			.addNewOuterShdw();
		double x = shadow.get("offsetX").asDouble();
		double y = shadow.get("offsetY").asDouble();
		effect.setBlurRad(emu(shadow.get("blur").asDouble()));
		effect.setDist(emu(Math.hypot(x, y)));
		effect.setDir((int) Math.round((Math.toDegrees(Math.atan2(y, x)) + 360) % 360 * 60000));
		effect.setRotWithShape(false);
		CTSRgbColor color = effect.addNewSrgbClr();
		color.setVal(rgb(shadow.get("color").asString()));
		color.addNewAlpha().setVal(percent(shadow.get("opacity").asDouble() * opacity(style)));
	}

	// 위치와 크기, 회전. 쌓임 순서는 요소를 만드는 순서다
	private static void place(XSLFSimpleShape shape, JsonNode element) {
		JsonNode geometry = element.get("geometry");
		shape.setAnchor(new Rectangle2D.Double(geometry.get("x").asDouble() * PT, geometry.get("y").asDouble() * PT,
				geometry.get("width").asDouble() * PT, geometry.get("height").asDouble() * PT));
		double rotation = geometry.path("rotation").asDouble(0);
		if (rotation != 0) {
			// PowerPoint가 쓰는 0도 이상 360도 미만 값으로 맞춘다
			shape.setRotation(((rotation % 360) + 360) % 360);
		}
	}

	private static CTShapeProperties properties(XSLFSimpleShape shape) {
		return switch (shape.getXmlObject()) {
			case CTPicture picture -> picture.getSpPr();
			case CTConnector connector -> connector.getSpPr();
			default -> ((CTShape) shape.getXmlObject()).getSpPr();
		};
	}

	private static boolean flag(JsonNode node, String name) {
		return node != null && node.path(name).asBoolean(false);
	}

	private static double opacity(JsonNode style) {
		return style.path("opacity").asDouble(1);
	}

	private static Color color(String hex, double opacity) {
		Color color = Color.decode(hex);
		return new Color(color.getRed(), color.getGreen(), color.getBlue(), (int) Math.round(opacity * 255));
	}

	private static byte[] rgb(String hex) {
		Color color = Color.decode(hex);
		return new byte[] { (byte) color.getRed(), (byte) color.getGreen(), (byte) color.getBlue() };
	}

	private static int percent(double ratio) {
		return (int) Math.round(ratio * 100000);
	}

	// 캔버스 단위를 EMU로 바꾼다
	private static long emu(double px) {
		return Math.round(px * PT * EMU_PER_PT);
	}

}
