package com.teamplespace.materials.service;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.Test;

class MaterialVerificationTests {

	@Test
	void appendedResearchPairsEachSectionWithItsOwnSourceList() {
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

}
