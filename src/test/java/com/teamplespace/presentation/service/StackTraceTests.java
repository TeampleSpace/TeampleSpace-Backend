package com.teamplespace.presentation.service;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;

import org.junit.jupiter.api.Test;

import com.teamplespace.presentation.service.SlideLayouts.Deck;
import com.teamplespace.presentation.service.SlideLayouts.Element;
import com.teamplespace.presentation.service.SlideLayouts.Point;
import com.teamplespace.presentation.service.SlideLayouts.Section;
import com.teamplespace.presentation.service.SlideLayouts.SlideSource;
import com.teamplespace.presentation.service.SlideLayouts.Theme;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

class StackTraceTests {

	private final ObjectMapper json = new ObjectMapper();
	private static final String SOURCE = "빈 정수 스택에 10, 20, 30을 이 순서로 push했다. 바닥에서 꼭대기로 10, 20, 30이 쌓이고 top 값은 30이다. "
			+ "첫 pop의 반환값은 30이며 top은 20으로 바뀌었다. 두 번째 pop의 반환값은 20이며 10만 남았다.";
	private static final Section SLIDE = new Section("process", "pop은 마지막 push 값부터 반환", "10, 20, 30을 넣으면 반환 순서는 30, 20", "", List.of(
			new Point("push 10, 20, 30", "바닥에서 꼭대기 순서로 쌓이며, 마지막 push 뒤 top은 30", "top 30"),
			new Point("첫 pop 30", "30을 반환하고 top은 20으로 변경", "top 20"),
			new Point("둘째 pop 20", "20을 반환하고 스택에는 10만 남음", "10 남음")));
	private static final String ENGLISH = "Start with an empty stack. Add A, A and B in that order. Remove B. Inspect A. Remove A. Remove A.";

	private JsonNode spec(String initial, String... rows) {
		var result = json.createObjectNode().put("initialQuote", initial);
		var operations = result.putArray("operations");
		for (String row : rows) {
			String[] fields = row.split(":", 3);
			var item = operations.addObject().put("operation", fields[0]).put("quote", fields[2]);
			var values = item.putArray("values");
			if (!fields[1].isEmpty()) {
				List.of(fields[1].split(",")).forEach(values::add);
			}
		}
		return result;
	}

	private Section points(String layout, String... heads) {
		return new Section(layout, "", "", "", List.of(heads).stream().map(head -> new Point(head, "", "")).toList());
	}

	@Test
	void reconstructsTheStepsAndDrawsEditableValuesFromTheStoredSlide() {
		for (JsonNode omitted : List.of(json.createObjectNode().path("missing"), json.nullNode())) {
			var states = StackTrace.resolve(SLIDE, omitted, SOURCE);
			assertThat(states).extracting(StackTrace.Step::bottomToTop).containsExactly(
					List.of("10", "20", "30"), List.of("10", "20"), List.of("10"));
			Theme theme = Theme.of("Pretendard", "Pretendard", SlideLayouts.custom("data", "#005EC8"));
			var deck = new Deck("정수 스택", "연산과 상태", "data", List.of(SLIDE), SLIDE);
			var slide = SlideLayouts.buildSlides(json, deck, theme, List.of(new SlideSource("출처: 정수 스택 실습 관찰 기록", states, false))).get(1);
			assertThat(slide.layout()).isEqualTo("stack");
			List<Element> cells = slide.elements().stream().filter(e -> e.content().path("text").asString("").matches("10|20|30")).toList();
			assertThat(cells).extracting(e -> e.content().get("text").asString()).containsExactly("10", "20", "30", "10", "20", "10");
			assertThat(cells.get(0).y()).isGreaterThan(cells.get(1).y());
			assertThat(cells.get(1).y()).isGreaterThan(cells.get(2).y());
			assertThat(cells.get(0).y()).isEqualTo(cells.get(3).y()).isEqualTo(cells.get(5).y());
			assertThat(cells.get(2).x() * 2 + cells.get(2).width()).isEqualTo(cells.get(0).x() * 2 + cells.get(0).width());
			Element firstHeading = slide.elements().stream().filter(e -> e.content().path("text").asString("").equals("push 10, 20, 30")).findFirst().orElseThrow();
			assertThat(cells.get(2).y() - firstHeading.y() - firstHeading.height()).isBetween(20, 50);
			assertThat(slide.elements()).filteredOn(e -> "TOP".equals(e.content().path("text").asString(""))).hasSize(3);
			assertThat(slide.elements()).anyMatch(e -> e.content().path("text").asString("").startsWith("출처:"));
			// 근거 이미지가 있으면 줄인 폭에 스택 그림을 그리고 오른쪽 칸을 비운다
			var narrow = SlideLayouts.buildSlides(json, deck, theme,
					List.of(new SlideSource("출처: 정수 스택 실습 관찰 기록", states, true))).get(1);
			assertThat(narrow.layout()).isEqualTo("stack");
			assertThat(PresentationGeneration.slot(narrow.elements(), 4, 3)).containsExactly(896, 240, 320, 240);
		}
	}

