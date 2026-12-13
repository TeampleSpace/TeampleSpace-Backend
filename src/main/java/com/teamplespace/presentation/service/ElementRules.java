package com.teamplespace.presentation.service;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Set;
import java.util.regex.Pattern;

import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 요소 종류별 내용과 스타일 검사. contracts/schemas/document.schema.json과 같은 규칙이다
final class ElementRules {

	private static final Pattern COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");

	private static final Pattern UUID_TEXT = Pattern.compile("^[0-9a-f]{8}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12}$");

	// 입력 상한. 글 길이는 글자 수로 센다
	static final int TEXT_MAX = 2000;
	static final int FONT_FAMILY_MAX = 100;
	static final int FONT_SIZE_MAX = 400;
	static final int ALT_MAX = 255;
	static final int ELEMENTS_PER_SLIDE = 200;
	static final int RANGES_MAX = 200;
	static final int TABLE_ROWS_MAX = 20;
	static final int TABLE_COLUMNS_MAX = 10;
	static final int CELL_TEXT_MAX = 500;
	static final int CHART_CATEGORIES_MAX = 20;
	static final int CHART_SERIES_MAX = 6;
	static final int CHART_LABEL_MAX = 50;
	static final int CHART_TITLE_MAX = 100;
	static final int PALETTE_MAX = 12;
	// 차트 값의 절댓값은 이보다 작다
	private static final BigDecimal CHART_VALUE_LIMIT = new BigDecimal("1e12");
	// content와 style 각각의 JSON 바이트 수
	static final int JSON_MAX = 64 * 1024;

	private static final Set<String> TEXT_STYLE = Set.of("fontFamily", "fontSize", "fontWeight", "color", "align",
			"lineHeight");

	private static final Set<String> TEXT_OPTIONAL = Set.of("italic", "underline", "strike", "list", "verticalAlign",
			"letterSpacing", "opacity", "shadow", "locked", "groupId", "flipX", "flipY");

	private static final Set<String> RANGE_FORMATS = Set.of("bold", "italic", "underline", "strike", "color");

	private static final Set<String> SHAPE_STYLE = Set.of("fill", "stroke", "strokeWidth");

	private static final Set<String> TABLE_STYLE = Set.of("fontFamily", "fontSize", "color", "borderColor", "borderWidth");

	private static final Set<String> TABLE_OPTIONAL = Set.of("fill", "headerFill", "headerColor", "align",
			"verticalAlign", "lineHeight", "opacity", "shadow", "locked", "groupId", "flipX", "flipY");

	private static final Set<String> CHART_OPTIONAL = Set.of("showLegend", "showValues", "opacity", "shadow", "locked",
			"groupId", "flipX", "flipY");

	private static final Set<String> ALIGN = Set.of("left", "center", "right");

	private static final Set<String> VERTICAL_ALIGN = Set.of("top", "middle", "bottom");

	// 모든 종류의 style에 넣을 수 있는 선택 항목. 서버는 저장만 하고 잠금이나 묶음의 짝은 보지 않는다
	private static final Set<String> COMMON_STYLE = Set.of("opacity", "shadow", "locked", "groupId", "flipX", "flipY");

	private static final Set<String> SHAPE_OPTIONAL = Set.of("cornerRadius", "gradient", "strokeDash", "lineStart",
			"lineEnd", "opacity", "shadow", "locked", "groupId", "flipX", "flipY");

	private static final Set<String> SHAPES = Set.of("rect", "ellipse", "line", "triangle", "star", "polygon", "bubble");

	private static final Set<String> LINE_ENDS = Set.of("none", "arrow");

	private static final Set<String> SHADOW = Set.of("color", "blur", "offsetX", "offsetY", "opacity");

	private static final Set<String> CROP = Set.of("x", "y", "width", "height");

	private ElementRules() {
	}

