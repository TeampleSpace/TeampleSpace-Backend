package com.teamplespace.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MaterialVerificationTests {

	// 긴 출처는 문장마다 관련 구간을 골라 한도 안에서 원문 순서로 잇고 짧은 출처는 그대로 쓴다
	@Test
	void longSourcesKeepPassagesNearEachClaimWithinTheLimit() {
		String filler = "메뉴 머리말 광고 ".repeat(800);
		String text = "첫 사실은 설문 응답률이다. " + filler + "둘째 사실은 표본 크기다. " + filler + "끝 사실은 조사 기간이다.";
		String picked = MaterialVerification.passages(text,
				java.util.List.of("조사 기간이 길다", "설문 응답률이 높다", "표본 크기가 크다"), 4000);
		assertThat(picked.length()).isLessThanOrEqualTo(4000 + 10 * "\n(중략)\n".length());
		assertThat(picked).contains("끝 사실은 조사 기간이다", "첫 사실은 설문 응답률이다", "둘째 사실은 표본 크기다");
		assertThat(picked.indexOf("첫 사실")).isLessThan(picked.indexOf("둘째 사실"));
		assertThat(picked.indexOf("둘째 사실")).isLessThan(picked.indexOf("끝 사실"));
		assertThat(MaterialVerification.passages("짧은 본문", java.util.List.of("무관"), 4000)).isEqualTo("짧은 본문");
		// 겹치는 곳이 없으면 앞부분을 보낸다
		assertThat(MaterialVerification.passages(filler, java.util.List.of("zz"), 100)).isEqualTo(filler.substring(0, 100));
	}

	// 소문자로 바꾸면 길이가 달라지는 글자가 있어도 문장이 있는 구간을 고른다
	@Test
	void caseFoldingThatChangesLengthKeepsPassagePositions() {
		String picked = MaterialVerification.passages("İ ".repeat(3000) + "끝 사실은 조사 기간이다.",
				java.util.List.of("조사 기간이 길다"), 4000);
		assertThat(picked).contains("끝 사실은 조사 기간이다");
	}

	@Test
	void appendedResearchPairsEachSectionWithItsOwnSourceList() {
		String markdown = """
				- 처음 조사한 사실이다[1]

				## 출처

				1. [처음](<https://example.com/first>)

				- 이어 조사한 사실이다[1]

				## 출처

				1. [이어서](<https://example.com/second>)
				""";
		assertThat(MaterialVerification.claims(markdown)).containsExactly(
				new MaterialVerification.Claim("처음 조사한 사실이다", "https://example.com/first"),
				new MaterialVerification.Claim("이어 조사한 사실이다", "https://example.com/second"));
	}

	// 안내 문장을 첫 줄에 넣던 예전 조사 문서도 구간을 출처 목록으로 나눠 그대로 대조한다
	@Test
	void olderResearchWithTheAiNoticeLineStillPairsSources() {
		String markdown = """
				> AI 자료 조사로 정리한 내용이에요. 출처에서 사실을 확인해 주세요.

				- 처음 조사한 사실이다[1]

				## 출처

				1. [처음](<https://example.com/first>)

				> AI 자료 조사로 정리한 내용이에요. 출처에서 사실을 확인해 주세요.

				- 이어 조사한 사실이다[1]

				## 출처

				1. [이어서](<https://example.com/second>)
				""";
		assertThat(MaterialVerification.claims(markdown)).containsExactly(
				new MaterialVerification.Claim("처음 조사한 사실이다", "https://example.com/first"),
				new MaterialVerification.Claim("이어 조사한 사실이다", "https://example.com/second"));
	}

	@Test
	void revisedResearchUsesTheAddressOfLinkedCitations() {
		String markdown = """
				- 기존 사실이다[1]
				- 수정하며 찾은 사실이다[2](<https://example.org/new>)

				## 출처

				1. [기존](<https://example.com/old>)
				""";
		assertThat(MaterialVerification.claims(markdown)).containsExactly(
				new MaterialVerification.Claim("기존 사실이다", "https://example.com/old"),
				new MaterialVerification.Claim("수정하며 찾은 사실이다", "https://example.org/new"));
		// 출처 목록 없이 링크형 인용만 있어도 대조할 수 있다
		assertThat(MaterialVerification.claims("새 사실이다[1](<https://example.org/only>)"))
			.containsExactly(new MaterialVerification.Claim("새 사실이다", "https://example.org/only"));
	}

	// 편집기가 대괄호를 이스케이프해 저장한 인용도 같은 번호의 인용으로 읽는다
	@Test
	void escapedCitationsReadLikePlainOnes() {
		String plain = """
				- 첫 사실이다. [1] 덧붙인 설명이다. 둘째 사실이다[2](<https://example.org/new>)

				## 출처

				1. [기존](<https://example.com/old>)
				""";
		String escaped = plain.replace("[1]", "\\[1\\]").replace("[2]", "\\[2\\]");
		assertThat(escaped).contains("\\[1\\]", "\\[2\\](<https");
		assertThat(MaterialVerification.claims(escaped)).isEqualTo(MaterialVerification.claims(plain)).containsExactly(
				new MaterialVerification.Claim("첫 사실이다. 덧붙인 설명이다.", "https://example.com/old"),
				new MaterialVerification.Claim("둘째 사실이다", "https://example.org/new"));
	}

}
