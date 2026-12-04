package com.teamplespace.presentation.service;

import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.teamplespace.presentation.service.SlideLayouts.Point;
import com.teamplespace.presentation.service.SlideLayouts.Section;

import tools.jackson.databind.JsonNode;

// 한 슬라이드가 인용한 자료에서 연산을 확인한 뒤 서버에서 실제 원소 상태를 계산한다
final class StackTrace {

	record Step(String operation, List<String> values, List<String> bottomToTop) {
	}

	private record Action(String operation, List<String> values, String quote) {
	}

	private static final Pattern EMPTY = Pattern.compile("(?i)빈\\s*(?:정수\\s*)?스택|비어\\s*있|비었|비운|empty|\\[\\s*\\]");
	private static final Pattern NOT_EMPTY = Pattern.compile("(?i)(?:not|non)[ -]?empty|비어\\s*있지|비지\\s*않|빈\\s*스택이\\s*아");
	private static final Pattern PUSH = Pattern.compile("(?i)push|삽입|넣|쌓|추가|적재|insert|add|placed");
	private static final Pattern POP = Pattern.compile("(?i)pop|제거|꺼내|꺼낸|꺼냈|인출|remove|took out");
	private static final Pattern PEEK = Pattern.compile("(?i)peek|확인|조회|읽|inspect|looked at");
	private static final Pattern NEGATED = Pattern.compile("(?i)않|못했|아니|아님|만약|가정|하지 말|(?<![a-z])(?:not|never|if|unless|would)(?![a-z])|n't");
	private static final Pattern OPERAND = Pattern.compile("[\\p{L}\\p{N}_-]{1,12}");
	private static final String SEPARATOR = "(?:\\s*,\\s*(?:and\\s+)?|\\s+and\\s+)";
	private static final String VALUES = OPERAND.pattern() + "(?:" + SEPARATOR + OPERAND.pattern() + "){0,4}";
	private static final Pattern EXPLICIT_OP = Pattern.compile("(?i)(?<![a-z])(push|pop|peek)(?![a-z])");
	private static final Pattern NUMBER = Pattern.compile("(?<![a-zA-Z0-9_.])-?[0-9]+(?![a-zA-Z0-9_.])");
	private static final Pattern TOP = Pattern.compile("(?i)(?:\\btop|맨\\s*위(?:의)?\\s*값)(?:\\s*(?:값)?(?:은|는|이|가|:|=|is))?\\s*(-?[0-9]+)(?![0-9.])");
	private static final Pattern CALL = Pattern.compile("(?i)\\bpush\\s*\\(([^()]*)\\)");
	private static final Pattern CALLS = Pattern.compile("(?i)push\\s*\\([^()]*\\)(?:\\s*,?\\s*push\\s*\\([^()]*\\))*[.!?]?");
	private static final Pattern ENGLISH_PUSH = Pattern.compile("(?i)(?:push(?:ed)?|add(?:ed)?|insert(?:ed)?|placed)\\s+(" + VALUES
			+ ")(?:\\s+in (?:that|this) order)?[.!?]?");
	private static final Pattern KOREAN_PUSH = Pattern.compile("(?i)(?:(?:빈|비어\\s*있는)\\s+(?:정수\\s+)?스택에\\s*)?(" + VALUES
			+ ")(?:을|를)\\s*(?:(?:이\\s*순서로|차례로|차례대로|순서대로)\\s*)?(?:push했다|삽입했다|넣었다|쌓았다|추가했다)[.]?");
	private static final Pattern STACK_ORDER = Pattern.compile("(?i)바닥에서 꼭대기로 (" + VALUES + ")(?:이|가) 쌓이고 top 값은 (" + OPERAND.pattern() + "?)(?:이다|다)");
	private static final Pattern RESET = Pattern.compile("(?i)비웠|삭제|\\b(?:clear(?:ed)?|reset)\\b");
	private static final Pattern RETURN = Pattern.compile("(?i)(?:반환값(?:은|는|이|이?다)?|returns?|returned)\\s*[:=]?\\s*(-?[0-9]+)(?![0-9.])");

