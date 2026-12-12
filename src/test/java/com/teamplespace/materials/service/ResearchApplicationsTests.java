package com.teamplespace.materials.service;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.clearInvocations;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.util.Map;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import com.teamplespace.processing.service.JobQueue;

import tools.jackson.databind.ObjectMapper;

class ResearchApplicationsTests {

	@Test
	void previewAndSavedSourceLabelsUseTheSameMarkdownEscaping() {
		var json = new ObjectMapper();
		var result = json.createObjectNode().put("markdown", "연결 리스트의 노드는 주소로 이어진다 [1]");
		result.putArray("sources").addObject().put("title", "연결 [노드] \\ 주소").put("url", "https://example.org/list");
		assertThat(ResearchApplications.markdown(result)).isEqualTo("""
				> AI 자료 조사로 정리한 내용이에요. 출처에서 사실을 확인해 주세요.

				연결 리스트의 노드는 주소로 이어진다 [1]

				## 출처

				1. [연결 \\[노드\\] \\\\ 주소](<https://example.org/list>)
				""");
	}

	@ParameterizedTest
	@ValueSource(strings = {"append", "revise", "organize"})
	void workerPublishesTheRequestedChangeToTheExistingNote(String operation) {
		var json = new ObjectMapper();
		var materials = mock(MaterialService.class);
		var applications = new ResearchApplications(materials, null, json, null, null, null, null);
		UUID project = UUID.randomUUID(), actor = UUID.randomUUID(), material = UUID.randomUUID(), revision = UUID.randomUUID();
		var target = new ResearchApplications.Target(material, operation, "참고 문헌", "file", revision, 2, 3, "기존 메모", 0, 0);
		var snapshot = json.createObjectNode();
		snapshot.set("target", json.valueToTree(target));
		var job = new JobQueue.Job(UUID.randomUUID(), project, actor, "material_research", "project", project,
				"running", snapshot, 1, 3, false);
		when(materials.find(material, true)).thenReturn(new MaterialService.Row(material, project, actor, "file", "참고 문헌",
				"ready", revision, 2, false, 0));
		when(materials.note(actor, material)).thenReturn(Map.of("version", 3L));
		var result = json.createObjectNode().put("markdown", "구체적인 근거 [1]");
		result.putArray("sources").addObject().put("title", "출처").put("url", "https://example.org");
		String expected = "append".equals(operation) ? "기존 메모\n\n" + ResearchApplications.markdown(result)
				: result.get("markdown").asString();
		applications.publish(job, result);
		verify(materials).saveNote(actor, material, new MaterialService.NoteRequest(3L, expected));
		assertThat(result.path("appliedMaterialId").asString()).isEqualTo(material.toString());

		clearInvocations(materials);
		when(materials.note(actor, material)).thenReturn(Map.of("version", 4L));
		var changed = json.createObjectNode().put("markdown", "새 조사");
		changed.putArray("sources");
		applications.publish(job, changed);
		verify(materials, never()).saveNote(eq(actor), eq(material), any());
		assertThat(changed.path("applicationConflict").asBoolean()).isTrue();
		assertThat(changed.has("appliedMaterialId")).isFalse();
	}
}
