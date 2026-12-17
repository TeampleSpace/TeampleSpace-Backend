package com.teamplespace.presentation.export;

import static org.assertj.core.api.Assertions.assertThatCode;

import java.io.ByteArrayOutputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import org.junit.jupiter.api.Test;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;
import tools.jackson.databind.node.ObjectNode;

// 저장은 되는 극단값이 내보내기 전체를 막지 않는지 본다
class ExportLimitsTests {

	private static final JsonMapper JSON = JsonMapper.builder().build();

	private static final List<String> EXAMPLES = List.of("element-text-ranges.json", "element-shape-star.json",
			"element-table.json", "element-chart.json");

	private static ObjectNode example(String file) throws Exception {
		return (ObjectNode) JSON.readTree(Files.readString(Path.of("contracts/examples/" + file)));
	}

	private static void export(ObjectNode element) throws Exception {
		ObjectNode deck = (ObjectNode) JSON.readTree(Files.readString(Path.of("contracts/examples/presentation.json")));
		deck.putArray("slides").addObject().put("id", "s").putArray("elements").add(element);
		JsonNode limited = PresentationExport.limited(deck);
		assertThatCode(() -> PdfExport.write(limited, id -> null, new ByteArrayOutputStream())).doesNotThrowAnyException();
		assertThatCode(() -> PptxExport.write(limited, Map.of(), Map.of(), new ByteArrayOutputStream()))
			.doesNotThrowAnyException();
	}

	@Test
	void hugeAndTinyGeometryStillExports() throws Exception {
		for (String file : EXAMPLES) {
			for (double v : new double[] { 1e-9, 1e6, -1e6, 1e8, -1e8 }) {
				ObjectNode element = example(file);
				((ObjectNode) element.get("geometry")).put("x", v).put("y", v);
				export(element);
				element = example(file);
				((ObjectNode) element.get("geometry")).put("width", Math.abs(v)).put("height", Math.abs(v));
				export(element);
				element = example(file);
				((ObjectNode) element.get("geometry")).put("width", Math.abs(v)).put("height", 100);
				export(element);
			}
		}
	}

	@Test
	void hugeWidthsAndLineHeightsStillExport() throws Exception {
		for (String file : EXAMPLES) {
			for (String name : List.of("lineHeight", "strokeWidth", "borderWidth", "cornerRadius", "fontSize")) {
				for (double v : name.equals("fontSize") ? new double[] { 1e-300, 1, 400 } : new double[] { 1e-300, 1, 1e300 }) {
					ObjectNode element = example(file);
					ObjectNode style = (ObjectNode) element.get("style");
					if (style.has(name) || name.equals("lineHeight") || name.equals("cornerRadius")) {
						style.put(name, v);
					}
					export(element);
				}
			}
		}
	}

}
