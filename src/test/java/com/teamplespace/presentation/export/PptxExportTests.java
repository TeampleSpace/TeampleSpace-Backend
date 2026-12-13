package com.teamplespace.presentation.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.apache.poi.sl.usermodel.AutoNumberingScheme;
import org.apache.poi.sl.usermodel.LineDecoration.DecorationShape;
import org.apache.poi.sl.usermodel.LineDecoration.DecorationSize;
import org.apache.poi.sl.usermodel.PictureData.PictureType;
import org.apache.poi.sl.usermodel.Placeholder;
import org.apache.poi.sl.usermodel.ShapeType;
import org.apache.poi.sl.usermodel.StrokeStyle.LineCap;
import org.apache.poi.sl.usermodel.StrokeStyle.LineDash;
import org.apache.poi.sl.usermodel.TextParagraph.TextAlign;
import org.apache.poi.sl.usermodel.VerticalAlignment;
import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.apache.poi.xslf.usermodel.XSLFConnectorShape;
import org.apache.poi.xslf.usermodel.XSLFFreeformShape;
import org.apache.poi.xslf.usermodel.XSLFPictureShape;
import org.apache.poi.xslf.usermodel.XSLFSlide;
import org.apache.poi.xslf.usermodel.XSLFTable;
import org.apache.poi.xslf.usermodel.XSLFTextRun;
import org.apache.poi.xslf.usermodel.XSLFTextShape;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.openxmlformats.schemas.presentationml.x2006.main.CTSlide;

