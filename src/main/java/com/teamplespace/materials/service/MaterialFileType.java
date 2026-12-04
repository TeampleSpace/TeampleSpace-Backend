package com.teamplespace.materials.service;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.zip.ZipFile;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.imageio.ImageIO;
import javax.imageio.stream.ImageInputStream;

import org.apache.poi.openxml4j.opc.OPCPackage;
import org.apache.poi.openxml4j.opc.PackageAccess;
import org.apache.poi.openxml4j.opc.PackageRelationshipTypes;
import org.apache.poi.openxml4j.exceptions.InvalidFormatException;
import org.apache.poi.poifs.filesystem.POIFSFileSystem;
import org.apache.poi.hwpf.HWPFDocument;
import org.apache.poi.hslf.usermodel.HSLFSlideShow;

public enum MaterialFileType {
	PDF("application/pdf", "pdf"),
	PPTX("application/vnd.openxmlformats-officedocument.presentationml.presentation", "pptx"),
	DOCX("application/vnd.openxmlformats-officedocument.wordprocessingml.document", "docx"),
	PPT("application/vnd.ms-powerpoint", "ppt"),
	DOC("application/msword", "doc"),
	PNG("image/png", "png"),
	JPEG("image/jpeg", "jpg");

	final String mime;
	final String extension;

	MaterialFileType(String mime, String extension) {
		this.mime = mime;
		this.extension = extension;
	}

	boolean acceptsName(String fileName) {
		String lower = fileName.toLowerCase(java.util.Locale.ROOT);
		return this == PDF || lower.endsWith("." + extension) || (this == JPEG && lower.endsWith(".jpeg"));
	}

	String kind() {
		return this == PDF ? "material_pdf" : "material_file";
	}

	static MaterialFileType fromMime(String mime) {
		return Arrays.stream(values()).filter(type -> type.mime.equals(mime)).findFirst().orElse(null);
	}

	public static List<Map<String, Object>> capabilities(long maxBytes) {
		return Arrays.stream(values()).map(type -> Map.<String, Object>of(
			"kind", type.kind(), "mimeType", type.mime, "maxBytes", maxBytes)).toList();
	}

	boolean matches(Path path) {
		try {
			return switch (this) {
				case PDF -> {
					try (var stream = Files.newInputStream(path)) {
						String head = new String(stream.readNBytes(1024), java.nio.charset.StandardCharsets.ISO_8859_1);
						yield head.contains("%PDF-");
					}
				}
				case PPTX, DOCX -> validPackage(path);
				case PPT, DOC -> validLegacyOffice(path);
				case PNG, JPEG -> validImage(path);
			};
		} catch (IOException | RuntimeException ex) {
			return false;
		}
	}

	private boolean validLegacyOffice(Path path) throws IOException {
		try (var container = new POIFSFileSystem(path.toFile(), true)) {
			if (this == PPT) {
				try (var slides = new HSLFSlideShow(container)) {
					return slides.getDocumentRecord() != null;
				}
			}
			try (var document = new HWPFDocument(container)) {
				return document.getRange() != null;
			}
		}
	}

	private boolean validPackage(Path path) throws IOException {
		try (ZipFile zip = new ZipFile(path.toFile())) {
			if (zip.size() > 10_000 || zip.getEntry("[Content_Types].xml") == null
					|| zip.getEntry(this == PPTX ? "ppt/presentation.xml" : "word/document.xml") == null) return false;
			long total = 0;
			for (var entries = zip.entries(); entries.hasMoreElements();) {
				long size = entries.nextElement().getSize();
				if (size < 0 || size > 64L * 1024 * 1024 - total) return false;
				total += size;
			}
		}
		String content = this == PPTX ? "application/vnd.openxmlformats-officedocument.presentationml.presentation.main+xml"
			: "application/vnd.openxmlformats-officedocument.wordprocessingml.document.main+xml";
		try (OPCPackage pkg = OPCPackage.open(path.toFile(), PackageAccess.READ)) {
			var roots = pkg.getPartsByRelationshipType(PackageRelationshipTypes.CORE_DOCUMENT);
			return roots.size() == 1 && content.equals(roots.getFirst().getContentType());
		} catch (InvalidFormatException ex) {
			return false;
		}
	}

	private boolean validImage(Path path) throws IOException {
		try (ImageInputStream stream = ImageIO.createImageInputStream(path.toFile())) {
			var readers = ImageIO.getImageReaders(stream);
			if (!readers.hasNext()) return false;
			var reader = readers.next();
			try {
				reader.setInput(stream);
				if (!reader.getFormatName().equalsIgnoreCase(name())) return false;
				int width = reader.getWidth(0);
				int height = reader.getHeight(0);
				if (width < 1 || height < 1 || (long) width * height > 100_000_000) return false;
				int scale = Math.max(1, Math.ceilDiv(Math.max(width, height), 1024));
				var parameters = reader.getDefaultReadParam();
				parameters.setSourceSubsampling(scale, scale, 0, 0);
				var warned = new AtomicBoolean();
				reader.addIIOReadWarningListener((source, warning) -> warned.set(true));
				return reader.read(0, parameters) != null && !warned.get();
			} finally {
				reader.dispose();
			}
		}
	}
}