	private StackTrace() {
	}

	static List<Step> resolve(Section slide, JsonNode spec, String source) {
		if (!List.of("process", "stack").contains(slide.layout()) || slide.points().size() < 2) {
			return List.of();
		}
		String text = normalize(source);
		if (spec.isMissingNode() || spec.isNull()) {
			return legacy(slide, text);
		}
		List<Step> observed = legacy(slide, text);
		String start = normalize(spec.path("initialQuote").asString(""));
		JsonNode nodes = spec.path("operations");
		if (start.isEmpty() || start.length() > 360 || !EMPTY.matcher(start).find() || NOT_EMPTY.matcher(start).find()
				|| !nodes.isArray()) {
			return observed;
		}
		List<Action> actions = new ArrayList<>();
		for (JsonNode node : nodes) {
			if (actions.size() == slide.points().size()) {
				break;
			}
			JsonNode operands = node.path("values");
			if (!operands.isArray() || operands.size() > 5) {
				break;
			}
			List<String> values = new ArrayList<>();
			for (JsonNode value : operands) {
				if (!value.isString() || !OPERAND.matcher(value.asString()).matches()) {
					break;
				}
				values.add(value.asString());
			}
			if (values.size() != operands.size()) {
				break;
			}
			actions.add(new Action(node.path("operation").asString(""), values, normalize(node.path("quote").asString(""))));
		}
		List<Step> quoted = replay(slide, text, start, actions);
		return quoted.size() >= observed.size() ? quoted : observed;
	}

	static boolean operationLabels(Section slide) {
		return slide.points().stream().allMatch(point -> EXPLICIT_OP.matcher(point.head()).find()
				|| PUSH.matcher(point.head()).find() || POP.matcher(point.head()).find() || PEEK.matcher(point.head()).find());
	}

	private static List<Step> replay(Section slide, String text, String initialQuote, List<Action> actions) {
		int initial = text.indexOf(initialQuote);
		if (actions.isEmpty() || initial < 0 || !actions.getFirst().operation().equals("push")
				|| NOT_EMPTY.matcher(text.substring(Math.max(0, initial - 8), Math.min(text.length(), initial + initialQuote.length() + 8))).find()) {
			return List.of();
		}
		int cursor = initial;
		List<Step> steps = new ArrayList<>();
		List<String> stack = new ArrayList<>();
		for (int i = 0; i < actions.size(); i++) {
			Action action = actions.get(i);
			String quote = action.quote();
			if (quote.isEmpty() || quote.length() > 360) {
				break;
			}
			int position = text.indexOf(quote, i == 0 ? Math.max(0, initial - quote.length() + 1) : cursor);
			// 인용 사이에 빠진 연산이나 생략 구간이 있으면 상태를 확정하지 않는다
			if (position < 0 || !continuous(text, i == 0 ? initial : cursor, position, stack)
					|| !grounded(action, clause(text, position, quote.length())) || !apply(stack, action)) {
				break;
			}
			Step step = new Step(action.operation(), List.copyOf(action.values()), List.copyOf(stack));
			if (!agrees(slide.points().get(i), step) || !observations(quote, step)) {
				break;
			}
			steps.add(step);
			cursor = position + quote.length();
		}
		return steps.size() >= 2 ? List.copyOf(steps) : List.of();
	}

	private static boolean continuous(String text, int priorEnd, int nextStart, List<String> stack) {
		if (nextStart <= priorEnd) {
			return true;
		}
		String gap = text.substring(priorEnd, nextStart);
		if (gap.contains("[…]")) {
			return false;
		}
		for (String sentence : gap.split("[.!?;。]+")) {
			if (PUSH.matcher(sentence).find() || POP.matcher(sentence).find() || PEEK.matcher(sentence).find() || RESET.matcher(sentence).find()) {
				Matcher order = STACK_ORDER.matcher(sentence.strip());
				if (stack.isEmpty() || !order.matches() || !values(order.group(1)).equals(stack) || !order.group(2).equals(stack.getLast())) {
					return false;
				}
			}
		}
		return true;
	}

