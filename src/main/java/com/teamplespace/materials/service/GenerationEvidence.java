package com.teamplespace.materials.service;

import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Service
public class GenerationEvidence {

	public record Source(UUID materialId, long materialVersion, UUID revisionId, long sourceVersion, long noteVersion) {
	}

	public record Evidence(Source reference, String title, String text, String note) {
		public void write(ObjectNode item, int number) {
			item.put("number", number).put("title", title).put("text", text);
			if (!note.isBlank()) {
				item.put("note", note);
			}
		}
	}

	private final JdbcClient jdbc;
	private final ObjectMapper json;

	public GenerationEvidence(JdbcClient jdbc, ObjectMapper json) {
		this.jdbc = jdbc;
		this.json = json;
	}

	public List<Evidence> read(UUID projectId, List<UUID> ids, boolean withText) {
		String query = """
				WITH selected_materials AS (
					SELECT selected.position AS seq, BIN_TO_UUID(m.id) AS material_id, m.version AS material_version,
					       BIN_TO_UUID(r.id) AS revision_id, r.revision_no, m.title, COALESCE(n.version, 0) AS note_version,
					       COALESCE(NULLIF(r.markdown, ''), r.extracted_text, '') AS body, COALESCE(n.markdown, '') AS note
					FROM JSON_TABLE(:ids, '$[*]' COLUMNS (
					     position FOR ORDINALITY, material_id VARCHAR(36) PATH '$')) selected
					JOIN materials m ON m.id = UUID_TO_BIN(selected.material_id)
					JOIN material_revisions r ON r.id = m.current_revision_id AND r.project_id = m.project_id AND r.material_id = m.id
					LEFT JOIN material_notes n ON n.material_id = m.id AND n.project_id = m.project_id
					WHERE m.project_id = UUID_TO_BIN(:project) AND m.state = 'ready' AND m.deleted_at IS NULL
				)
				SELECT material_id, material_version, revision_id, revision_no, title, note_version, %s AS body, %s AS note
				FROM selected_materials ORDER BY seq
				""".formatted(passages("body", ":bodyBudget"), passages("note", ":noteBudget"));
		return jdbc.sql(query).param("ids", json.writeValueAsString(ids)).param("project", projectId.toString())
			.param("withText", withText).param("bodyBudget", Math.min(16_000, 48_000 / ids.size()))
			.param("noteBudget", Math.min(4_000, 12_000 / ids.size()))
			.query((rs, unused) -> new Evidence(new Source(UUID.fromString(rs.getString("material_id")),
				rs.getLong("material_version"), UUID.fromString(rs.getString("revision_id")), rs.getLong("revision_no"),
				rs.getLong("note_version")), rs.getString("title"), rs.getString("body"), rs.getString("note"))).list();
	}

	// 긴 문서는 처음과 중간, 끝을 발췌하고 빠진 구간을 표시한다
	private static String passages(String column, String budget) {
		return """
				CASE WHEN NOT :withText THEN ''
				     WHEN CHAR_LENGTH(%1$s) <= %2$s THEN %1$s
				     ELSE CONCAT(LEFT(%1$s, %2$s DIV 3), '\n[…]\n',
				                 SUBSTRING(%1$s, 1 + (CHAR_LENGTH(%1$s) - (%2$s DIV 3)) DIV 2, %2$s DIV 3), '\n[…]\n',
				                 RIGHT(%1$s, %2$s DIV 3)) END
				""".formatted(column, budget);
	}
}
