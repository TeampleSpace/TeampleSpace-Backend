package com.teamplespace.presentation.export;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.awt.image.BufferedImage;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HexFormat;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Stream;

import javax.imageio.ImageIO;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xslf.usermodel.XSLFAutoShape;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.teamplespace.materials.service.UploadService;
import com.teamplespace.materials.service.UploadService.StoredFile;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.json.JsonMapper;

class PptxExportTests {

	private final JsonMapper json = JsonMapper.builder().build();

	@TempDir
	Path folder;

	@Test
	void unknownElementsAndMissingImagesBecomePlaceholders() throws Exception {
		JsonNode document = json.readTree("""
				{"canvas":{"width":1280,"height":720},"slides":[
				  {"elements":[
				    {"type":"video","geometry":{"x":10,"y":20,"width":100,"height":50,"rotation":-30,"z":1},"content":{}},
				    {"type":"image","geometry":{"x":0,"y":0,"width":80,"height":40,"rotation":0,"z":2},
				     "content":{"fileObjectId":"gone","alt":"사라진 그림"},"style":{}}]},
				  {"elements":[]}]}
				""");
		var out = new ByteArrayOutputStream();
		PptxExport.write(document, Map.of(), out);
		try (XMLSlideShow ppt = new XMLSlideShow(new ByteArrayInputStream(out.toByteArray()))) {
			assertThat(ppt.getSlides()).hasSize(2);
			var shapes = ppt.getSlides().get(0).getShapes();
			assertThat(shapes).hasSize(2);
			assertThat(((XSLFAutoShape) shapes.get(0)).getText()).isEqualTo(PptxExport.NOT_SUPPORTED);
			assertThat(((XSLFAutoShape) shapes.get(0)).getRotation()).isEqualTo(330);
			assertThat(shapes.get(0).getAnchor().getX()).isEqualTo(7.5);
			assertThat(((XSLFAutoShape) shapes.get(1)).getText()).isEqualTo("이미지를 불러오지 못했어요");
			assertThat(ppt.getSlides().get(1).getShapes()).isEmpty();
		}
	}