	// 보내지 않은 항목은 null이다. 맞지 않으면 문서를 바꾸지 않고 거절한다
	// 수정이면 저장된 내용과 스타일을 함께 넘겨 보내지 않은 쪽과도 맞는지 본다
	static void check(String type, JsonNode content, JsonNode style, JsonNode currentContent, JsonNode currentStyle) {
		require(content == null || bytes(content) <= JSON_MAX);
		require(style == null || bytes(style) <= JSON_MAX);
		if (style != null) {
			common(style);
		}
		switch (type) {
			case "text" -> {
				if (content != null) {
					fields(content, Set.of("text"), Set.of("ranges"));
					require(content.get("text").isString() && length(content.get("text")) <= TEXT_MAX);
					if (content.has("ranges")) {
						ranges(content.get("ranges"), content.get("text").asString().length());
					}
				}
				if (style != null) {
					fields(style, TEXT_STYLE, TEXT_OPTIONAL);
					for (String flag : List.of("italic", "underline", "strike")) {
						require(!style.has(flag) || style.get(flag).isBoolean());
					}
					require(!style.has("list") || (style.get("list").isString()
							&& Set.of("none", "bullet", "number").contains(style.get("list").asString())));
					require(!style.has("verticalAlign") || oneOf(style.get("verticalAlign"), VERTICAL_ALIGN));
					require(!style.has("letterSpacing")
							|| between(style.get("letterSpacing"), new BigDecimal("-0.2"), BigDecimal.valueOf(2)));
					font(style);
					require(positive(style.get("lineHeight")));
					JsonNode weight = style.get("fontWeight");
					require(weight.isIntegralNumber() && weight.asInt() >= 100 && weight.asInt() <= 900
							&& weight.asInt() % 100 == 0);
					require(oneOf(style.get("align"), ALIGN));
				}
			}
			case "table" -> {
				if (content != null) {
					table(content);
				}
				if (style != null) {
					fields(style, TABLE_STYLE, TABLE_OPTIONAL);
					font(style);
					require(style.get("borderColor").isNull() || color(style.get("borderColor")));
					require(notNegative(style.get("borderWidth")));
					require(!style.has("fill") || style.get("fill").isNull() || color(style.get("fill")));
					require(!style.has("headerFill") || color(style.get("headerFill")));
					require(!style.has("headerColor") || color(style.get("headerColor")));
					require(!style.has("align") || oneOf(style.get("align"), ALIGN));
					require(!style.has("verticalAlign") || oneOf(style.get("verticalAlign"), VERTICAL_ALIGN));
					require(!style.has("lineHeight") || positive(style.get("lineHeight")));
				}
			}
			case "shape" -> {
				if (content != null) {
					fields(content, Set.of("shape"), Set.of("points", "innerRatio", "sides"));
					require(content.get("shape").isString() && SHAPES.contains(content.get("shape").asString()));
					String shape = content.get("shape").asString();
					// 별과 다각형의 항목은 그 도형에만 둔다. 없으면 화면이 기본값으로 그린다
					require(shape.equals("star") || !(content.has("points") || content.has("innerRatio")));
					require(shape.equals("polygon") || !content.has("sides"));
					require(!content.has("points") || (content.get("points").isIntegralNumber()
							&& between(content.get("points"), BigDecimal.valueOf(4), BigDecimal.valueOf(12))));
					require(!content.has("innerRatio")
							|| between(content.get("innerRatio"), new BigDecimal("0.2"), new BigDecimal("0.8")));
					require(!content.has("sides") || (content.get("sides").isIntegralNumber()
							&& between(content.get("sides"), BigDecimal.valueOf(5), BigDecimal.valueOf(12))));
				}
				if (style != null) {
					fields(style, SHAPE_STYLE, SHAPE_OPTIONAL);
					require(!style.has("strokeDash") || (style.get("strokeDash").isString()
							&& Set.of("solid", "dash", "dot").contains(style.get("strokeDash").asString())));
					for (String end : List.of("lineStart", "lineEnd")) {
						require(!style.has(end) || (style.get(end).isString() && LINE_ENDS.contains(style.get(end).asString())));
					}
					require(style.get("fill").isNull() || color(style.get("fill")));
					require(style.get("stroke").isNull() || color(style.get("stroke")));
					require(notNegative(style.get("strokeWidth")));
					require(!style.has("cornerRadius") || notNegative(style.get("cornerRadius")));
					if (style.has("gradient")) {
						gradient(style.get("gradient"), Set.of("startColor", "endColor", "angle"));
					}
				}
				// 선 끝 모양은 선에만, 그라디언트는 선이 아닌 도형에만 둔다. 한쪽만 바꿔도 저장된 다른 쪽과 맞춰 본다
				JsonNode shape = content != null ? content : currentContent;
				JsonNode shapeStyle = style != null ? style : currentStyle;
				if ((content != null || style != null) && shape != null && shapeStyle != null) {
					boolean line = shape.path("shape").asString("").equals("line");
					require(line ? !shapeStyle.has("gradient") : !(shapeStyle.has("lineStart") || shapeStyle.has("lineEnd")));
				}
			}
			case "image" -> {
				if (content != null) {
					// url과 materialId는 서버가 정한다. 받은 응답을 그대로 보내도 되고 값은 저장한 것을 쓴다
					fields(content, Set.of("fileObjectId", "alt"), Set.of("crop", "url", "materialId"));
					// ponytail: 놓은 이미지의 파일은 바꿀 수 없다. 교체가 필요하면 지우고 새로 놓는다
					require(currentContent == null ? content.get("fileObjectId").isString()
							: content.get("fileObjectId").equals(currentContent.get("fileObjectId")));
					require(content.get("alt").isString() && length(content.get("alt")) <= ALT_MAX);
					if (content.has("crop")) {
						JsonNode crop = content.get("crop");
						fields(crop, CROP, Set.of());
						require(ratio(crop.get("x")) && ratio(crop.get("y")));
						require(ratio(crop.get("width")) && positive(crop.get("width")));
						require(ratio(crop.get("height")) && positive(crop.get("height")));
					}
				}
				if (style != null) {
					fields(style, Set.of(), COMMON_STYLE);
				}
			}
			case "chart" -> {
				if (content != null) {
					chart(content);
				}
				if (style != null) {
					fields(style, Set.of("fontFamily", "fontSize", "color", "palette"), CHART_OPTIONAL);
					font(style);
					JsonNode palette = style.get("palette");
					require(palette.isArray() && !palette.isEmpty() && palette.size() <= PALETTE_MAX
							&& palette.valueStream().allMatch(ElementRules::color));
					require(!style.has("showLegend") || style.get("showLegend").isBoolean());
					require(!style.has("showValues") || style.get("showValues").isBoolean());
				}
			}
			default -> require(false);
		}
	}

