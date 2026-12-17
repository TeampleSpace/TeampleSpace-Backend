package com.teamplespace.presentation.export;

import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.awt.image.WritableRaster;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.OutputStream;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.Semaphore;

import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriteParam;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

import org.apache.fontbox.ttf.OTFParser;
import org.apache.fontbox.ttf.TTFParser;
import org.apache.fontbox.ttf.TrueTypeFont;
import org.apache.pdfbox.io.RandomAccessReadBuffer;
import org.apache.poi.sl.usermodel.PictureData.PictureType;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Component;

import com.teamplespace.materials.service.UploadService;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.presentation.service.PresentationSnapshots;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 요청 시점의 발표 문서를 한 번 읽어 임시 파일로 만든다. 형식에 따른 갈래는 write 한 곳에 둔다
@Component
public class PresentationExport {

	// 다 만든 임시 파일. 응답으로 보낸 뒤 지운다
	public record File(Path path, String contentType, String fileName) {
	}

	private static final ObjectMapper JSON = new ObjectMapper();

	private static final Map<String, String> TYPES = Map.of("pptx",
			"application/vnd.openxmlformats-officedocument.presentationml.presentation", "pdf", "application/pdf");

	// 바꾼 JPEG의 화질. 0.9면 눈으로 원본과 구별하기 어렵다
	static final float JPEG_QUALITY = 0.9f;

	// 풀어야 하는 이미지는 WebP뿐이다. 푸는 도중에는 멈출 수 없어 한 장의 시간을 픽셀 수로 막는다. 4K 화면 크기까지 받는다
	static final long WEBP_PIXELS_MAX = 4096L * 2048;

	// PowerPoint가 그대로 받는 형식은 풀지 않고 원본을 넣는다. WebP는 풀어서 투명한 부분이 없으면 JPEG, 있으면 PNG로 바꾼다
	private static final Map<String, PictureType> PICTURES = Map.of("image/png", PictureType.PNG, "image/jpeg",
			PictureType.JPEG, "image/gif", PictureType.GIF);

	private final PresentationSnapshots snapshots;

	private final UploadService uploads;

	private final JdbcClient jdbc;

	// ponytail: 서버 한 대 기준의 동시 제한. 서버를 늘리면 서버 수만큼 늘어난다
	private final Semaphore running;

	// 한 번의 내보내기가 쓰는 이미지 파일 크기의 합
	private final long imagesMaxBytes;

	// PDF에 담는 프로젝트 글꼴 파일 크기의 합. 넘는 글꼴은 Pretendard로 그린다
	private final long fontsMaxBytes;

	// 한 번의 내보내기에서 WebP를 풀어 PNG로 바꾸는 시간의 합. 넘으면 남은 WebP는 자리 표시가 된다
	private final long webpNanos;

	// 슬라이드 수에 상한이 없어 슬라이드와 요소, 글 줄 수로 변환 메모리를 막는다. 한 개에 5KB쯤 쓴다
	static final int PARTS_MAX = 50_000;

	// 내보내기 값의 범위. 파일 형식이 담는 좌표와 굵기 안쪽이다
	private static final double COORDINATE_MAX = 100_000;
	private static final double SIZE_MIN = 0.01;
	private static final double FONT_MIN = 2;
	private static final double WIDTH_MAX = 10_000;

	// POI는 슬라이드를 더할 때마다 앞 슬라이드를 훑어 장 수의 제곱으로 느려진다. 한 장을 10으로 세어 5천 장에서 멈춘다
	static final int SLIDE_PARTS = 10;

