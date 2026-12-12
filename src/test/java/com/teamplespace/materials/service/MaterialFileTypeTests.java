package com.teamplespace.materials.service;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.UUID;

import javax.imageio.ImageIO;

import org.apache.poi.xslf.usermodel.XMLSlideShow;
import org.apache.poi.xwpf.usermodel.XWPFDocument;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import com.teamplespace.materials.infra.FileStorage;

import static org.assertj.core.api.Assertions.assertThat;

class MaterialFileTypeTests {
	@TempDir Path directory;

	@Test
	void wordAndPowerPointAreDistinctAndExtractRealText() throws Exception {
		var analysis = new MaterialAnalysis(null, null, new FileStorage(directory.toString(), null), null, null);
		var word = directory.resolve("report.docx");
		try (var doc = new XWPFDocument(); var out = Files.newOutputStream(word)) {
			doc.createParagraph().createRun().setText("연결 리스트는 노드로 구성됩니다");
			doc.write(out);
		}
		assertThat(MaterialFileType.DOCX.matches(word)).isTrue();
		assertThat(MaterialFileType.PPTX.matches(word)).isFalse();
		var body = analysis.office(UUID.randomUUID(), "report.docx", new byte[32], MaterialFileType.DOCX);
		assertThat(body.text()).contains("연결 리스트는 노드로 구성됩니다");
		assertThat(body.pageCount()).isNull();

		var ppt = directory.resolve("report.pptx");
		try (var slideShow = new XMLSlideShow(); var out = Files.newOutputStream(ppt)) {
			slideShow.createSlide().createTextBox().setText("첫 번째 페이지");
			slideShow.createSlide().createTextBox().setText("마지막 페이지");
			slideShow.write(out);
		}
		assertThat(MaterialFileType.PPTX.matches(ppt)).isTrue();
		assertThat(MaterialFileType.DOCX.matches(ppt)).isFalse();
		var deck = analysis.office(UUID.randomUUID(), "report.pptx", new byte[32], MaterialFileType.PPTX);
		assertThat(deck.pageCount()).isEqualTo(2);
		assertThat(deck.chunks()).extracting(MaterialAnalysis.Chunk::page).containsExactly(1, 2);
		assertThat(deck.text()).contains("첫 번째 페이지", "마지막 페이지");
	}

	@Test
	void namedStreamsAloneAreNotReadableOfficeDocuments() throws Exception {
		for (var entry : java.util.Map.of("WordDocument", MaterialFileType.DOC, "PowerPoint Document", MaterialFileType.PPT).entrySet()) {
			var file = directory.resolve(entry.getValue().extension);
			try (var container = new org.apache.poi.poifs.filesystem.POIFSFileSystem(); var out = Files.newOutputStream(file)) {
				container.createDocument(new java.io.ByteArrayInputStream(new byte[8]), entry.getKey());
				container.writeFilesystem(out);
			}
			assertThat(entry.getValue().matches(file)).isFalse();
			assertThat((entry.getValue() == MaterialFileType.PPT ? MaterialFileType.DOC : MaterialFileType.PPT).matches(file)).isFalse();
		}
	}

	@Test
	void legacyWordAndPowerPointCanBeOpenedInTheirOwnFormat() throws Exception {
		var word = Path.of("src/test/resources/materials/empty.doc");
		assertThat(MaterialFileType.DOC.matches(word)).isTrue();
		assertThat(MaterialFileType.PPT.matches(word)).isFalse();
		var slideFile = directory.resolve("lesson.ppt");
		try (var slides = new org.apache.poi.hslf.usermodel.HSLFSlideShow(); var out = Files.newOutputStream(slideFile)) {
			slides.createSlide();
			slides.write(out);
		}
		assertThat(MaterialFileType.PPT.matches(slideFile)).isTrue();
		assertThat(MaterialFileType.DOC.matches(slideFile)).isFalse();
	}

	@Test
	void imageTypeUsesTheActualBytes() throws Exception {
		var file = directory.resolve("photo.jpg");
		var image = new BufferedImage(12, 10, BufferedImage.TYPE_INT_RGB);
		ImageIO.write(image, "png", file.toFile());
		assertThat(MaterialFileType.PNG.matches(file)).isTrue();
		assertThat(MaterialFileType.JPEG.matches(file)).isFalse();
		assertThat(MaterialFileType.DOC.matches(file)).isFalse();
		ImageIO.write(image, "jpeg", file.toFile());
		assertThat(MaterialFileType.JPEG.matches(file)).isTrue();
		assertThat(MaterialFileType.PNG.matches(file)).isFalse();
		byte[] jpeg = Files.readAllBytes(file);
		Files.write(file, java.util.Arrays.copyOf(jpeg, jpeg.length - 2));
		assertThat(MaterialFileType.JPEG.matches(file)).isFalse();
	}

	@Test
	void imageUploadsAcceptGifAndWebpButNotSvg() throws Exception {
		var file = directory.resolve("picture");
		ImageIO.write(new BufferedImage(4, 4, BufferedImage.TYPE_INT_RGB), "gif", file.toFile());
		assertThat(MaterialFileType.image(file)).isEqualTo(MaterialFileType.GIF);
		// 1x1 무손실 WebP
		byte[] webp = java.util.HexFormat.of().parseHex(
				"524946461a000000574542505650384c0d0000002f00000010071011118888fe0700");
		Files.write(file, webp);
		assertThat(MaterialFileType.image(file)).isEqualTo(MaterialFileType.WEBP);
		Files.write(file, java.util.Arrays.copyOf(webp, webp.length - 1));
		assertThat(MaterialFileType.image(file)).isNull();
		Files.writeString(file, "<svg xmlns=\"http://www.w3.org/2000/svg\"/>");
		assertThat(MaterialFileType.image(file)).isNull();
		assertThat(MaterialFileType.PNG.allows("image")).isTrue();
		assertThat(MaterialFileType.GIF.allows("material_file")).isFalse();
	}
}