	@Test
	void busyServerRefusesBeforeReadingTheDocument() {
		var export = new PresentationExport(null, null, null, 0, 1, 1);
		assertThatThrownBy(() -> export.export(UUID.randomUUID(), UUID.randomUUID(), "pptx"))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.RATE_LIMITED));
	}

	@Test
	void documentsWithTooManyPartsAreRefusedBeforeConversion() throws Exception {
		JsonNode document = json.readTree("""
				{"slides":[{"elements":[{"type":"text","content":{"text":"가\\n나\\n다"}},{"type":"shape","content":{}}]},
				  {"elements":[{"type":"image","content":{}}]}]}
				""");
		PresentationExport.requireParts(document, 25);
		assertThatThrownBy(() -> PresentationExport.requireParts(document, 24))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));

		// 빈 슬라이드도 한 장을 10으로 센다
		JsonNode empty = json.readTree("{\"slides\":[" + String.join(",", java.util.Collections.nCopies(8, "{\"elements\":[]}")) + "]}");
		PresentationExport.requireParts(empty, 80);
		assertThatThrownBy(() -> PresentationExport.requireParts(empty, 79))
			.isInstanceOfSatisfying(ApiException.class, e -> assertThat(e.code()).isEqualTo(ErrorCode.VALIDATION_FAILED));
	}

	@Test
	void fileNamesDropCharactersFileSystemsRefuse() {
		assertThat(PresentationExport.fileName("발표: 최종/본?")).isEqualTo("발표_ 최종_본_");
		assertThat(PresentationExport.fileName("  ")).isEqualTo("presentation");
	}

	@Test
	void failedExportLeavesNoTemporaryFile() throws Exception {
		long before = exportFiles();
		assertThatThrownBy(() -> PresentationExport.temporary("pptx", out -> {
			out.write(1);
			throw new IOException("중간에 실패");
		})).isInstanceOf(java.io.UncheckedIOException.class);
		assertThatThrownBy(() -> PresentationExport.temporary("pptx", out -> {
			throw new IllegalStateException("깨진 문서");
		})).isInstanceOf(IllegalStateException.class);
		assertThat(exportFiles()).isEqualTo(before);
		Path made = PresentationExport.temporary("pptx", out -> out.write(7));
		assertThat(Files.readAllBytes(made)).containsExactly(7);
		Files.delete(made);
	}

	@Test
	void uploadedImagesAreReadWithoutTrustingThem() throws Exception {
		var picture = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", picture);
		byte[] png = picture.toByteArray();
		assertThat(PresentationExport.read(file("a.png", png, "image/png")).bytes()).isEqualTo(png);
		assertThat(PresentationExport.read(file("b.png", "PNG 아님".getBytes(StandardCharsets.UTF_8), "image/png"))).isNull();
		assertThat(PresentationExport.read(file("c.png", png, "image/svg+xml"))).isNull();

		// WebP는 PNG로 바꿔 넣는다
		byte[] dot = HexFormat.of().parseHex("524946461a000000574542505650384c0d0000002f00000010071011118888fe0700");
		PptxExport.Image converted = PresentationExport.read(file("d.webp", dot, "image/webp"));
		assertThat(converted.type().name()).isEqualTo("PNG");
		assertThat(ImageIO.read(new ByteArrayInputStream(converted.bytes())).getWidth()).isEqualTo(1);

		// 머리에 적힌 크기가 상한을 넘으면 풀지 않는다
		byte[] huge = webpHeader(10000, 10000);
		try (var input = ImageIO.createImageInputStream(new ByteArrayInputStream(huge))) {
			var reader = ImageIO.getImageReaders(input).next();
			reader.setInput(input);
			assertThat((long) reader.getWidth(0) * reader.getHeight(0)).isGreaterThan(PresentationExport.WEBP_PIXELS_MAX);
		}
		assertThat(PresentationExport.read(file("e.webp", huge, "image/webp"))).isNull();
	}

	@Test
	void webpPastTheDecodeBudgetBecomesPlaceholders() throws Exception {
		var picture = new ByteArrayOutputStream();
		ImageIO.write(new BufferedImage(4, 3, BufferedImage.TYPE_INT_RGB), "png", picture);
		byte[] dot = HexFormat.of().parseHex("524946461a000000574542505650384c0d0000002f00000010071011118888fe0700");
		UUID actor = UUID.randomUUID();
		UUID project = UUID.randomUUID();
		UUID webp = UUID.randomUUID();
		UUID png = UUID.randomUUID();
		UploadService uploads = mock(UploadService.class);
		when(uploads.image(actor, project, webp)).thenReturn(file("w.webp", dot, "image/webp"));
		when(uploads.image(actor, project, png)).thenReturn(file("p.png", picture.toByteArray(), "image/png"));
		Set<String> ids = new LinkedHashSet<>(List.of(webp.toString(), png.toString()));

		// 예산이 0이면 WebP는 풀지 않고 자리 표시로 두고 다른 형식은 그대로 넣는다
		assertThat(new PresentationExport(null, uploads, null, 1, 1 << 20, 0).images(actor, project, ids))
			.containsOnlyKeys(png.toString());
		assertThat(new PresentationExport(null, uploads, null, 1, 1 << 20, 10_000).images(actor, project, ids))
			.containsOnlyKeys(webp.toString(), png.toString());
	}

	private StoredFile file(String name, byte[] bytes, String mime) throws IOException {
		return new StoredFile(Files.write(folder.resolve(name), bytes), mime, name);
	}

	// 무손실 WebP의 머리만 있는 파일. 가로와 세로는 머리에서 읽는다
	private static byte[] webpHeader(int width, int height) {
		ByteBuffer buffer = ByteBuffer.allocate(34).order(ByteOrder.LITTLE_ENDIAN);
		buffer.put("RIFF".getBytes(StandardCharsets.US_ASCII)).putInt(26).put("WEBP".getBytes(StandardCharsets.US_ASCII));
		buffer.put("VP8L".getBytes(StandardCharsets.US_ASCII)).putInt(13).put((byte) 0x2f);
		buffer.putInt((width - 1) | (height - 1) << 14);
		return buffer.array();
	}

	private static long exportFiles() throws IOException {
		try (Stream<Path> files = Files.list(Path.of(System.getProperty("java.io.tmpdir")))) {
			return files.filter(path -> path.getFileName().toString().startsWith("teamplespace-export-")).count();
		}
	}

}