	public PresentationExport(PresentationSnapshots snapshots, UploadService uploads, JdbcClient jdbc,
			@Value("${teamplespace.export.max-running:2}") int maxRunning,
			@Value("${teamplespace.export.images-max-bytes:104857600}") long imagesMaxBytes,
			@Value("${teamplespace.export.webp-millis:10000}") long webpMillis,
			@Value("${teamplespace.export.fonts-max-bytes:31457280}") long fontsMaxBytes) {
		this.snapshots = snapshots;
		this.uploads = uploads;
		this.jdbc = jdbc;
		this.running = new Semaphore(maxRunning);
		this.imagesMaxBytes = imagesMaxBytes;
		this.webpNanos = webpMillis * 1_000_000;
		this.fontsMaxBytes = fontsMaxBytes;
	}

	public static boolean supports(String format) {
		return TYPES.containsKey(format);
	}

	// 파일을 다 만든 뒤에 돌려주므로 실패는 언제나 오류 본문으로 간다
	public File export(UUID actor, UUID presentationId, String format) {
		if (format == null || !supports(format)) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "format", "INVALID", "내보낼 수 없는 형식이에요.");
		}
		if (!running.tryAcquire()) {
			throw new ApiException(ErrorCode.RATE_LIMITED, 5);
		}
		try {
			PresentationSnapshots.Exportable document = snapshots.exportable(actor, presentationId);
			if (document.presentation() == null) {
				throw new ApiException(ErrorCode.NOT_FOUND);
			}
			JsonNode presentation = limited(document.presentation());
			Map<String, String> notes = notes(presentationId);
			requireParts(presentation, notes.keySet(), PARTS_MAX);
			Set<String> ids = imageIds(presentation);
			requireImageTotal(document.projectId(), ids);
			Map<String, PptxExport.Image> images = images(actor, document.projectId(), ids);
			Set<String> families = fontFamilies(presentation);
			return new File(temporary(format, out -> write(format, presentation, images, notes, document.projectId(), families, out)),
					TYPES.get(format),
					fileName(document.projectName()) + "." + format);
		}
		finally {
			running.release();
		}
	}

	private void write(String format, JsonNode presentation, Map<String, PptxExport.Image> images,
			Map<String, String> notes, UUID projectId, Set<String> families, OutputStream out) throws IOException {
		switch (format) {
			case "pptx" -> PptxExport.write(presentation, images, notes, fontNames(projectId, families), out);
			// PDF도 PPTX에 넣을 바이트를 그대로 받는다. WebP는 이미 바뀌어 있고 상한과 예산도 같이 걸린다
			case "pdf" -> {
				Set<String> embedded = withinFontLimit(projectId, families);
				PdfExport.write(presentation, id -> {
					PptxExport.Image image = images.get(id);
					return image == null ? null : image.bytes();
				}, family -> embedded.contains(family) ? fontFile(projectId, family) : null, out);
			}
			default -> throw new IllegalArgumentException(format);
		}
	}

	interface Writer {

		void write(OutputStream out) throws IOException;

	}

	// 만든 파일을 메모리에 한 번 더 들지 않도록 임시 파일에 쓴다. 실패하면 지운다
	static Path temporary(String format, Writer writer) {
		Path path = null;
		try {
			path = Files.createTempFile("teamplespace-export-", "." + format);
			try (OutputStream out = Files.newOutputStream(path)) {
				writer.write(out);
			}
			return path;
		}
		catch (IOException | RuntimeException failed) {
			try {
				if (path != null) {
					Files.deleteIfExists(path);
				}
			}
			catch (IOException ignored) {
				failed.addSuppressed(ignored);
			}
			throw failed instanceof IOException io ? new UncheckedIOException(io) : (RuntimeException) failed;
		}
	}

	// 저장은 허용하지만 파일 형식이 담지 못하는 극단값을 담을 수 있는 범위로 줄인다. 요소 하나가 내보내기 전체를 막지 않게 한다
	static JsonNode limited(JsonNode presentation) {
		JsonNode copy = presentation.deepCopy();
		for (JsonNode slide : copy.path("slides")) {
			for (JsonNode element : slide.path("elements")) {
				if (element.path("geometry") instanceof ObjectNode geometry) {
					for (String name : List.of("x", "y")) {
						clamp(geometry, name, -COORDINATE_MAX, COORDINATE_MAX);
					}
					for (String name : List.of("width", "height")) {
						clamp(geometry, name, SIZE_MIN, COORDINATE_MAX);
					}
				}
				if (element.path("style") instanceof ObjectNode style) {
					clamp(style, "fontSize", FONT_MIN, Double.MAX_VALUE);
					for (String name : List.of("lineHeight", "strokeWidth", "borderWidth", "cornerRadius")) {
						clamp(style, name, 0, WIDTH_MAX);
					}
				}
			}
		}
		return copy;
	}

	private static void clamp(ObjectNode node, String name, double min, double max) {
		if (node.path(name).isNumber()) {
			double value = node.get(name).doubleValue();
			double limited = Math.max(min, Math.min(max, value));
			if (limited != value) {
				node.put(name, limited);
			}
		}
	}

	// 파일에 만들 것의 무게. 슬라이드와 발표자 노트는 10, 요소는 1이다
	static void requireParts(JsonNode presentation, Set<String> noted, int max) {
		long parts = 0;
		for (JsonNode slide : presentation.get("slides")) {
			parts += noted.contains(slide.path("id").asString("")) ? 2 * SLIDE_PARTS : SLIDE_PARTS;
			for (JsonNode element : slide.get("elements")) {
				parts += weight(element);
			}
		}
		if (parts > max) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "presentation", "TOO_LARGE",
					"발표에 담긴 슬라이드와 요소, 글 줄이 너무 많아 내보낼 수 없어요. 슬라이드나 요소, 긴 글을 줄여 주세요.");
		}
	}

	// 글상자는 줄과 서식 구간마다, 글자 100자마다 1을 더한다. 별과 다각형은 꼭짓점마다 XML이 붙어 4와 3으로 센다
	// 그림자와 도형의 그라데이션은 각각 1을 더한다. 표는 칸마다, 칸 글자 100자마다 1을 더한다
	// 차트는 10과 값의 수를 더한다
	private static long weight(JsonNode element) {
		JsonNode content = element.get("content");
		JsonNode style = element.path("style");
		long weight = style.has("shadow") ? 2 : 1;
		return switch (element.get("type").asString()) {
			case "text" -> {
				String text = content.get("text").asString();
				yield weight + text.chars().filter(c -> c == '\n').count() + content.path("ranges").size() + text.length() / 100;
			}
			case "shape" -> weight + (style.has("gradient") ? 1 : 0) + switch (content.path("shape").asString("")) {
				case "star" -> 3;
				case "polygon" -> 2;
				default -> 0;
			};
			case "table" -> {
				long cells = 0;
				long characters = 0;
				for (JsonNode row : content.path("cells")) {
					for (JsonNode cell : row) {
						cells++;
						characters += cell.path("text").asString("").length();
					}
				}
				yield weight + cells + characters / 100;
			}
			// 차트는 차트 파일과 값을 담은 표 파일이 따로 붙어 10을 더하고 값마다 1을 더한다
			case "chart" -> weight + 10 + (long) content.path("categories").size() * Math.max(1, content.path("series").size());
			default -> weight;
		};
	}

	// 슬라이드별 발표 대본을 발표자 노트 글로 만든다. 대본을 만든 뒤 글이 바뀐 슬라이드도 마지막 대본을 넣는다
	private Map<String, String> notes(UUID presentationId) {
		Map<String, String> notes = new HashMap<>();
		jdbc.sql("""
				SELECT BIN_TO_UUID(slide_id) AS slide_id, CAST(keywords AS CHAR) AS keywords, transition_text
				FROM slide_scripts WHERE presentation_id = UUID_TO_BIN(?)
				""").param(presentationId.toString()).query(rs -> {
			List<String> lines = new ArrayList<>();
			List<String> words = JSON.readTree(rs.getString("keywords")).valueStream().map(JsonNode::asString).toList();
			if (!words.isEmpty()) {
				lines.add("키워드: " + String.join(", ", words));
			}
			if (rs.getString("transition_text") != null) {
				lines.add("전환: " + rs.getString("transition_text"));
			}
			if (!lines.isEmpty()) {
				notes.put(rs.getString("slide_id"), String.join("\n", lines));
			}
		});
		return notes;
	}

	private static final String FONT_PREFIX = "ProjectFont-";

	// 글상자, 표, 차트가 쓰는 프로젝트 글꼴 이름을 문서에 나온 순서로 모은다. 화면과 같이 소문자 식별자만 받는다
	private static Set<String> fontFamilies(JsonNode presentation) {
		Set<String> families = new LinkedHashSet<>();
		for (JsonNode slide : presentation.get("slides")) {
			for (JsonNode element : slide.get("elements")) {
				String family = element.path("style").path("fontFamily").asString("");
				if (family.startsWith(FONT_PREFIX) && uuid(family.substring(FONT_PREFIX.length()))
						&& family.equals(FONT_PREFIX + UUID.fromString(family.substring(FONT_PREFIX.length())))) {
					families.add(family);
				}
			}
		}
		return families;
	}

	// 이 프로젝트 글꼴의 크기. 다른 프로젝트의 글꼴과 지운 글꼴은 나오지 않는다
	private Map<String, Long> fontSizes(UUID projectId, Set<String> families) {
		Map<String, Long> sizes = new HashMap<>();
		if (families.isEmpty()) {
			return sizes;
		}
		List<Object> args = new ArrayList<>(List.of(projectId.toString()));
		families.forEach(family -> args.add(family.substring(FONT_PREFIX.length())));
		jdbc.sql("SELECT BIN_TO_UUID(id) AS id, size_bytes FROM project_fonts WHERE project_id = UUID_TO_BIN(?) AND id IN ("
				+ String.join(",", Collections.nCopies(args.size() - 1, "UUID_TO_BIN(?)")) + ")")
			.params(args)
			.query((rs, i) -> sizes.put(FONT_PREFIX + rs.getString("id"), rs.getLong("size_bytes")))
			.list();
		return sizes;
	}

	// 문서에 먼저 나온 글꼴부터 크기 합이 상한에 닿기 전까지만 담고 파일은 읽지 않는다
	private Set<String> withinFontLimit(UUID projectId, Set<String> families) {
		Map<String, Long> sizes = fontSizes(projectId, families);
		Set<String> embedded = new HashSet<>();
		long total = 0;
		for (String family : families) {
			Long size = sizes.get(family);
			if (size == null) {
				continue;
			}
			total += size;
			if (total > fontsMaxBytes) {
				break;
			}
			embedded.add(family);
		}
		return embedded;
	}

	// 프로젝트 ID를 함께 걸어 이 프로젝트의 글꼴만 읽는다
	private byte[] fontFile(UUID projectId, String family) {
		return jdbc.sql("SELECT content FROM project_fonts WHERE project_id = UUID_TO_BIN(?) AND id = UUID_TO_BIN(?)")
			.params(projectId.toString(), family.substring(FONT_PREFIX.length()))
			.query((rs, i) -> rs.getBytes(1))
			.optional()
			.orElse(null);
	}

	// PPTX에 적을 글꼴 이름. 이 프로젝트 글꼴은 파일의 글꼴 이름이고 그 밖에는 Pretendard다. 파일은 담지 않아 크기 상한은 없다
	private Map<String, String> fontNames(UUID projectId, Set<String> families) {
		Map<String, String> names = new HashMap<>();
		Map<String, Long> sizes = fontSizes(projectId, families);
		for (String family : families) {
			String name = sizes.containsKey(family) ? familyName(fontFile(projectId, family)) : null;
			names.put(family, name == null ? "Pretendard" : name);
		}
		return names;
	}

	private static String familyName(byte[] bytes) {
		if (bytes == null) {
			return null;
		}
		try (TrueTypeFont font = (bytes.length > 4 && bytes[0] == 'O' && bytes[1] == 'T' && bytes[2] == 'T' && bytes[3] == 'O'
				? new OTFParser() : new TTFParser()).parse(new RandomAccessReadBuffer(bytes))) {
			String name = font.getNaming().getFontFamily();
			return name == null || name.isBlank() ? null : name;
		}
		catch (IOException | RuntimeException broken) {
			return null;
		}
	}

	// 요소의 이미지와 슬라이드 배경 이미지. 같은 파일은 한 번만 센다
	private static Set<String> imageIds(JsonNode presentation) {
		Set<String> ids = new LinkedHashSet<>();
		for (JsonNode slide : presentation.get("slides")) {
			if (slide.path("background").path("type").asString("").equals("image")) {
				ids.add(slide.get("background").get("fileObjectId").asString());
			}
			for (JsonNode element : slide.get("elements")) {
				if (element.get("type").asString().equals("image")) {
					ids.add(element.get("content").get("fileObjectId").asString());
				}
			}
		}
		return ids;
	}

	// 파일을 읽기 전에 DB의 파일 크기 합으로 거절한다. 형식과 관계없이 같은 상한이다
	private void requireImageTotal(UUID projectId, Set<String> ids) {
		List<Object> args = new ArrayList<>(List.of(projectId.toString()));
		ids.stream().filter(PresentationExport::uuid).forEach(args::add);
		if (args.size() == 1) {
			return;
		}
		long total = jdbc.sql("SELECT COALESCE(SUM(size_bytes), 0) FROM file_objects WHERE project_id = UUID_TO_BIN(?)"
				+ " AND state = 'ready' AND id IN (" + String.join(",", Collections.nCopies(args.size() - 1, "UUID_TO_BIN(?)")) + ")")
			.params(args)
			.query(Long.class)
			.single();
		if (total > imagesMaxBytes) {
			throw imagesTooLarge();
		}
	}

	private ApiException imagesTooLarge() {
		return ApiException.field(ErrorCode.VALIDATION_FAILED, "images", "TOO_LARGE",
				"발표에 넣은 이미지가 모두 " + (imagesMaxBytes >> 20) + "MB를 넘어 내보낼 수 없어요. 이미지를 줄이거나 빼 주세요.");
	}

	private static boolean uuid(String value) {
		try {
			UUID.fromString(value);
			return true;
		}
		catch (IllegalArgumentException invalid) {
			return false;
		}
	}

	// 이 프로젝트의 이미지만 이미지 받기와 같은 규칙으로 읽는다. 지웠거나 읽지 못한 파일은 빠지고 자리 표시가 된다
	// WebP를 PNG로 바꾸면 원본보다 커질 수 있어 메모리에 든 바이트도 같은 상한으로 센다
	Map<String, PptxExport.Image> images(UUID actor, UUID projectId, Set<String> ids) {
		Map<String, PptxExport.Image> images = new HashMap<>();
		long total = 0;
		long webpSpent = 0;
		for (String id : ids) {
			UploadService.StoredFile file;
			try {
				file = uploads.image(actor, projectId, UUID.fromString(id));
			}
			catch (ApiException | IllegalArgumentException missing) {
				// 자리 표시로 둔다
				continue;
			}
			boolean webp = "image/webp".equals(file.mimeType());
			if (webp && webpSpent >= webpNanos) {
				continue;
			}
			long started = System.nanoTime();
			PptxExport.Image image = read(file);
			if (webp) {
				webpSpent += System.nanoTime() - started;
			}
			if (image == null) {
				continue;
			}
			total += image.bytes().length;
			if (total > imagesMaxBytes) {
				throw imagesTooLarge();
			}
			images.put(id, image);
		}
		return images;
	}

	// 올린 이미지는 믿지 않는다. 크기만 먼저 읽고 깨졌으면 null이다. WebP만 풀고 픽셀이 너무 많으면 풀지 않는다
	static PptxExport.Image read(UploadService.StoredFile file) {
		boolean webp = "image/webp".equals(file.mimeType());
		PictureType type = PICTURES.get(file.mimeType());
		if ((type == null && !webp) || !Files.isRegularFile(file.path())) {
			return null;
		}
		try {
			byte[] bytes = Files.readAllBytes(file.path());
			try (ImageInputStream input = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
				Iterator<ImageReader> readers = input == null ? Collections.emptyIterator() : ImageIO.getImageReaders(input);
				if (!readers.hasNext()) {
					return null;
				}
				ImageReader reader = readers.next();
				try {
					reader.setInput(input);
					long pixels = (long) reader.getWidth(0) * reader.getHeight(0);
					if (!webp) {
						return pixels > 0 ? new PptxExport.Image(bytes, type, reader.getWidth(0), reader.getHeight(0)) : null;
					}
					if (pixels <= 0 || pixels > WEBP_PIXELS_MAX) {
						return null;
					}
					// 움직이는 WebP는 첫 장면만 들어간다
					return converted(reader.read(0));
				}
				finally {
					reader.dispose();
				}
			}
		}
		catch (IOException | RuntimeException unreadable) {
			return null;
		}
	}

	// 사진은 PNG로 바꾸면 원본보다 훨씬 커져 투명한 부분이 없으면 JPEG로 담는다
	private static PptxExport.Image converted(BufferedImage image) throws IOException {
		ByteArrayOutputStream out = new ByteArrayOutputStream();
		if (transparent(image)) {
			ImageIO.write(image, "png", out);
			return new PptxExport.Image(out.toByteArray(), PictureType.PNG, image.getWidth(), image.getHeight());
		}
		BufferedImage rgb = image;
		if (image.getColorModel().hasAlpha()) {
			// JPEG는 알파 채널을 받지 못해 RGB로 옮긴다
			rgb = new BufferedImage(image.getWidth(), image.getHeight(), BufferedImage.TYPE_INT_RGB);
			Graphics2D graphics = rgb.createGraphics();
			graphics.drawImage(image, 0, 0, null);
			graphics.dispose();
		}
		ImageWriter writer = ImageIO.getImageWritersByFormatName("jpeg").next();
		try (ImageOutputStream stream = ImageIO.createImageOutputStream(out)) {
			ImageWriteParam param = writer.getDefaultWriteParam();
			param.setCompressionMode(ImageWriteParam.MODE_EXPLICIT);
			param.setCompressionQuality(JPEG_QUALITY);
			writer.setOutput(stream);
			writer.write(null, new IIOImage(rgb, null, null), param);
		}
		finally {
			writer.dispose();
		}
		return new PptxExport.Image(out.toByteArray(), PictureType.JPEG, image.getWidth(), image.getHeight());
	}

	private static boolean transparent(BufferedImage image) {
		WritableRaster alpha = image.getAlphaRaster();
		if (alpha == null) {
			return false;
		}
		int max = (1 << image.getColorModel().getComponentSize(image.getColorModel().getNumComponents() - 1)) - 1;
		int[] row = new int[alpha.getWidth()];
		for (int y = 0; y < alpha.getHeight(); y++) {
			alpha.getPixels(0, y, alpha.getWidth(), 1, row);
			for (int value : row) {
				if (value != max) {
					return true;
				}
			}
		}
		return false;
	}

	// 파일 이름에 쓸 수 없는 글자를 바꾸고 비면 기본 이름을 쓴다
	static String fileName(String projectName) {
		String name = projectName == null ? "" : projectName.replaceAll("[\\\\/:*?\"<>|\\p{Cntrl}]", "_").strip();
		return name.isEmpty() ? "presentation" : name;
	}

}