	// 계열마다 항목 수만큼 값을 둔다. 원 차트는 첫 계열만 그리므로 그 값만 0 이상이어야 한다
	private static void chart(JsonNode content) {
		fields(content, Set.of("kind", "categories", "series"), Set.of("title"));
		require(oneOf(content.get("kind"), Set.of("bar", "line", "pie")));
		JsonNode categories = content.get("categories");
		require(categories.isArray() && !categories.isEmpty() && categories.size() <= CHART_CATEGORIES_MAX);
		for (JsonNode category : categories) {
			require(category.isString() && !category.asString().isEmpty() && length(category) <= CHART_LABEL_MAX);
		}
		JsonNode series = content.get("series");
		require(series.isArray() && !series.isEmpty() && series.size() <= CHART_SERIES_MAX);
		for (JsonNode one : series) {
			fields(one, Set.of("name", "values"), Set.of());
			require(one.get("name").isString() && length(one.get("name")) <= CHART_LABEL_MAX);
			JsonNode values = one.get("values");
			require(values.isArray() && values.size() == categories.size());
			for (JsonNode value : values) {
				require(value.isNumber() && Double.isFinite(value.doubleValue())
						&& value.decimalValue().abs().compareTo(CHART_VALUE_LIMIT) < 0);
			}
		}
		require(!content.get("kind").asString().equals("pie")
				|| series.get(0).get("values").valueStream().allMatch(ElementRules::notNegative));
		require(!content.has("title") || (content.get("title").isString() && length(content.get("title")) <= CHART_TITLE_MAX));
	}

