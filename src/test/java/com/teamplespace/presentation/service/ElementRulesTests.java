package com.teamplespace.presentation.service;

import static org.assertj.core.api.Assertions.assertThatCode;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.teamplespace.platform.error.ApiException;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 글 길이, 글꼴 이름, 글자 크기, 이미지 설명의 상한 경계. 글 길이는 글자 수로 센다
class ElementRulesTests {

	private final ObjectMapper json = new ObjectMapper();

	@Test
	void textAndStyleStopAtTheirLimits() {
		ok("text", text("가".repeat(2000)), style("P".repeat(100), 400));
		ok("text", text("😀".repeat(2000)), style("Pretendard", 24));
		fails("text", text("가".repeat(2001)), style("Pretendard", 24));
		fails("text", text("짧은 글"), style("P".repeat(101), 24));
		fails("text", text("짧은 글"), style("Pretendard", 400.5));
		ok("image", json.createObjectNode().put("fileObjectId", "f").put("alt", "가".repeat(255)), json.createObjectNode());
		fails("image", json.createObjectNode().put("fileObjectId", "f").put("alt", "가".repeat(256)), json.createObjectNode());
	}

	private ObjectNode text(String value) {
		return json.createObjectNode().put("text", value);
	}

	private ObjectNode style(String font, double size) {
		return json.createObjectNode().put("fontFamily", font).put("fontSize", size).put("fontWeight", 400)
			.put("color", "#1F2933").put("align", "left").put("lineHeight", 1.4);
	}

	private static void ok(String type, ObjectNode content, ObjectNode style) {
		assertThatCode(() -> ElementRules.check(type, content, style, null, null)).doesNotThrowAnyException();
	}

	private static void fails(String type, ObjectNode content, ObjectNode style) {
		assertThatThrownBy(() -> ElementRules.check(type, content, style, null, null)).isInstanceOf(ApiException.class);
	}

}
