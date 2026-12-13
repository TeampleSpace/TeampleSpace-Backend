package com.teamplespace.presentation.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class SlideRevisionRangesTests {

	private final ObjectMapper json = new ObjectMapper();

	private JsonNode carry(String before, String after, String ranges) {
		return SlideRevision.carryRanges(before, after, json.readTree(ranges));
	}

	// 글 전체에 걸린 구간은 새 글 전체로 늘린다
	@Test
	void wholeTextRangeCoversTheNewText() {
		assertThat(carry("역할 나누기", "역할을 나눠 끝까지", "[{\"start\":0,\"end\":6,\"bold\":true,\"color\":\"#E8611F\"}]"))
			.isEqualTo(json.readTree("[{\"start\":0,\"end\":10,\"bold\":true,\"color\":\"#E8611F\"}]"));
	}

	// 덮던 글이 여러 번 나오면 원래 시작에 가장 가까운 자리로 옮기고, 없으면 같은 자리에 두지 않고 지운다
	@Test
	void partialRangesMoveToTheNearestSameTextOrAreDropped() {
		assertThat(carry("팀 목표 정리", "목표와 팀 목표 정리", "[{\"start\":2,\"end\":4,\"italic\":true}]"))
			.isEqualTo(json.readTree("[{\"start\":0,\"end\":2,\"italic\":true}]"));
		assertThat(carry("역할 나누기", "역할을 나눠 끝까지", """
				[{"start":0,"end":2,"bold":true},{"start":3,"end":6,"color":"#E8611F"}]"""))
			.isEqualTo(json.readTree("[{\"start\":0,\"end\":2,\"bold\":true}]"));
	}

	// 옮긴 구간이 앞 구간과 겹치면 뒤의 것을 지우고 남은 구간은 시작 순으로 둔다
	@Test
	void overlappingRangesKeepTheEarlierOneAndStaySorted() {
		assertThat(carry("가나 가나다", "가나다", """
				[{"start":0,"end":2,"bold":true},{"start":3,"end":6,"italic":true}]"""))
			.isEqualTo(json.readTree("[{\"start\":0,\"end\":2,\"bold\":true}]"));
		assertThat(carry("A B", "B A", """
				[{"start":0,"end":1,"bold":true},{"start":2,"end":3,"italic":true}]"""))
			.isEqualTo(json.readTree("[{\"start\":0,\"end\":1,\"italic\":true},{\"start\":2,\"end\":3,\"bold\":true}]"));
	}

	@Test
	void textWithoutRangesStaysWithoutRanges() {
		assertThat(carry("역할 나누기", "역할을 나눠 끝까지", "[]")).isEmpty();
		assertThat(SlideRevision.carryRanges("역할 나누기", "역할을 나눠 끝까지", json.missingNode())).isEmpty();
	}
}
