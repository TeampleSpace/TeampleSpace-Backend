package com.teamplespace.platform.json;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.Test;

import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.ObjectMapper;

class CanonicalJsonTests {

	private final ObjectMapper json = new ObjectMapper();

	// 표현할 수 없는 수가 든 요청은 서버 오류가 아니라 입력 오류다
	@Test
	void numbersOutOfRangeAreValidationErrors() {
		assertThat(CanonicalJson.write(json.readTree("{\"b\":1.50,\"a\":[2,1e3]}"))).isEqualTo("{\"a\":[2,1000],\"b\":1.5}");
		assertThatThrownBy(() -> CanonicalJson.sha256(json.readTree("{\"x\":1e400}")))
			.isInstanceOfSatisfying(ApiException.class, error -> assertThat(error.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
	}

}
