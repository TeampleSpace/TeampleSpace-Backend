package com.teamplespace.materials.infra;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Map;

import com.teamplespace.processing.service.JobFailure;

import tools.jackson.databind.JsonNode;

// 모델은 바꿀 구간만 돌려주고 나머지 본문은 서버가 원문에서 복원한다
final class ResearchEdits {

	private static final int MAX_EDITS = 48;
	private static final int MAX_EDIT_CHARS = 16_000;

	private record Change(int start, int end, String replacement) { }

	private final List<String> blocks;

	ResearchEdits(String text) {
		blocks = new ArrayList<>();
		int start = 0;
		for (int i = 0; i < text.length(); i++) {
			if (text.charAt(i) == '\n' && (i - start >= 1000 || (i - start >= 160 && i > 0 && text.charAt(i - 1) == '\n'))) {
				blocks.add(text.substring(start, i + 1));
				start = i + 1;
			}
		}
		if (start < text.length() || blocks.isEmpty()) {
			blocks.add(text.substring(start));
		}
	}

	List<String> blocks() {
		return List.copyOf(blocks);
	}

	String apply(JsonNode output, Map<Integer, Integer> citations, List<OpenAiResearchClient.Source> sources) {
		JsonNode order = output.path("order");
		JsonNode edits = output.path("edits");
		if (!edits.isArray() || edits.size() > MAX_EDITS || !order.isArray()
				|| (!order.isEmpty() && order.size() != blocks.size())) {
			throw invalid();
		}
		List<List<Change>> changes = new ArrayList<>();
		for (int i = 0; i < blocks.size(); i++) {
			changes.add(new ArrayList<>());
		}
		int size = 0;
		int linkedSize = 0;
		for (JsonNode edit : edits) {
			int index = index(edit.path("block"));
			JsonNode before = edit.path("before");
			JsonNode after = edit.path("after");
			if (!before.isString() || !after.isString()) {
				throw invalid();
			}
			String old = before.asString();
			String replacement = after.asString();
			size += old.length() + replacement.length();
			if (size > MAX_EDIT_CHARS) {
				throw invalid();
			}
			String block = blocks.get(index);
			int start = block.indexOf(old);
			if (start < 0 || (!old.isEmpty() && block.indexOf(old, start + 1) >= 0)) {
				throw invalid();
			}
			String linked = OpenAiResearchClient.linkCitations(replacement, citations, sources);
			linkedSize += linked.length();
			if (linkedSize > 100_000) {
				throw invalid();
			}
			changes.get(index).add(new Change(start, start + old.length(), linked));
		}
		StringBuilder result = new StringBuilder();
		var seen = new HashSet<Integer>();
		for (int i = 0; i < blocks.size(); i++) {
			int id = order.isEmpty() ? i : index(order.get(i));
			if (!seen.add(id)) {
				throw invalid();
			}
			String block = blocks.get(id);
			var ranges = changes.get(id);
			ranges.sort(Comparator.comparingInt(Change::start));
			if (!order.isEmpty() && !result.isEmpty() && result.charAt(result.length() - 1) != '\n') {
				result.append('\n');
			}
			int pos = 0;
			int lastStart = -1;
			for (Change change : ranges) {
				if (change.start() < pos || change.start() == lastStart) {
					throw invalid();
				}
				result.append(block, pos, change.start()).append(change.replacement());
				pos = change.end();
				lastStart = change.start();
			}
			result.append(block, pos, block.length());
		}
		String markdown = result.toString();
		if (markdown.isBlank() || markdown.length() > 100_000) {
			throw invalid();
		}
		return markdown;
	}

	private int index(JsonNode value) {
		if (!value.isIntegralNumber() || !value.canConvertToInt() || value.asInt() < 0 || value.asInt() >= blocks.size()) {
			throw invalid();
		}
		return value.asInt();
	}

	private static JobFailure invalid() {
		return new JobFailure("JOB_RESEARCH_INVALID_RESULT", "조사 결과를 원문과 대조할 수 없어요. 편집할 부분을 좁혀 다시 요청해 주세요.", false);
	}
}
