package com.teamplespace.presentation.export;

import java.awt.Color;
import java.awt.Dimension;
import java.awt.geom.Rectangle2D;
import java.io.IOException;
import java.io.OutputStream;
import java.util.Map;

import org.apache.poi.common.usermodel.fonts.FontGroup;
import org.apache.poi.sl.usermodel.Insets2D;
import org.apache.poi.sl.usermodel.PictureData.PictureType;
import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.sl.usermodel.StrokeStyle.LineDash;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.sl.usermodel.TextShape.TextAutofit;
import org.apache.poi.sl.usermodel.VerticalAlignment;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSimpleShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTextParagraph;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.openxmlformats.schemas.drawingml.x2006.main.CTGradientFillProperties;
import org.openxmlformats.schemas.drawingml.x2006.main.CTGradientStop;
import org.openxmlformats.schemas.drawingml.x2006.main.CTPresetGeometry2D;
import org.openxmlformats.schemas.drawingml.x2006.main.CTRelativeRect;
import org.openxmlformats.schemas.drawingml.x2006.main.CTShapeProperties;
import org.openxmlformats.schemas.presentationml.x2006.main.CTPicture;
import org.openxmlformats.schemas.presentationml.x2006.main.CTShape;

import tools.jackson.databind.JsonNode;

// 발표 문서를 PowerPoint에서 고칠 수 있는 PPTX로 만든다. 캔버스 1px을 0.75pt로 옮긴다
// 편집기 고도화 전 문서 형식만 옮기고 그 뒤에 더해진 요소는 자리 표시로 두며 속성은 무시한다
final class PptxExport {

	record Image(byte[] bytes, PictureType type) {
	}

	static final double PT = 0.75;

	static final String IMAGE_FAILED = "이미지를 불러오지 못했어요";

	static final String NOT_SUPPORTED = "아직 파일에 옮기지 못하는 요소예요";

	// PowerPoint는 굵기를 숫자로 받지 못해 보통과 굵게 외의 굵기는 글꼴 이름으로 고른다
	private static final Map<Integer, String> WEIGHT_NAMES = Map.of(100, "Thin", 200, "ExtraLight", 300, "Light", 500,
			"Medium", 600, "SemiBold", 800, "ExtraBold", 900, "Black");

	private PptxExport() {
	}

	// 슬라이드와 요소는 문서의 순서와 쌓임 순서로 이미 정렬돼 있다. 이미지는 읽은 것만 받는다
	static void write(JsonNode presentation, Map<String, Image> images, OutputStream out) throws IOException {
		try (XMLSlideShow ppt = new XMLSlideShow()) {
			JsonNode canvas = presentation.get("canvas");
			ppt.setPageSize(new Dimension((int) Math.round(canvas.get("width").asDouble() * PT),
					(int) Math.round(canvas.get("height").asDouble() * PT)));
			for (JsonNode slide : presentation.get("slides")) {
				XSLFSlide target = ppt.createSlide();
				for (JsonNode element : slide.get("elements")) {
					switch (element.get("type").asString()) {
						case "text" -> text(target, element);
						case "shape" -> shape(target, element);
						case "image" -> image(ppt, target, element,
								images.get(element.get("content").get("fileObjectId").asString()));
						default -> placeholder(target, element, NOT_SUPPORTED);
					}
				}
			}
			ppt.write(out);
		}
	}