import com.teamplespace.materials.service.UploadService;
import com.teamplespace.materials.service.UploadService.StoredFile;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PptxExportTests {

	private final JsonMapper json = JsonMapper.builder().build();

	@TempDir
	Path folder;

	@Test
	void unknownElementsAndMissingImagesBecomePlaceholders() throws Exception {
		JsonNode document = json.readTree("""
				{"canvas":{"width":1280,"height":720},"slides":[
				  {"elements":[
				    {"type":"video","geometry":{"x":10,"y":20,"width":100,"height":50,"rotation":-30,"z":1},"content":{}},
				    {"type":"image","geometry":{"x":0,"y":0,"width":80,"height":40,"rotation":0,"z":2},
				     "content":{"fileObjectId":"gone","alt":"사라진 그림"},"style":{}}]},
				  {"elements":[]}]}
				""");
		var out = new ByteArrayOutputStream();
		PptxExport.write(document, Map.of(), Map.of(), out);
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(out.toByteArray()))) {
			assertThat(ppt.getSlides()).hasSize(2);
			var shapes = ppt.getSlides().get(0).getShapes();
			assertThat(shapes).hasSize(2);
			assertThat(((XSLFAutoShape) shapes.get(0)).getText()).isEqualTo(PptxExport.NOT_SUPPORTED);
			assertThat(((XSLFAutoShape) shapes.get(0)).getRotation()).isEqualTo(330);
			assertThat(shapes.get(0).getAnchor().getX()).isEqualTo(7.5);
			assertThat(((XSLFAutoShape) shapes.get(1)).getText()).isEqualTo("이미지를 불러오지 못했어요");
			assertThat(ppt.getSlides().get(1).getShapes()).isEmpty();
		}
	}

	@Test
	void newElementsAndPropertiesAreWrittenAsEditableShapes() throws Exception {
		JsonNode document = json.readTree("""
				{"canvas":{"width":1280,"height":720},"slides":[
				  {"id":"s1","background":{"type":"gradient","startColor":"#285BDD","endColor":"#E8611F","angle":180},"elements":[
				    {"type":"text","geometry":{"x":0,"y":0,"width":400,"height":100,"rotation":0,"z":1},
				     "content":{"text":"가나다\\n라마","ranges":[{"start":0,"end":1,"bold":true},
				       {"start":1,"end":2,"italic":true,"color":"#FF0000"},{"start":4,"end":5,"underline":true,"strike":true}]},
				     "style":{"fontFamily":"Pretendard","fontSize":20,"fontWeight":400,"color":"#141820","align":"left","lineHeight":1.4,
				       "list":"number","verticalAlign":"middle","letterSpacing":0.1,"opacity":0.5,"flipX":true,"flipY":true,
				       "shadow":{"color":"#000000","blur":8,"offsetX":0,"offsetY":4,"opacity":0.4}}},
				    {"type":"shape","geometry":{"x":100,"y":100,"width":200,"height":40,"rotation":30,"z":2},"content":{"shape":"line"},
				     "style":{"fill":null,"stroke":"#141820","strokeWidth":2,"strokeDash":"dash","lineEnd":"arrow"}},
				    {"type":"shape","geometry":{"x":0,"y":0,"width":100,"height":100,"rotation":0,"z":3},"content":{"shape":"triangle"},
				     "style":{"fill":"#285BDD","stroke":null,"strokeWidth":0}},
				    {"type":"shape","geometry":{"x":0,"y":0,"width":100,"height":100,"rotation":0,"z":4},
				     "content":{"shape":"star","points":6,"innerRatio":0.4},"style":{"fill":"#285BDD","stroke":null,"strokeWidth":0}},
				    {"type":"shape","geometry":{"x":0,"y":0,"width":100,"height":100,"rotation":0,"z":5},"content":{"shape":"polygon"},
				     "style":{"fill":"#285BDD","stroke":"#141820","strokeWidth":1,"strokeDash":"dot"}},
				    {"type":"shape","geometry":{"x":0,"y":0,"width":200,"height":100,"rotation":0,"z":6},"content":{"shape":"bubble"},
				     "style":{"fill":"#285BDD","stroke":null,"strokeWidth":0,"cornerRadius":10,"flipX":true,"opacity":0.5}},
				    {"type":"image","geometry":{"x":0,"y":0,"width":80,"height":40,"rotation":0,"z":7},
				     "content":{"fileObjectId":"wide","alt":"넓은 그림"},"style":{"opacity":0.5,"flipY":true}}]},
				  {"id":"s2","background":{"type":"image","fileObjectId":"wide","url":"/x"},"elements":[]},
				  {"id":"s3","background":{"type":"image","fileObjectId":"wide","url":"/x","fit":"contain"},"elements":[]}]}
				""");
		var picture = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(400, 100, BufferedImage.TYPE_INT_RGB), "png", picture);
		var images = Map.of("wide", new PptxExport.Image(picture.toByteArray(), PictureType.PNG, 400, 100));
		var out = new ByteArrayOutputStream();
		PptxExport.write(document, images, Map.of("s1", "키워드: 목표, 일정\n전환: 다음은 역할입니다"), out);
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(out.toByteArray()))) {
			XSLFSlide first = ppt.getSlides().get(0);
			var shapes = first.getShapes();

			XSLFTextShape box = (XSLFTextShape) shapes.get(0);
			assertThat(box.getVerticalAlignment()).isEqualTo(VerticalAlignment.MIDDLE);
			// 글상자는 저장된 뒤집기 값을 무시한다
			assertThat(box.getFlipHorizontal()).isFalse();
			assertThat(box.getFlipVertical()).isFalse();
			var runs = box.getTextParagraphs().get(0).getTextRuns();
			assertThat(runs).extracting(XSLFTextRun::getRawText).containsExactly("가", "나", "다");
			assertThat(runs).extracting(XSLFTextRun::isBold).containsExactly(true, false, false);
			assertThat(runs).extracting(XSLFTextRun::isItalic).containsExactly(false, true, false);
			// 글자와 채우기 색의 투명도는 0에서 255로 담겨 50196이 된다
			assertThat(runs.get(1).getXmlObject().xmlText()).contains("FF0000").contains("<a:alpha val=\"50196\"/>");
			assertThat(runs.get(0).getCharacterSpacing()).isCloseTo(1.5, org.assertj.core.data.Offset.offset(0.01));
			var second = box.getTextParagraphs().get(1).getTextRuns();
			assertThat(second).extracting(XSLFTextRun::getRawText).containsExactly("라", "마");
			assertThat(second.get(0).isUnderlined()).isTrue();
			assertThat(second.get(0).isStrikethrough()).isTrue();
			assertThat(second.get(1).isUnderlined()).isFalse();
			assertThat(box.getTextParagraphs().get(1).getAutoNumberingScheme()).isEqualTo(AutoNumberingScheme.arabicPeriod);
			assertThat(box.getXmlObject().xmlText()).contains("outerShdw").contains("dist=\"38100\"").contains("dir=\"5400000\"")
				.contains("<a:alpha val=\"20000\"/>");

			// 선은 PowerPoint처럼 연결선 도형이다
			XSLFConnectorShape line = (XSLFConnectorShape) shapes.get(1);
			assertThat(line.getShapeType()).isEqualTo(ShapeType.LINE);
			assertThat(line.getAnchor()).isEqualTo(new java.awt.geom.Rectangle2D.Double(75, 90, 150, 0));
			assertThat(line.getRotation()).isEqualTo(30);
			assertThat(line.getLineTailDecoration()).isEqualTo(DecorationShape.TRIANGLE);
			assertThat(line.getLineHeadDecoration()).isNotEqualTo(DecorationShape.TRIANGLE);
			assertThat(line.getLineDash()).isEqualTo(LineDash.DASH);
			assertThat(((XSLFAutoShape) shapes.get(2)).getShapeType()).isEqualTo(ShapeType.TRIANGLE);
			// 별은 꼭짓점 12개, 다각형은 기본 6개다
			assertThat(shapes.get(3).getXmlObject().xmlText().split("<a:lnTo>", -1)).hasSize(12);
			assertThat(shapes.get(4).getXmlObject().xmlText().split("<a:lnTo>", -1)).hasSize(6);
			assertThat(((XSLFFreeformShape) shapes.get(4)).getLineDash()).isEqualTo(LineDash.SYS_DOT);
			XSLFAutoShape bubble = (XSLFAutoShape) shapes.get(5);
			assertThat(bubble.getShapeType()).isEqualTo(ShapeType.WEDGE_ROUND_RECT_CALLOUT);
			assertThat(bubble.getFlipHorizontal()).isTrue();
			// 몸통은 위 80%이고 꼬리 끝은 너비의 1/6, 아랫변이다. 반경 10은 몸통 높이 80의 12.5%다
			assertThat(bubble.getAnchor()).isEqualTo(new Rectangle2D.Double(0, 0, 150, 60));
			assertThat(bubble.getXmlObject().xmlText()).contains("name=\"adj1\"").contains("fmla=\"val -33333\"")
				.contains("name=\"adj2\"").contains("fmla=\"val 75000\"").contains("name=\"adj3\"").contains("fmla=\"val 12500\"")
				.contains("<a:alpha val=\"50196\"/>");
			XSLFPictureShape image = (XSLFPictureShape) shapes.get(6);
			assertThat(image.getFlipVertical()).isTrue();
			assertThat(image.getXmlObject().xmlText()).contains("alphaModFix amt=\"50000\"");

			assertThat(((CTSlide) first.getXmlObject()).getCSld().getBg().getBgPr().getGradFill().getLin().getAng())
				.isEqualTo(5400000);
			assertThat(((XSLFTextShape) first.getNotes().getPlaceholder(Placeholder.BODY)).getText())
				.isEqualTo("키워드: 목표, 일정\n전환: 다음은 역할입니다");
			// 노트에는 슬라이드 그림과 본문 자리만 두고 필드가 깨진 글 묶음을 남기지 않는다
			assertThat(first.getNotes().getPlaceholders()).extracting(XSLFTextShape::getTextType)
				.containsExactly(Placeholder.SLIDE_IMAGE, Placeholder.BODY);
			assertThat(first.getNotes().getXmlObject().xmlText()).doesNotContainPattern("<a:r [^>]*type=");
			assertThat(ppt.getSlides().get(1).getNotes()).isNull();
			// 4:1 그림을 16:9에 cover로 채우면 양옆을 잘라 내고 contain이면 위아래를 비운다
			var cover = ((CTSlide) ppt.getSlides().get(1).getXmlObject()).getCSld().getBg().getBgPr().getBlipFill();
			assertThat(List.of(cover.getSrcRect().getL(), cover.getSrcRect().getR())).containsExactly(27778, 27778);
			var contain = ((CTSlide) ppt.getSlides().get(2).getXmlObject()).getCSld().getBg().getBgPr().getBlipFill();
			assertThat(contain.isSetSrcRect()).isFalse();
			assertThat(List.of(contain.getStretch().getFillRect().getT(), contain.getStretch().getFillRect().getB()))
				.containsExactly(27778, 27778);
			assertThat(ppt.getPictureData()).hasSize(1);
		}
	}

	// 표와 차트는 고칠 수 있는 표와 차트가 된다. 테두리는 상자 안쪽에 보이고 서식 구간은 줄과 목록 항목, 이모지 쌍을 걸쳐도 맞게 나뉜다
	@Test
	void tablesChartsAndDrawingRulesFollowTheScreen() throws Exception {
		JsonNode document = json.readTree("""
				{"canvas":{"width":1280,"height":720},"slides":[{"id":"s1","elements":[
				  {"type":"text","geometry":{"x":0,"y":0,"width":400,"height":100,"rotation":0,"z":1},
				   "content":{"text":"가\\uD83D\\uDE00나\\n다","ranges":[{"start":2,"end":4,"bold":true}]},
				   "style":{"fontFamily":"Pretendard","fontSize":20,"fontWeight":400,"color":"#141820","align":"left","lineHeight":1.4,
				     "list":"none","verticalAlign":"top"}},
				  {"type":"text","geometry":{"x":0,"y":0,"width":400,"height":400,"rotation":0,"z":2},
				   "content":{"text":"1\\n2\\n3\\n4\\n5\\n6\\n7\\n8\\n9\\n10","ranges":[{"start":0,"end":3,"bold":true}]},
				   "style":{"fontFamily":"Pretendard","fontSize":20,"fontWeight":400,"color":"#141820","align":"left","lineHeight":1.4,
				     "list":"number","verticalAlign":"top"}},
				  {"type":"shape","geometry":{"x":0,"y":0,"width":200,"height":100,"rotation":0,"z":3},"content":{"shape":"rect"},
				   "style":{"fill":"#285BDD","stroke":"#141820","strokeWidth":10,"strokeDash":"dash","cornerRadius":20}},
				  {"type":"shape","geometry":{"x":0,"y":0,"width":200,"height":40,"rotation":0,"z":4},"content":{"shape":"line"},
				   "style":{"fill":null,"stroke":"#141820","strokeWidth":10,"lineStart":"arrow"}},
				  {"type":"table","geometry":{"x":0,"y":0,"width":402,"height":202,"rotation":0,"z":5},
				   "content":{"cells":[[{"text":"역할"},{"text":"담당"}],[{"text":"조사"},{"text":"김","fill":null,"align":"right"}]],
				     "columnWidths":[3,1],"rowHeights":[1,1],"headerRow":true},
				   "style":{"fontFamily":"Pretendard","fontSize":20,"color":"#141820","borderColor":"#D5DAE1","borderWidth":2,
				     "fill":"#FFFFFF","headerFill":"#285BDD","headerColor":"#FFFFFF","align":"left","verticalAlign":"middle"}},
				  {"type":"chart","geometry":{"x":0,"y":0,"width":400,"height":300,"rotation":0,"z":6},
				   "content":{"kind":"bar","title":"응답","categories":["1주","2주"],
				     "series":[{"name":"찬성","values":[1,2]},{"name":"반대","values":[3,-1]}]},
				   "style":{"fontFamily":"Pretendard","fontSize":18,"color":"#141820","palette":["#285BDD","#E8611F"],
				     "showLegend":true,"showValues":true}},
				  {"type":"chart","geometry":{"x":0,"y":0,"width":400,"height":300,"rotation":0,"z":7},
				   "content":{"kind":"pie","categories":["가","나"],"series":[{"name":"","values":[1,3]}]},
				   "style":{"fontFamily":"Pretendard","fontSize":18,"color":"#141820","palette":["#285BDD","#E8611F"],
				     "showLegend":false,"showValues":true}}]}]}
				""");
		var out = new ByteArrayOutputStream();
		PptxExport.write(document, Map.of(), Map.of(), out);
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(out.toByteArray()))) {
			var shapes = ppt.getSlides().get(0).getShapes();
			// 이모지 쌍 가운데의 경계는 쌍 뒤로 옮긴다
			var emoji = ((XSLFTextShape) shapes.get(0)).getTextParagraphs().get(0).getTextRuns();
			assertThat(emoji).extracting(XSLFTextRun::getRawText).containsExactly("가\uD83D\uDE00", "나");
			assertThat(emoji).extracting(XSLFTextRun::isBold).containsExactly(false, true);
			// 구간은 목록 두 항목에 걸쳐 이어지고 번호가 10개면 들여쓰기는 글자 크기의 2배다
			var items = ((XSLFTextShape) shapes.get(1)).getTextParagraphs();
			assertThat(items.subList(0, 3)).extracting(item -> item.getTextRuns().get(0).isBold()).containsExactly(true, true, false);
			assertThat(items.get(0).getLeftMargin()).isEqualTo(30);
			// 테두리 10은 상자를 5씩 들여 긋고 외곽선 반경은 20에서 5를 뺀 15다
			XSLFAutoShape rect = (XSLFAutoShape) shapes.get(2);
			assertThat(rect.getAnchor()).isEqualTo(new Rectangle2D.Double(3.75, 3.75, 142.5, 67.5));
			assertThat(rect.getLineWidth()).isEqualTo(7.5);
			assertThat(rect.getLineCap()).isEqualTo(LineCap.FLAT);
			assertThat(rect.getXmlObject().xmlText()).contains("fmla=\"val 16667\"");
			// 선은 굵기를 줄이지 않고 화살촉은 중간 크기다
			XSLFConnectorShape line = (XSLFConnectorShape) shapes.get(3);
			assertThat(line.getLineWidth()).isEqualTo(7.5);
			assertThat(line.getLineHeadWidth()).isEqualTo(DecorationSize.MEDIUM);
			// 표는 테두리 2의 절반만큼 들이고 열은 3대1이다. 머리글 행은 굵게, 셀 여백은 좌우 12, 상하 8이다
			XSLFTable table = (XSLFTable) shapes.get(4);
			assertThat(table.getAnchor()).isEqualTo(new Rectangle2D.Double(0.75, 0.75, 300, 150));
			assertThat(table.getColumnWidth(0)).isEqualTo(225);
			assertThat(table.getCell(0, 0).getTextParagraphs().get(0).getTextRuns().get(0).isBold()).isTrue();
			assertThat(table.getCell(1, 0).getTextParagraphs().get(0).getTextRuns().get(0).isBold()).isFalse();
			assertThat(table.getCell(1, 0).getXmlObject().xmlText()).contains("marL=\"114300\"").contains("marT=\"76200\"");
			assertThat(table.getCell(1, 1).getFillColor()).isNull();
			assertThat(table.getCell(1, 1).getTextParagraphs().get(0).getTextAlign()).isEqualTo(TextAlign.RIGHT);
			// 차트는 계열마다 값이 들어가고 원은 퍼센트를 적는다
			assertThat(ppt.getCharts()).hasSize(2);
			String bar = ppt.getCharts().get(0).getCTChartSpace().xmlText();
			assertThat(bar).contains("<c:barChart>").contains("<c:gapWidth val=\"43\"/>").contains("찬성").contains("반대");
			assertThat(ppt.getCharts().get(0).getChartSeries().get(0).getSeriesCount()).isEqualTo(2);
			String pie = ppt.getCharts().get(1).getCTChartSpace().xmlText();
			assertThat(pie).contains("<c:pieChart>").contains("<c:showPercent val=\"true\"/>").doesNotContain("<c:legend>");
		}
	}

	@Test
	void busyServerRefusesBeforeReadingTheDocument() {
		var export = new PresentationExport(null, null, null, 0, 1, 1, 0);
		assertThatThrownBy(() -> export.export(UUID.randomUUID(), UUID.randomUUID(), "pptx"))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
	}

	@Test
	void documentsWithTooManyPartsAreRefusedBeforeConversion() throws Exception {
		// 글상자는 1에 줄 2, 구간 1, 글자 100자마다 1을 더하고 별은 4, 다각형은 3이다. 그림자와 도형의 그라데이션은 1씩 더한다
		JsonNode document = json.readTree("""
				{"slides":[{"id":"a","elements":[{"type":"text","content":{"text":"가\\n나\\n다","ranges":[{"start":0,"end":1,"bold":true}]}},
				  {"type":"shape","content":{"shape":"rect"}},{"type":"shape","content":{"shape":"star"}},{"type":"shape","content":{"shape":"polygon"}},
				  {"type":"shape","style":{"shadow":{"blur":4},"gradient":{"angle":90}},"content":{"shape":"rect"}},
				  {"type":"image","style":{"shadow":{"blur":4},"gradient":{"angle":90}},"content":{}}]},
				  {"id":"b","elements":[{"type":"image","content":{}},{"type":"text","content":{"text":"%s"}}]}]}
				""".formatted("가".repeat(250)));
		PresentationExport.requireParts(document, Set.of(), 41);
		assertThatThrownBy(() -> PresentationExport.requireParts(document, Set.of(), 40))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
		// 발표자 노트가 있는 슬라이드는 10을 더 센다
		PresentationExport.requireParts(document, Set.of("a"), 51);
		assertThatThrownBy(() -> PresentationExport.requireParts(document, Set.of("a"), 50))
			.isInstanceOf(ApiException.class);

		// 표는 1에 칸 4개와 칸 글자 100자마다 1을 더한다
		JsonNode table = json.readTree("""
				{"slides":[{"elements":[{"type":"table","content":{"cells":[[{"text":"%s"},{"text":"%s"}],[{"text":"가"},{"text":""}]]}}]}]}
				""".formatted("가".repeat(150), "나".repeat(99)));
		PresentationExport.requireParts(table, Set.of(), 17);
		assertThatThrownBy(() -> PresentationExport.requireParts(table, Set.of(), 16))
			.isInstanceOf(ApiException.class);

		// 차트는 1에 10과 항목 3개 곱하기 계열 2개를 더한다
		JsonNode chart = json.readTree("""
				{"slides":[{"elements":[{"type":"chart","content":{"categories":["a","b","c"],"series":[{"values":[1,2,3]},{"values":[4,5,6]}]}}]}]}
				""");
		PresentationExport.requireParts(chart, Set.of(), 27);
		assertThatThrownBy(() -> PresentationExport.requireParts(chart, Set.of(), 26))
			.isInstanceOf(ApiException.class);

		// 빈 슬라이드도 한 장을 10으로 센다
		JsonNode empty = json.readTree("{\"slides\":[" + String.join(",", java.util.Collections.nCopies(8, "{\"elements\":[]}")) + "]}");
		PresentationExport.requireParts(empty, Set.of(), 80);
		assertThatThrownBy(() -> PresentationExport.requireParts(empty, Set.of(), 79))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
	}

	@Test
	void fileNamesDropCharactersFileSystemsRefuse() {
		assertThat(PresentationExport.fileName("발표: 최종/본?")).isEqualTo("발표_ 최종_본_");
		assertThat(PresentationExport.fileName("  ")).isEqualTo("presentation");
	}

	@Test
	void failedExportLeavesNoTemporaryFile() throws Exception {
		long before = exportFiles();
		assertThatThrownBy(() -> PresentationExport.temporary("pptx", out -> {
			out.write(1);
			throw new IOException("중간에 실패");
		})).isInstanceOf(java.io.UncheckedIOException.class);
		assertThatThrownBy(() -> PresentationExport.temporary("pptx", out -> {
			throw new IllegalStateException("깨진 문서");
		})).isInstanceOf(IllegalStateException.class);
		assertThat(exportFiles()).isEqualTo(before);
		Path made = PresentationExport.temporary("pptx", out -> out.write(7));
		assertThat(Files.readAllBytes(made)).containsExactly(7);
		Files.delete(made);
	}

	@Test
	void uploadedImagesAreReadWithoutTrustingThem() throws Exception {
		var picture = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", picture);
		byte[] png = picture.toByteArray();
		assertThat(PresentationExport.read(file("a.png", png, "image/png")).bytes()).isEqualTo(png);
		assertThat(PresentationExport.read(file("b.png", "PNG 아님".getBytes(StandardCharsets.UTF_8), "image/png"))).isNull();
		assertThat(PresentationExport.read(file("c.png", png, "image/svg+xml"))).isNull();

		// 투명한 WebP는 PNG로 바꿔 투명한 부분을 지킨다
		byte[] dot = HexFormat.of().parseHex("524946461a000000574542505650384c0d0000002f00000010071011118888fe0700");
		PptxExport.Image converted = PresentationExport.read(file("d.webp", dot, "image/webp"));
		assertThat(converted.type().name()).isEqualTo("PNG");
		assertThat(ImageIO.read(new ByteArrayInputStream(converted.bytes())).getWidth()).isEqualTo(1);
		PptxExport.Image half = PresentationExport.read(file("h.webp", HexFormat.of().parseHex(HALF_ALPHA_WEBP), "image/webp"));
		assertThat(half.type().name()).isEqualTo("PNG");
		BufferedImage kept = ImageIO.read(new ByteArrayInputStream(half.bytes()));
		assertThat(kept.getRGB(0, 0) >>> 24).isEqualTo(128);
		assertThat(kept.getRGB(12, 4) >>> 24).isEqualTo(255);

		// 투명한 부분이 없는 WebP는 JPEG로 바꾸고 색은 그대로다. 알파 채널이 있어도 모두 불투명하면 JPEG다
		for (String hex : List.of(OPAQUE_LOSSLESS_WEBP, OPAQUE_LOSSY_WEBP, LOSSY_64_WEBP)) {
			PptxExport.Image jpeg = PresentationExport.read(file("o.webp", HexFormat.of().parseHex(hex), "image/webp"));
			assertThat(jpeg.type().name()).isEqualTo("JPEG");
			BufferedImage back = ImageIO.read(new ByteArrayInputStream(jpeg.bytes()));
			int left = back.getWidth() / 4;
			int right = back.getWidth() * 3 / 4;
			int top = back.getHeight() / 4;
			int bottom = back.getHeight() * 3 / 4;
			assertThat(near(back.getRGB(left, top), 0xDC2828)).isTrue();
			assertThat(near(back.getRGB(right, top), 0x28B43C)).isTrue();
			assertThat(near(back.getRGB(left, bottom), 0x2846DC)).isTrue();
			assertThat(near(back.getRGB(right, bottom), 0xF0C81E)).isTrue();
		}

		// 머리에 적힌 크기가 상한을 넘으면 풀지 않는다
		byte[] huge = webpHeader(10000, 10000);
		try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(huge))) {
			var reader = ImageIO.getImageReaders(input).next();
			reader.setInput(input);
			assertThat((long) reader.getWidth(0) * reader.getHeight(0)).isGreaterThan(PresentationExport.WEBP_PIXELS_MAX);
		}
		assertThat(PresentationExport.read(file("e.webp", huge, "image/webp"))).isNull();
	}

	@Test
	void webpPastTheDecodeBudgetBecomesPlaceholders() throws Exception {
		var picture = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", picture);
		byte[] dot = HexFormat.of().parseHex("524946461a000000574542505650384c0d0000002f00000010071011118888fe0700");
		UUID actor = UUID.randomUUID();
		UUID project = UUID.randomUUID();
		UUID webp = UUID.randomUUID();
		UUID png = UUID.randomUUID();
		UploadService uploads = mock(UploadService.class);
		when(uploads.image(actor, project, webp)).thenReturn(file("w.webp", dot, "image/webp"));
		when(uploads.image(actor, project, png)).thenReturn(file("p.png", picture.toByteArray(), "image/png"));
		Set<String> ids = new LinkedHashSet<>(List.of(webp.toString(), png.toString()));

		// 예산이 0이면 WebP는 풀지 않고 자리 표시로 두고 다른 형식은 그대로 넣는다
		assertThat(new PresentationExport(null, uploads, null, 1, 1 << 20, 0, 0).images(actor, project, ids))
			.containsOnlyKeys(png.toString());
		assertThat(new PresentationExport(null, uploads, null, 1, 1 << 20, 10_000, 0).images(actor, project, ids))
			.containsOnlyKeys(webp.toString(), png.toString());
	}

	// 네 칸이 빨강, 초록, 파랑, 노랑인 16x16 WebP. 일반 인코더로 만들었다
	private static final String OPAQUE_LOSSLESS_WEBP = "5249464642000000574542505650384c350000002f0fc003001f202420fe57abec900d120810b2840b"
			+ "932010484c221a72d4f90f77815540986d34c9494ef2de6710d1ffd8f42bf80000";

	private static final String OPAQUE_LOSSY_WEBP = "524946464a00000057454250565038203e000000f001009d012a1000100000c01225a00274ba01f8"
			+ "00044c0000fee353fffb99bffe0cdffff6eddfffa9c7e9ddfdbe1ffef903ffef74ff35db8bfdca000000";

	// 같은 네 칸을 64x64 손실 WebP로 담았다. 3.12.0 판은 이 파일의 빨강과 파랑을 틀리게 풀었다
	private static final String LOSSY_64_WEBP = "524946468800000057454250565038207c0000005007009d012a400040003e31148842a22121180cfc"
			+ "00200304a0870018df31bfc83f003542b917e007ebb7fb1e70cd59ec07eb0677d83cfd0387c2ccaa8dddcfabdd2000fe3c20"
			+ "42d7a49df6c317695abf6a88521034bc62c4583d50016d0726e0fb59b357e0799461bb4c5e7345e21462a71267792f6a0001e6c000";

	// 같은 그림에서 왼쪽 위 한 점만 반투명하다
	private static final String HALF_ALPHA_WEBP = "524946464e000000574542505650384c410000002f0fc003102740a46d33ff70aaa6e3f882040284"
			+ "2ce1c224080408258a444a1510145db75cb45fc9568060906da4294c610af7fe822f10d1ffb86daa7bab02f80300";

	private static boolean near(int rgb, int expected) {
		for (int shift = 0; shift <= 16; shift += 8) {
			if (Math.abs((rgb >> shift & 0xff) - (expected >> shift & 0xff)) > 16) {
				return false;
			}
		}
		return true;
	}

	private StoredFile file(String name, byte[] bytes, String mime) throws IOException {
		return new StoredFile(Files.write(folder.resolve(name), bytes), mime, name);
	}

	// 무손실 WebP의 머리만 있는 파일. 가로와 세로는 머리에서 읽는다
	private static byte[] webpHeader(int width, int height) {
		ByteBuffer buffer = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN);
		buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(26).put("WEBP".getBytes(StandardCharsets.US_ASCII));
		buffer.put("VP8L".getBytes(StandardCharsets.US_ASCII)).putInt(13).put((byte) 0x2f);
		buffer.putInt((width - 1) | (height - 1) << 14);
		return buffer.array();
	}

	private static long exportFiles() throws IOException {
		try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
			return files.filter(path -> path.getFileName().toString().startsWith("teamplespace-export-")).count();
		}
	}

}