	private static List<String> values(String operands) {
		return List.of(operands.split("(?i)" + SEPARATOR));
	}

	private static List<String> pushedValues(String clause) {
		if (CALLS.matcher(clause).matches()) {
			List<String> operands = new ArrayList<>();
			Matcher calls = CALL.matcher(clause);
			while (calls.find()) {
				operands.addAll(List.of(calls.group(1).strip().split("\\s*,\\s*", -1)));
			}
			return operands;
		}
		for (Pattern pattern : List.of(ENGLISH_PUSH, KOREAN_PUSH)) {
			Matcher push = pattern.matcher(clause);
			if (push.matches()) {
				return values(push.group(1));
			}
		}
		return List.of();
	}

	private static String clause(String text, int position, int length) {
		int from = position;
		while (from > 0 && position - from < 360 && ".!?;。".indexOf(text.charAt(from - 1)) < 0) {
			from--;
		}
		int to = position + length;
		if (".!?;。".indexOf(text.charAt(to - 1)) < 0) {
			while (to < text.length() && to - position - length < 360 && ".!?;。".indexOf(text.charAt(to)) < 0) {
				to++;
			}
		}
		return text.substring(from, to);
	}

	private static Pattern verb(String operation) {
		return switch (operation) {
			case "push" -> PUSH;
			case "pop" -> POP;
			case "peek" -> PEEK;
			default -> null;
		};
	}

	private static boolean grounded(Action action, String clause) {
		Pattern verb = verb(action.operation());
		if (verb == null || !verb.matcher(action.quote()).find()
				|| !action.values().isEmpty() && NEGATED.matcher(clause).find()) {
			return false;
		}
		Matcher named = EXPLICIT_OP.matcher(clause);
		while (named.find()) {
			if (!named.group().equalsIgnoreCase(action.operation())) {
				return false;
			}
		}
		if ("push".equals(action.operation()) && !pushedValues(clause.strip()).equals(action.values())) {
			return false;
		}
		int offset = 0;
		for (String value : action.values()) {
			Matcher token = Pattern.compile("(?<![a-zA-Z0-9_.-])" + Pattern.quote(value) + "(?![a-zA-Z0-9_]|\\.[0-9])").matcher(action.quote());
			if (!token.find(offset)) {
				return false;
			}
			offset = token.end();
		}
		return !action.values().isEmpty() || EMPTY.matcher(action.quote()).find()
				|| action.quote().matches("(?i).*(없|않|underflow|no value|nothing).*");
	}

	private static boolean apply(List<String> stack, Action action) {
		List<String> values = action.values();
		if ("push".equals(action.operation())) {
			if (values.isEmpty() || stack.size() + values.size() > 5) {
				return false;
			}
			stack.addAll(values);
			return true;
		}
		if (!List.of("pop", "peek").contains(action.operation())) {
			return false;
		}
		if (stack.isEmpty()) {
			return values.isEmpty();
		}
		if (values.size() != 1 || !values.getFirst().equals(stack.getLast())) {
			return false;
		}
		if ("pop".equals(action.operation())) {
			stack.removeLast();
		}
		return true;
	}

	private static boolean agrees(Point point, Step step) {
		String heading = point.head().toLowerCase(Locale.ROOT);
		Matcher explicit = EXPLICIT_OP.matcher(heading);
		if (explicit.find() && (!explicit.group().equals(step.operation()) || explicit.find())) {
			return false;
		}
		if (!verb(step.operation()).matcher(heading).find()) {
			return false;
		}
		List<String> numbers = NUMBER.matcher(heading).results().map(m -> m.group()).toList();
		if (!numbers.isEmpty() && !numbers.equals(step.values())) {
			return false;
		}
		Matcher simple = SIMPLE_VALUES.matcher(point.head());
		if (simple.matches() && !List.of(simple.group(2).split("\\s*,\\s*")).equals(step.values())) {
			return false;
		}
		return observations(point.body() + " " + point.figure(), step);
	}