	@Test
	void keepsProvenStatesAndTheOriginalExplanationForACompoundLastPoint() {
		String source = SOURCE + " peek를 호출하면 남은 10을 확인하지만 원소 수는 1 그대로다. 다시 pop하면 10을 반환하고 비어 있는 스택이 된다.";
		var points = new ArrayList<>(SLIDE.points());
		points.add(new Point("peek 10", "원소 수는 1로 유지", "1개 유지"));
		points.add(new Point("pop 10, pop 없음", "10을 반환한 뒤 빈 상태의 pop은 반환값 없이 비어 있음을 알림", "빈 상태"));
		var section = new Section("process", SLIDE.title(), SLIDE.message(), "", points);
		var incomplete = spec("빈 정수 스택", "push:10,20,30:빈 정수 스택에 10, 20, 30을 이 순서로 push했다.",
				"pop:99:pop의 반환값은 99이다.");
		for (JsonNode spec : List.of(json.nullNode(), json.createObjectNode().path("missing"), incomplete)) {
			var steps = StackTrace.resolve(section, spec, source);
			assertThat(steps).extracting(StackTrace.Step::bottomToTop).containsExactly(
					List.of("10", "20", "30"), List.of("10", "20"), List.of("10"), List.of("10"));
			var deck = new Deck("스택", "", "data", List.of(section), section);
			var theme = Theme.of("Pretendard", "Pretendard", SlideLayouts.custom("data", "#005EC8"));
			var slide = SlideLayouts.buildSlides(json, deck, theme, List.of(new SlideSource("출처: 자료", steps, false))).get(1);
			assertThat(slide.layout()).isEqualTo("stack");
			var text = slide.elements().stream().filter(e -> e.type().equals("text"))
					.map(e -> e.content().get("text").asString().replaceAll("\\s+", " ")).toList();
			assertThat(text).contains(points.getLast().head(), points.getLast().body(), "출처: 자료");
			assertThat(text).doesNotContain("빈 스택");
			assertThat(text).filteredOn("TOP"::equals).hasSize(4);
		}
	}

	@Test
	void stopsTheDiagramAtTheFirstUnverifiedOperationInAnotherLanguage() {
		var evidence = spec("empty stack", "push:A,A,B:Add A, A and B in that order.", "pop:B:Remove B.",
				"peek:Z:Inspect Z.", "pop:A:Remove A.");
		assertThat(StackTrace.resolve(points("process", "push A, A, B", "pop B", "peek Z", "pop A"), evidence, ENGLISH))
				.extracting(StackTrace.Step::bottomToTop).containsExactly(List.of("A", "A", "B"), List.of("A", "A"));
	}

	@Test
	void calculatesDuplicateValuesAndPeekFromQuotedOperationsInAnotherLanguage() {
		var parsed = spec("empty stack", "push:A,A,B:Add A, A and B in that order.", "pop:B:Remove B.", "peek:A:Inspect A.",
				"pop:A:Remove A.", "pop:A:Remove A.");
		var section = points("process", "push A, A, B", "pop B", "peek A", "pop A", "pop A");
		assertThat(StackTrace.resolve(section, parsed, ENGLISH)).extracting(StackTrace.Step::bottomToTop)
				.containsExactly(List.of("A", "A", "B"), List.of("A", "A"), List.of("A", "A"), List.of("A"), List.of());
	}

	@Test
	void handlesQuotedCodeAndAnObservedEmptyPop() {
		var section = points("process", "push 4", "pop 4", "빈 스택 pop");
		String source = "stack = []; push(4); pop() returns 4; pop() reports underflow";
		var parsed = spec("stack = []", "push:4:push(4)", "pop:4:pop() returns 4", "pop::pop() reports underflow");
		assertThat(StackTrace.resolve(section, parsed, source)).extracting(StackTrace.Step::bottomToTop)
				.containsExactly(List.of("4"), List.of(), List.of());
	}