	// 표는 행마다 같은 수의 셀을 둔다. 병합 셀은 없다
	private static void table(JsonNode content) {
		fields(content, Set.of("cells"), Set.of("columnWidths", "rowHeights", "headerRow"));
		JsonNode rows = content.get("cells");
		require(rows.isArray() && !rows.isEmpty() && rows.size() <= TABLE_ROWS_MAX);
		int columns = rows.get(0).size();
		for (JsonNode row : rows) {
			require(row.isArray() && !row.isEmpty() && row.size() <= TABLE_COLUMNS_MAX && row.size() == columns);
			for (JsonNode cell : row) {
				fields(cell, Set.of("text"), Set.of("fill", "color", "bold", "align"));
				require(cell.get("text").isString() && length(cell.get("text")) <= CELL_TEXT_MAX);
				require(!cell.has("fill") || cell.get("fill").isNull() || color(cell.get("fill")));
				require(!cell.has("color") || color(cell.get("color")));
				require(!cell.has("bold") || cell.get("bold").isBoolean());
				require(!cell.has("align") || oneOf(cell.get("align"), ALIGN));
			}
		}
		require(!content.has("columnWidths") || sizes(content.get("columnWidths"), columns));
		require(!content.has("rowHeights") || sizes(content.get("rowHeights"), rows.size()));
		require(!content.has("headerRow") || content.get("headerRow").isBoolean());
	}

	// 상대 비율이라 양수만 받는다
	private static boolean sizes(JsonNode node, int count) {
		return node.isArray() && node.size() == count && node.valueStream().allMatch(ElementRules::positive);
	}

	// 글상자, 표, 차트가 같은 글꼴 규칙을 쓴다
	private static void font(JsonNode style) {
		require(style.get("fontFamily").isString() && !style.get("fontFamily").asString().isEmpty()
				&& length(style.get("fontFamily")) <= FONT_FAMILY_MAX);
		require(positive(style.get("fontSize"))
				&& style.get("fontSize").decimalValue().compareTo(BigDecimal.valueOf(FONT_SIZE_MAX)) <= 0);
		require(color(style.get("color")));
	}

	private static boolean oneOf(JsonNode node, Set<String> values) {
		return node.isString() && values.contains(node.asString());
	}

	// 슬라이드 배경. 이미지의 파일은 놓을 때 이 프로젝트의 이미지인지 따로 확인한다
	static void background(JsonNode background) {
		require(background.isObject());
		switch (background.path("type").asString("")) {
			case "color" -> {
				fields(background, Set.of("type", "color"), Set.of());
				require(color(background.get("color")));
			}
			case "gradient" -> gradient(background, Set.of("type", "startColor", "endColor", "angle"));
			case "image" -> {
				fields(background, Set.of("type", "fileObjectId"), Set.of("fit"));
				ElementPatchRequest.uuid(background.get("fileObjectId"));
				require(!background.has("fit") || Set.of("cover", "contain").contains(background.get("fit").asString("")));
			}
			default -> require(false);
		}
	}

	// 도형 채우기와 슬라이드 배경이 같은 규칙을 쓴다
	private static void gradient(JsonNode gradient, Set<String> required) {
		fields(gradient, required, Set.of());
		require(color(gradient.get("startColor")) && color(gradient.get("endColor")));
		JsonNode angle = gradient.get("angle");
		require(notNegative(angle) && angle.decimalValue().compareTo(BigDecimal.valueOf(360)) <= 0);
	}

	// 저장할 이미지 내용. 서버가 정한 url과 근거 자료를 붙인다
	static ObjectNode image(JsonNode content, String url, JsonNode materialId) {
		ObjectNode stored = ((ObjectNode) content).deepCopy();
		stored.put("url", url);
		stored.set("materialId", materialId);
		return stored;
	}

