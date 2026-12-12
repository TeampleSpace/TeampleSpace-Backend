package com.teamplespace.presentation.service;

import java.math.BigDecimal;
import java.util.Set;
import java.util.regex.Pattern;

import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.node.ObjectNode;

// 요소 종류별 내용과 스타일 검사. contracts/schemas/document.schema.json과 같은 규칙이다
final class ElementRules {

	private static final Pattern COLOR = Pattern.compile("^#[0-9A-Fa-f]{6}$");

	// 입력 상한. 글 길이는 글자 수로 센다
	static final int TEXT_MAX = 2000;
	static final int FONT_FAMILY_MAX = 100;
	static final int FONT_SIZE_MAX = 400;
	static final int ALT_MAX = 255;
	static final int ELEMENTS_PER_SLIDE = 200;

	private static final Set<String> TEXT_STYLE = Set.of("fontFamily", "fontSize", "fontWeight", "color", "align",
			"lineHeight");

	private static final Set<String> SHAPE_STYLE = Set.of("fill", "stroke", "strokeWidth");

	private static final Set<String> CROP = Set.of("x", "y", "width", "height");

	private ElementRules() {
	}

	// 보내지 않은 항목은 null이다. 맞지 않으면 문서를 바꾸지 않고 거절한다
	static void check(String type, JsonNode content, JsonNode style, JsonNode currentContent) {
		switch (type) {
			case "text" -> {
				if (content != null) {
					fields(content, Set.of("text"), Set.of());
					require(content.get("text").isString() && length(content.get("text")) <= TEXT_MAX);
				}
				if (style != null) {
					fields(style, TEXT_STYLE, Set.of());
					require(style.get("fontFamily").isString() && !style.get("fontFamily").asString().isEmpty()
							&& length(style.get("fontFamily")) <= FONT_FAMILY_MAX);
					require(positive(style.get("fontSize")) && positive(style.get("lineHeight"))
							&& style.get("fontSize").decimalValue().compareTo(BigDecimal.valueOf(FONT_SIZE_MAX)) <= 0);
					JsonNode weight = style.get("fontWeight");
					require(weight.isIntegralNumber() && weight.asInt() >= 100 && weight.asInt() <= 900
							&& weight.asInt() % 100 == 0);
					require(color(style.get("color")));
					require(style.get("align").isString()
							&& Set.of("left", "center", "right").contains(style.get("align").asString()));
				}
			}
			case "shape" -> {
				if (content != null) {
					fields(content, Set.of("shape"), Set.of());
					require(content.get("shape").isString()
							&& Set.of("rect", "ellipse").contains(content.get("shape").asString()));
				}
				if (style != null) {
					fields(style, SHAPE_STYLE, Set.of("cornerRadius", "gradient"));
					require(style.get("fill").isNull() || color(style.get("fill")));
					require(style.get("stroke").isNull() || color(style.get("stroke")));
					require(notNegative(style.get("strokeWidth")));
					require(!style.has("cornerRadius") || notNegative(style.get("cornerRadius")));
					if (style.has("gradient")) {
						JsonNode gradient = style.get("gradient");
						fields(gradient, Set.of("startColor", "endColor", "angle"), Set.of());
						require(color(gradient.get("startColor")) && color(gradient.get("endColor")));
						JsonNode angle = gradient.get("angle");
						require(notNegative(angle) && angle.decimalValue().compareTo(BigDecimal.valueOf(360)) <= 0);
					}
				}
			}
			default -> {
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
				require(style == null || style.isEmpty());
			}
		}
	}

	// 저장할 이미지 내용. 서버가 정한 url과 근거 자료를 붙인다
	static ObjectNode image(JsonNode content, String url, JsonNode materialId) {
		ObjectNode stored = ((ObjectNode) content).deepCopy();
		stored.put("url", url);
		stored.set("materialId", materialId);
		return stored;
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