	@Test
	void rejectsMissingEvidenceSkippedOperationsAndIncorrectSlideLabels() {
		var section = points("process", "push 10, 20", "pop 20");
		String source = "빈 스택. 10, 20을 차례대로 넣었다. 맨 위 20을 꺼냈다.";
		var valid = spec("빈 스택", "push:10,20:10, 20을 차례대로 넣었다.", "pop:20:맨 위 20을 꺼냈다.");
		assertThat(StackTrace.resolve(section, valid, source)).hasSize(2);
		assertThat(StackTrace.resolve(section, valid, source.replace("넣었다.", "넣었다. push(19)."))).isEmpty();
		assertThat(StackTrace.resolve(section, valid, source.replace("빈 스택", "빈 스택이 아니다"))).isEmpty();
		assertThat(StackTrace.resolve(points("compare", "push 10, 20", "pop 20"), valid, source)).isEmpty();
		assertThat(StackTrace.resolve(points("process", "push 10, 20", "pop 10"), valid, source)).isEmpty();
		assertThat(StackTrace.resolve(section, valid, source.replace("꺼냈다", "살펴봤다"))).isEmpty();
		assertThat(StackTrace.resolve(section, spec("빈 스택", "push:10,20:후보 값 10, 20.", "pop:20:다음 점수 20."),
				"빈 스택. 후보 값 10, 20. 다음 점수 20.")).isEmpty();
		assertThat(StackTrace.resolve(section, spec("빈 스택", "push:10,20:10, 20을 넣지 않았다.", "pop:20:20을 꺼냈다."),
				"빈 스택. 10, 20을 넣지 않았다. 20을 꺼냈다.")).isEmpty();
		assertThat(StackTrace.resolve(section, valid, source.replace("차례대로", "반대로"))).isEmpty();
	}

	@Test
	void rejectsOmittedOperandsNegatedCodeAndConflictingTextValues() {
		var omitted = spec("empty stack", "push:10,30:push(10, 20, 30)", "pop:30:pop() returns 30");
		assertThat(StackTrace.resolve(points("process", "push 10, 30", "pop 30"), omitted,
				"empty stack; push(10, 20, 30); pop() returns 30")).isEmpty();
		var trace = spec("빈 스택", "push:A:push(A)", "pop:A:pop() returns A");
		assertThat(StackTrace.resolve(points("process", "push A", "pop A"), trace,
				"빈 스택. push(A)하지 않았다. pop() returns A")).isEmpty();
		assertThat(StackTrace.resolve(points("process", "push A", "pop B"), trace,
				"빈 스택. push(A). pop() returns A")).isEmpty();
	}

	@Test
	void rejectsSkippedOperationsAndContradictoryIntermediateStates() {
		var section = points("process", "push B", "pop B");
		var trace = spec("empty stack", "push:B:Add B.", "pop:B:Remove B.");
		for (String skipped : List.of("Add A.", "Insert A.", "Placed A.", "took out A.", "A를 적재했다.")) {
			assertThat(StackTrace.resolve(section, trace, "Start with an empty stack. " + skipped + " Add B. Remove B.")).isEmpty();
		}
		assertThat(StackTrace.resolve(SLIDE, json.nullNode(), SOURCE.replace("top 값은 30", "top 값은 40"))).isEmpty();
	}

	@Test
	void requiresEveryOperandInAnInsertionInOrder() {
		var section = points("process", "push A, C", "pop C");
		for (String instruction : List.of("Add A, B and C in that order.", "Insert A, B, and C.", "Add A followed by B then C.")) {
			var trace = spec("empty stack", "push:A,C:" + instruction, "pop:C:Remove C.");
			assertThat(StackTrace.resolve(section, trace, "Start with an empty stack. " + instruction + " Remove C.")).isEmpty();
		}
		String source = "Start with an empty stack. Add A, B, and C. Remove C.";
		var trace = spec("empty stack", "push:A,B,C:Add A, B, and C.", "pop:C:Remove C.");
		assertThat(StackTrace.resolve(points("process", "push A, B, C", "pop C"), trace, source))
				.extracting(StackTrace.Step::bottomToTop).containsExactly(List.of("A", "B", "C"), List.of("A", "B"));
	}

	@Test
	void rejectsAmbiguousLegacyAndInvalidStructuredOperations() {
		var missing = json.createObjectNode().path("missing");
		assertThat(StackTrace.resolve(SLIDE, missing, SOURCE.replace("빈 정수 스택", "기존 정수 스택"))).isEmpty();
		assertThat(StackTrace.resolve(SLIDE, missing, SOURCE.replace("반환값은 30", "반환값은 31"))).isEmpty();
		assertThat(StackTrace.resolve(SLIDE, missing, SOURCE.replace("top은 20", "top은 99"))).isEmpty();
		assertThat(StackTrace.resolve(SLIDE, json.createObjectNode(), SOURCE)).hasSize(3);
	}
}