	// 서식 구간의 위치는 UTF-16 코드 단위다. 글 길이 상한은 글자 수로 세므로 단위를 섞지 않는다
	// start 순으로 겹치지 않아야 하고 맞닿는 것은 된다. 대리 쌍 가운데를 자르는지는 보지 않는다
	private static void ranges(JsonNode ranges, int units) {
		require(ranges.isArray() && ranges.size() <= RANGES_MAX);
		int previousEnd = 0;
		for (JsonNode range : ranges) {
			fields(range, Set.of("start", "end"), RANGE_FORMATS);
			require(range.size() > 2);
			JsonNode start = range.get("start");
			JsonNode end = range.get("end");
			require(start.isIntegralNumber() && start.canConvertToInt() && end.isIntegralNumber() && end.canConvertToInt());
			require(start.asInt() >= previousEnd && start.asInt() < end.asInt() && end.asInt() <= units);
			previousEnd = end.asInt();
			for (String flag : List.of("bold", "italic", "underline", "strike")) {
				require(!range.has(flag) || range.get(flag).isBoolean());
			}
			require(!range.has("color") || color(range.get("color")));
		}
	}

	// 공통 항목은 있을 때만 값을 본다. 허용하지 않는 항목은 종류별 검사가 거절한다
	private static void common(JsonNode style) {
		require(style.isObject());
		require(!style.has("opacity") || ratio(style.get("opacity")));
		for (String flag : List.of("locked", "flipX", "flipY")) {
			require(!style.has(flag) || style.get(flag).isBoolean());
		}
		require(!style.has("groupId")
				|| (style.get("groupId").isString() && UUID_TEXT.matcher(style.get("groupId").asString()).matches()));
		if (style.has("shadow")) {
			JsonNode shadow = style.get("shadow");
			fields(shadow, SHADOW, Set.of());
			require(color(shadow.get("color")) && between(shadow.get("blur"), 0, 100)
					&& between(shadow.get("offsetX"), -100, 100) && between(shadow.get("offsetY"), -100, 100)
					&& ratio(shadow.get("opacity")));
		}
	}

	private static int bytes(JsonNode node) {
		return node.toString().getBytes(StandardCharsets.UTF_8).length;
	}

	private static boolean between(JsonNode node, int min, int max) {
		return between(node, BigDecimal.valueOf(min), BigDecimal.valueOf(max));
	}

	private static boolean between(JsonNode node, BigDecimal min, BigDecimal max) {
		return node.isNumber() && Double.isFinite(node.doubleValue()) && node.decimalValue().compareTo(min) >= 0
				&& node.decimalValue().compareTo(max) <= 0;
	}

	// 필수 항목이 모두 있고 그 밖의 항목은 허용한 것뿐이어야 한다
	private static void fields(JsonNode node, Set<String> required, Set<String> optional) {
		require(node.isObject());
		required.forEach(name -> require(node.has(name)));
		node.properties().forEach(entry -> require(required.contains(entry.getKey()) || optional.contains(entry.getKey())));
	}

	private static int length(JsonNode node) {
		String value = node.asString();
		return value.codePointCount(0, value.length());
	}

	private static boolean color(JsonNode node) {
		return node.isString() && COLOR.matcher(node.asString()).matches();
	}

	private static boolean positive(JsonNode node) {
		return node.isNumber() && Double.isFinite(node.doubleValue()) && node.decimalValue().signum() > 0;
	}

	private static boolean notNegative(JsonNode node) {
		return node.isNumber() && Double.isFinite(node.doubleValue()) && node.decimalValue().signum() >= 0;
	}

	private static boolean ratio(JsonNode node) {
		return notNegative(node) && node.decimalValue().compareTo(BigDecimal.ONE) <= 0;
	}

	private static void require(boolean condition) {
		if (!condition) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
	}

}