	private static boolean observations(String text, Step step) {
		Matcher top = TOP.matcher(text);
		while (top.find()) {
			if (step.bottomToTop().isEmpty() || !step.bottomToTop().getLast().equals(top.group(1))) {
				return false;
			}
		}
		if (!step.operation().equals("push")) {
			Matcher returned = RETURN.matcher(text);
			if (returned.find() && (step.values().isEmpty() || !step.values().getFirst().equals(returned.group(1)))) {
				return false;
			}
		}
		return true;
	}

	private static String normalize(String value) {
		return value.strip().replaceAll("\\s+", " ");
	}

	private static final Pattern SIMPLE_VALUES = Pattern.compile("(?i)(?:(?:첫|둘째|두 번째|셋째)\\s*)?(push|pop|peek)\\s+([a-zA-Z0-9_-]+(?:\\s*,\\s*[a-zA-Z0-9_-]+){0,4})");
	private static final String INTEGERS = "-?[0-9]{1,8}(?:\\s*,\\s*-?[0-9]{1,8}){0,4}";
	private static final Pattern LEGACY_HEAD = Pattern.compile("(?i)(?:(?:첫(?:\\s*번째)?|둘째|두\\s*번째|셋째)\\s*)?(push|pop|peek)\\s+(" + INTEGERS + ")");
	private static final Pattern LEGACY_INITIAL = Pattern.compile("(?:^|(?<=[.!?])\\s+)((?:빈|비어\\s*있는)\\s+(?:정수\\s+)?스택에\\s*(" + INTEGERS
			+ ")(?:을|를)\\s*(?:(?:이\\s*순서로|차례로|차례대로|순서대로)\\s*)?(?:push했다|삽입했다|넣었다))(?=[.]|$)", Pattern.CASE_INSENSITIVE);

	// 이전 응답에서 피연산자를 명시한 연속 단계만 복원한다
	private static List<Step> legacy(Section slide, String text) {
		Matcher initial = LEGACY_INITIAL.matcher(text);
		if (!initial.find()) {
			return List.of();
		}
		String start = initial.group(1);
		List<String> initialValues = List.of(initial.group(2).split("\\s*,\\s*"));
		int cursor = initial.end();
		if (initial.find()) {
			return List.of();
		}
		List<Action> actions = new ArrayList<>();
		for (int i = 0; i < slide.points().size(); i++) {
			Matcher head = LEGACY_HEAD.matcher(slide.points().get(i).head());
			if (!head.matches()) {
				break;
			}
			List<String> values = List.of(head.group(2).split("\\s*,\\s*"));
			String op = head.group(1).toLowerCase(Locale.ROOT);
			if (i == 0) {
				if (!op.equals("push") || !values.equals(initialValues)) {
					break;
				}
				actions.add(new Action(op, values, start));
				continue;
			}
			if (values.size() != 1 || op.equals("push")) {
				break;
			}
			String value = Pattern.quote(values.getFirst());
			String observed = op.equals("peek")
					? "peek(?:를 호출하면|하면) (?:남은 )?" + value + "(?:을|를) 확인"
					: "(?:pop의 반환값은 " + value + "(?:이며|이고|이다)|pop하면 " + value + "(?:을|를) 반환)";
			Matcher reported = Pattern.compile("(?:^|(?<=[.])\\s+)((?:(?:첫|둘째|두\\s*번째|셋째|다시)\\s*)?"
					+ observed + "[^.]*)(?=[.]|$)", Pattern.CASE_INSENSITIVE).matcher(text);
			if (!reported.find(cursor)) {
				break;
			}
			actions.add(new Action(op, values, reported.group(1)));
			cursor = reported.end();
		}
		return replay(slide, text, start, actions);
	}
}
