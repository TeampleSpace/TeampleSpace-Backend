package com.teamplespace.materials.infra;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import com.teamplespace.processing.service.JobFailure;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

class ResearchEditsTests {

	private final ObjectMapper json = new ObjectMapper();

	private ObjectNode plan() {
		ObjectNode output = json.createObjectNode();
		output.putArray("edits");
		output.putArray("order");
		return output;
	}

	@Test
	void editOnlyChangesTheSelectedSpanInAFullSizeMemo() {
		String start = "기존 표 [7]과 예시\n".repeat(2000);
		String source = start + "가".repeat(100_000 - start.length() - "바꿀 곳".length()) + "바꿀 곳";
		ResearchEdits document = new ResearchEdits(source);
		ObjectNode output = plan();
		output.withArray("edits").addObject().put("block", document.blocks().size() - 1)
			.put("before", "바꿀 곳").put("after", "수정");
		assertThat(document.apply(output, Map.of(), List.of())).isEqualTo(source.replace("바꿀 곳", "수정"));
	}

	@Test
	void organizingSectionsKeepsTheirOriginalContentAndWhitespace() {
		String section = "첫째 단락 [5] ".repeat(25) + "\n\n";
		String last = "나머지 👩‍💻".repeat(1300);
		ResearchEdits document = new ResearchEdits(section + last);
		assertThat(document.blocks()).containsExactly(section, last);
		ObjectNode output = plan();
		output.withArray("order").add(1).add(0);
		output.withArray("edits").addObject().put("block", 0).put("before", "").put("after", "## 설명\n");
		assertThat(document.apply(output, Map.of(), List.of())).isEqualTo(last + "\n## 설명\n" + section);
	}

	@Test
	void copiedCitationsAndLinksInsideEditedTextKeepTheirOriginalMeaning() {
		String old = "기존 판단 [1] [7] [3](https://example.org/old)";
		String updated = old.replace("판단", "근거") + " 새 연구 {{research:2}}";
		ResearchEdits document = new ResearchEdits(old);
		ObjectNode output = plan();
		output.withArray("edits").addObject().put("block", 0).put("before", old).put("after", updated);
		var source = new OpenAiResearchClient.Source("추가 조사", "https://example.org/new");
		assertThat(document.apply(output, Map.of(2, 1), List.of(source))).isEqualTo(
				"기존 근거 [1] [7] [3](https://example.org/old) 새 연구 [1](<https://example.org/new>)");
	}

	@Test
	void incompleteOrderOrAmbiguousEditsCannotReplaceSource() {
		ResearchEdits document = new ResearchEdits("이전\n".repeat(500) + "마지막");
		ObjectNode output = plan();
		output.withArray("order").add(0);
		assertThatThrownBy(() -> document.apply(output, Map.of(), List.of())).isInstanceOf(JobFailure.class);
		output.set("order", json.valueToTree(List.of(0, 0)));
		assertThatThrownBy(() -> document.apply(output, Map.of(), List.of())).isInstanceOf(JobFailure.class);
		output.putArray("order");
		output.withArray("edits").addObject().put("block", 0).put("before", "이전").put("after", "새 내용");
		assertThatThrownBy(() -> document.apply(output, Map.of(), List.of())).isInstanceOf(JobFailure.class);
	}
}