	// 개행마다 문단을 나누고 줄 간격은 포인트로 고정한다
	private static void text(XSLFSlide slide, JsonNode element) {
		JsonNode style = element.get("style");
		XSLFTextShape box = slide.createTextBox();
		place(box, element);
		box.setWordWrap(true);
		box.setTextAutofit(TextAutofit.NONE);
		box.setInsets(new Insets2D(0, 0, 0, 0));
		double size = style.get("fontSize").asDouble() * PT;
		int weight = style.get("fontWeight").asInt();
		String family = style.get("fontFamily").asString();
		String font = WEIGHT_NAMES.containsKey(weight) ? family + " " + WEIGHT_NAMES.get(weight) : family;
		String[] lines = element.get("content").get("text").asString().split("\n", -1);
		for (int index = 0; index < lines.length; index++) {
			XSLFTextParagraph paragraph = index == 0 ? box.getTextParagraphs().get(0) : box.addNewTextParagraph();
			paragraph.setTextAlign(TextAlign.valueOf(style.get("align").asString().toUpperCase()));
			// 음수는 배수가 아니라 포인트 고정 줄 간격이다
			paragraph.setLineSpacing(-style.get("lineHeight").asDouble() * size);
			paragraph.setSpaceBefore(0d);
			paragraph.setSpaceAfter(0d);
			// 빈 줄에도 글자 묶음을 두어 줄 높이가 글자 크기를 따르게 한다
			XSLFTextRun run = paragraph.getTextRuns().isEmpty() ? paragraph.addNewTextRun() : paragraph.getTextRuns().get(0);
			run.setText(lines[index]);
			run.setFontFamily(font, FontGroup.LATIN);
			run.setFontFamily(font, FontGroup.EAST_ASIAN);
			run.setFontSize(size);
			run.setBold(weight == 700);
			run.setFontColor(Color.decode(style.get("color").asString()));
		}
	}

	private static void shape(XSLFSlide slide, JsonNode element) {
		JsonNode style = element.get("style");
		String kind = element.get("content").get("shape").asString();
		if (!kind.equals("rect") && !kind.equals("ellipse")) {
			placeholder(slide, element, NOT_SUPPORTED);
			return;
		}
		double radius = style.path("cornerRadius").asDouble(0);
		XSLFAutoShape shape = slide.createAutoShape();
		shape.setShapeType(kind.equals("ellipse") ? ShapeType.ELLIPSE : radius > 0 ? ShapeType.ROUND_RECT : ShapeType.RECT);
		place(shape, element);
		CTShapeProperties properties = ((CTShape) shape.getXmlObject()).getSpPr();
		if (shape.getShapeType() == ShapeType.ROUND_RECT) {
			// 둥근 모서리는 짧은 변에 대한 비율로 적고 화면처럼 짧은 변의 절반에서 멈춘다
			JsonNode geometry = element.get("geometry");
			double shorter = Math.min(geometry.get("width").asDouble(), geometry.get("height").asDouble());
			CTPresetGeometry2D preset = properties.getPrstGeom();
			var guide = (preset.isSetAvLst() ? preset.getAvLst() : preset.addNewAvLst()).addNewGd();
			guide.setName("adj");
			guide.setFmla("val " + Math.min(50000, Math.round(radius / shorter * 100000)));
		}
		if (style.has("gradient")) {
			gradient(properties.isSetGradFill() ? properties.getGradFill() : properties.addNewGradFill(), style.get("gradient"));
		}
		else {
			shape.setFillColor(style.path("fill").isString() ? Color.decode(style.get("fill").asString()) : null);
		}
		if (!style.path("stroke").isString() || style.path("strokeWidth").asDouble(0) <= 0) {
			shape.setLineColor(null);
		}
		else {
			shape.setLineColor(Color.decode(style.get("stroke").asString()));
			shape.setLineWidth(style.get("strokeWidth").asDouble() * PT);
		}
	}

	// 화면은 CSS처럼 위가 0도이고 시계 방향이다. PowerPoint는 오른쪽이 0도라 90도를 뺀다
	private static void gradient(CTGradientFillProperties fill, JsonNode gradient) {
		fill.setRotWithShape(true);
		var stops = fill.addNewGsLst();
		CTGradientStop start = stops.addNewGs();
		start.setPos(0);
		start.addNewSrgbClr().setVal(rgb(gradient.get("startColor").asString()));
		CTGradientStop end = stops.addNewGs();
		end.setPos(100000);
		end.addNewSrgbClr().setVal(rgb(gradient.get("endColor").asString()));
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
		place(picture, element);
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

	private static byte[] rgb(String hex) {
		Color color = Color.decode(hex);
		return new byte[] { (byte) color.getRed(), (byte) color.getGreen(), (byte) color.getBlue() };
	}

	private static int percent(double ratio) {
		return (int) Math.round(ratio * 100000);
	}

}
