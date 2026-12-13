package com.teamplespace.presentation.service;

import static com.teamplespace.composition.service.OutlineInput.invalid;

import java.io.IOException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.stream.ImageInputStream;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.collaboration.service.ProjectEvents;
import com.teamplespace.composition.service.DesignService;
import com.teamplespace.composition.service.OutlineInput;
import com.teamplespace.composition.service.OutlineService;
import com.teamplespace.materials.infra.FileStorage;
import com.teamplespace.materials.service.GenerationEvidence;
import com.teamplespace.materials.service.GenerationEvidence.Evidence;
import com.teamplespace.materials.service.GenerationEvidence.Source;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;
import com.teamplespace.presentation.infra.OpenAiPresentationClient;
import com.teamplespace.presentation.service.SlideLayouts.Deck;
import com.teamplespace.presentation.service.SlideLayouts.Point;
import com.teamplespace.presentation.service.SlideLayouts.Section;
import com.teamplespace.presentation.service.SlideLayouts.Slide;
import com.teamplespace.presentation.service.SlideLayouts.Theme;
import com.teamplespace.processing.service.JobFailure;
import com.teamplespace.processing.service.JobHandler;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.workspace.service.ProjectAccess;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

// 저장한 구성과 디자인, 선택한 자료로 첫 발표 문서를 만든다. 이미 문서가 있으면 만들지 않는다
@Service
public class PresentationGeneration implements JobHandler {

	public record Registration(int status, JsonNode body) {
	}

	// contracts의 PresentationGenerationSnapshot
	record Snapshot(int schemaVersion, OutlineService.Outline outline, DesignService.Settings designSettings,
			List<Source> sources) {
	}

	record Input(Snapshot snapshot, String model, String promptVersion) {
	}

	private static final Logger log = LoggerFactory.getLogger(PresentationGeneration.class);
	static final String TYPE = "presentation_generation";
	private static final int SCHEMA_VERSION = 1;
	private static final String PROMPT_VERSION = "presentation-v8";
	private static final String PREVIOUS_PROMPT = "presentation-v7";
	private static final Set<String> REQUEST_FIELDS = Set.of("outlineVersion", "designVersion", "sourceIds");
	private static final Set<String> CLOSING_FIELDS = Set.of("layout", "title", "message", "figure", "points");
	private static final Set<String> SLIDE_FIELDS = Set.of("item", "sourceNumbers", "stackTrace", "layout", "title", "message", "figure", "points");
	private static final Pattern COLOR = Pattern.compile("#[0-9A-Fa-f]{6}");
	private static final Pattern LEADING_MARK = Pattern.compile("^[-*]\\s+");
	private static final String FONT = "Pretendard";
	private static final String DISPLAY_FONT = "Gmarket Sans TTF";
	private static final int SOURCE_TITLE_MAX = 18;
	private static final int SOURCE_TITLES_SHOWN = 3;
	// 본문 슬라이드 수 상한. 구성 항목이 더 많으면 항목 수까지 받는다
	public static final int CONTENT_SLIDES_MAX = 30;

	private final GenerationEvidence evidenceStore;
	private final JdbcClient jdbc;
	private final ObjectMapper json;
	private final ProjectAccess access;
	private final OutlineService outlines;
	private final DesignService designs;
	private final JobQueue jobs;
	private final ProjectEvents events;
	private final IdempotencyStore idempotency;
	private final OpenAiPresentationClient provider;
	private final FileStorage storage;

	public PresentationGeneration(GenerationEvidence evidenceStore, JdbcClient jdbc, ObjectMapper json, ProjectAccess access, OutlineService outlines,
			DesignService designs, JobQueue jobs, ProjectEvents events, IdempotencyStore idempotency,
			OpenAiPresentationClient provider, FileStorage storage) {
		this.storage = storage;
		this.evidenceStore = evidenceStore;
		this.jdbc = jdbc;
		this.json = json;
		this.access = access;
		this.outlines = outlines;
		this.designs = designs;
		this.jobs = jobs;
		this.events = events;
		this.idempotency = idempotency;
		this.provider = provider;
	}

	@Transactional
	public Registration create(UUID actor, UUID projectId, String keyValue, JsonNode body) {
		access.lock(projectId);
		access.requireMember(projectId, actor);
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		var key = IdempotencyStore.Key.of(actor, "POST", "/v1/projects/" + projectId + "/presentation-jobs", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(body));
		if (stored.isPresent()) {
			return new Registration(stored.get().status(), json.readTree(stored.get().body()));
		}
		if (!provider.available()) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		if (presentationExists(projectId)) {
			throw new ApiException(ErrorCode.REGENERATION_NOT_ENABLED);
		}
		OutlineInput.checkFields(body, REQUEST_FIELDS, "presentationJob");
		long outlineVersion = OutlineInput.version(body.path("outlineVersion"), "outlineVersion");
		long designVersion = OutlineInput.version(body.path("designVersion"), "designVersion");
		OutlineService.Outline outline = outlines.get(actor, projectId);
		DesignService.Settings design = designs.get(actor, projectId);
		if (outline.version() != outlineVersion || design.version() != designVersion) {
			var current = json.createObjectNode().put("outlineVersion", outline.version())
				.put("designVersion", design.version());
			return complete(key, 409, current, projectId);
		}
		if (outline.items().isEmpty()) {
			throw invalid("outlineVersion", "발표 구성을 먼저 만들어 주세요.");
		}
		if (!Set.of("template", "custom").contains(design.mode())) {
			throw invalid("designVersion", "디자인을 먼저 정해 주세요.");
		}

		List<UUID> ids = OutlineInput.sources(body.path("sourceIds"), "sourceIds");
		if (ids.isEmpty()) {
			throw invalid("sourceIds", "발표에 사용할 자료를 하나 이상 선택해 주세요.");
		}
		List<Source> sources = evidenceStore.read(projectId, ids, false).stream().map(Evidence::reference).toList();
		if (sources.size() != ids.size()) {
			throw invalid("sourceIds", "같은 프로젝트에서 이용할 수 있는 자료를 선택해 주세요.");
		}
		// 구성의 근거가 예전 원문이면 최신 원문으로 바꾸지 않고 구성을 확인하게 한다
		Map<UUID, UUID> revisions = new HashMap<>();
		sources.forEach(source -> revisions.put(source.materialId(), source.revisionId()));
		for (OutlineService.Item item : outline.items()) {
			for (OutlineService.SourceRef ref : item.sourceRefs()) {
				if (ref.sourceDeleted() || !ref.revisionId().equals(revisions.get(ref.materialId()))) {
					throw invalid("sourceIds", "구성에 연결한 자료를 모두 선택하고 바뀐 근거는 구성에서 다시 확인해 주세요.");
				}
			}
		}
		boolean alreadyRunning = jdbc.sql("""
				SELECT 1 FROM jobs WHERE project_id = UUID_TO_BIN(?) AND type = ?
				  AND status IN ('queued', 'running') LIMIT 1
				""").params(projectId.toString(), TYPE).query(Integer.class).optional().isPresent();
		if (alreadyRunning) {
			throw new ApiException(ErrorCode.REQUEST_IN_PROGRESS, IdempotencyStore.RETRY_AFTER_SECONDS);
		}

		Input input = new Input(new Snapshot(SCHEMA_VERSION, outline, design, sources), provider.model(), PROMPT_VERSION);
		ObjectNode snapshot = json.createObjectNode();
		snapshot.set("input", json.valueToTree(input));
		snapshot.putObject("inputVersions").put("outlineVersion", outlineVersion).put("designVersion", designVersion);
		UUID jobId = jobs.register(projectId, actor, TYPE, "presentation", projectId, snapshot);
		return complete(key, 202, json.valueToTree(jobs.get(actor, jobId)), jobId);
	}

	private Registration complete(IdempotencyStore.Key key, int status, JsonNode body, UUID resource) {
		idempotency.complete(key, status == 202, status, json.writeValueAsString(body), resource);
		return new Registration(status, body);
	}

	@Override
	public String type() {
		return TYPE;
	}

	@Override
	public Object execute(JobQueue.Job job) {
		Input input = input(job);
		List<Evidence> evidence = current(job, input, true);
		OutlineService.Outline outline = input.snapshot().outline();
		Map<UUID, Integer> numbers = new HashMap<>();
		for (int index = 0; index < evidence.size(); index++) {
			numbers.put(evidence.get(index).reference().materialId(), index + 1);
		}

		var prompt = json.createObjectNode();
		DesignService.Settings design = input.snapshot().designSettings();
		JsonNode template = "template".equals(design.mode()) ? template(design.templateId()) : null;
		if (template != null) {
			prompt.set("designReference", template.path("preview"));
		}
		JsonNode custom = design.custom();
		prompt.put("guidelines", custom == null ? "" : custom.path("guidelines").asString(""));
		int itemCount = outline.items().size();
		prompt.put("maxSlides", Math.max(itemCount, CONTENT_SLIDES_MAX));
		var items = prompt.putArray("items");
		for (OutlineService.Item item : outline.items()) {
			var entry = items.addObject().put("title", item.title()).put("summary", item.summary() == null ? "" : item.summary());
			var linked = entry.putArray("sourceNumbers");
			for (OutlineService.SourceRef ref : item.sourceRefs()) {
				int number = numbers.get(ref.materialId());
				linked.add(number);
			}
		}
		var sources = prompt.putArray("sources");
		for (int index = 0; index < evidence.size(); index++) {
			Evidence source = evidence.get(index);
			source.write(sources.addObject(), index + 1);
		}

		JsonNode generated = provider.generate(input.model(), json.writeValueAsString(prompt), PROMPT_VERSION.equals(input.promptVersion()));
		Deck deck = parseResult(generated, itemCount);
		List<SlideLayouts.SlideSource> slideSources = new ArrayList<>();
		List<Picture> pictures = new ArrayList<>();
		for (int index = 0; index < deck.slides().size(); index++) {
			OutlineService.Item item = outline.items().get(deck.items().get(index) - 1);
			JsonNode result = generated.path("slides").get(index);
			JsonNode used = result.path("sourceNumbers");
			// 출처 번호를 검증한 뒤 근거 자료를 고른다
			String line = citations(used, item, evidence);
			Picture picture = picture(job.projectId(),
					used.valueStream().map(number -> evidence.get(number.asInt() - 1).reference().materialId()).toList());
			pictures.add(picture);
			List<StackTrace.Step> steps = List.of();
			if (used.size() == 1) {
				Evidence source = evidence.get(used.get(0).asInt() - 1);
				Section section = deck.slides().get(index);
				JsonNode trace = result.path("stackTrace");
				steps = StackTrace.resolve(section, trace, source.text());
				if (steps.isEmpty() && !source.note().isBlank()) {
					steps = StackTrace.resolve(section, trace, source.note());
				}
			}
			slideSources.add(new SlideLayouts.SlideSource(line, steps, picture != null));
		}
		try {
			List<Slide> slides = SlideLayouts.buildSlides(json, deck, theme(design, deck.style(), template), slideSources);
			slides.forEach(slide -> slide.elements()
				.forEach(element -> ElementRules.check(element.type(), element.content(), element.style(), null, null)));
			// 내용 슬라이드는 표지와 목차 뒤, 마무리 앞에 있다
			int first = slides.size() - 1 - deck.slides().size();
			for (int index = 0; index < deck.slides().size(); index++) {
				Slide slide = slides.get(first + index);
				Picture picture = pictures.get(index);
				int[] spot = picture == null ? null : slot(slide.elements(), picture.width(), picture.height());
				if (spot != null) {
					ObjectNode content = json.createObjectNode().put("fileObjectId", picture.fileId()).put("alt", picture.title())
						.put("url", "/v1/projects/" + job.projectId() + "/images/" + picture.fileId())
						.put("materialId", picture.materialId().toString());
					List<SlideLayouts.Element> elements = new ArrayList<>(slide.elements());
					elements.add(new SlideLayouts.Element("image", spot[0], spot[1], spot[2], spot[3], content, json.createObjectNode()));
					slides.set(first + index, new Slide(slide.layout(), elements));
				}
			}
			return slides;
		}
		catch (ApiException | IllegalArgumentException ex) {
			throw rejected("layout", ex.toString());
		}
	}

	record Picture(String fileId, String title, UUID materialId, int width, int height) {
	}

	// 근거 자료 중 첫 이미지 파일 자료. 없거나 읽지 못하면 null이고 이미지 없이 만든다
	private Picture picture(UUID projectId, List<UUID> materialIds) {
		for (UUID materialId : materialIds) {
			try {
				var file = jdbc.sql("""
						SELECT BIN_TO_UUID(f.id) AS file_id, f.bucket_key, m.title
						FROM materials m JOIN file_objects f ON f.id = m.source_file_id AND f.project_id = m.project_id
						WHERE m.id = UUID_TO_BIN(?) AND m.project_id = UUID_TO_BIN(?) AND m.deleted_at IS NULL
						  AND f.state = 'ready' AND f.mime_type IN ('image/png', 'image/jpeg')
						""").params(materialId.toString(), projectId.toString())
					.query((rs, n) -> new String[] { rs.getString("file_id"), rs.getString("bucket_key"), rs.getString("title") })
					.optional();
				if (file.isEmpty()) {
					continue;
				}
				int[] size = size(file.get()[1]);
				return new Picture(file.get()[0], file.get()[2], materialId, size[0], size[1]);
			}
			catch (IOException | RuntimeException ex) {
				log.warn("slide image placement skipped for material {}", materialId, ex);
			}
		}
		return null;
	}

	// 배치가 비워 둔 오른쪽 이미지 칸의 가운데에 비율을 지켜 놓는다. 칸이 막혀 있으면 다른 빈 자리를 찾는다
	static int[] slot(List<SlideLayouts.Element> elements, int imageWidth, int imageHeight) {
		double scale = Math.min((double) SlideLayouts.IMAGE_WIDTH / imageWidth, (double) SlideLayouts.IMAGE_HEIGHT / imageHeight);
		int width = Math.max(1, (int) Math.round(imageWidth * scale));
		int height = Math.max(1, (int) Math.round(imageHeight * scale));
		int x = SlideLayouts.IMAGE_RIGHT - (SlideLayouts.IMAGE_WIDTH + width) / 2;
		int y = (SlideLayouts.HEIGHT - height) / 2;
		return hit(taken(elements), x, y, width, height) == null ? new int[] { x, y, width, height }
				: spot(elements, imageWidth, imageHeight);
	}

	// 400x300 안에서 비율을 지킨 크기부터 줄여 가며 오른쪽 아래부터 빈 자리를 찾는다. 캔버스를 덮는 배경만 빼고
	// 글상자와 도형에서 16 띄운다. 160x120 넓이보다 작아져도 자리가 없으면 null
	static int[] spot(List<SlideLayouts.Element> elements, int imageWidth, int imageHeight) {
		int margin = 48;
		List<SlideLayouts.Element> taken = taken(elements);
		for (double scale = Math.min(400.0 / imageWidth, 300.0 / imageHeight);; scale *= 0.9) {
			int width = Math.max(1, (int) Math.round(imageWidth * scale));
			int height = Math.max(1, (int) Math.round(imageHeight * scale));
			if (width * height < 160 * 120) {
				return null;
			}
			for (int y = SlideLayouts.HEIGHT - margin - height; y >= margin; y -= 8) {
				int x = SlideLayouts.WIDTH - margin - width;
				while (x >= margin) {
					SlideLayouts.Element hit = hit(taken, x, y, width, height);
					if (hit == null) {
						return new int[] { x, y, width, height };
					}
					// 부딪힌 요소의 왼쪽으로 건너뛴다
					x = Math.min(x - 8, hit.x() - GAP - width);
				}
			}
		}
	}

	private static final int GAP = 16;

	// 캔버스를 덮는 배경을 뺀 요소
	private static List<SlideLayouts.Element> taken(List<SlideLayouts.Element> elements) {
		return elements.stream()
			.filter(e -> e.x() > 0 || e.y() > 0 || e.width() < SlideLayouts.WIDTH || e.height() < SlideLayouts.HEIGHT)
			.toList();
	}

	// 자리에서 GAP 안으로 들어온 첫 요소
	private static SlideLayouts.Element hit(List<SlideLayouts.Element> taken, int x, int y, int width, int height) {
		for (SlideLayouts.Element e : taken) {
			if (x < e.x() + e.width() + GAP && e.x() < x + width + GAP && y < e.y() + e.height() + GAP
					&& e.y() < y + height + GAP) {
				return e;
			}
		}
		return null;
	}

	// 전체를 풀지 않고 머리만 읽어 가로와 세로를 얻는다
	private int[] size(String key) throws IOException {
		try (ImageInputStream in = ImageIO.createImageInputStream(storage.path(key).toFile())) {
			ImageReader reader = ImageIO.getImageReaders(in).next();
			try {
				reader.setInput(in);
				return new int[] { reader.getWidth(0), reader.getHeight(0) };
			}
			finally {
				reader.dispose();
			}
		}
	}

	@Override
	@SuppressWarnings("unchecked")
	public ObjectNode publish(JobQueue.Job job, Object output) {
		current(job, input(job), false);
		UUID presentation = UUID.randomUUID();
		jdbc.sql("""
				INSERT INTO presentations (id, project_id, schema_version, canvas_width, canvas_height, canvas_unit)
				VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:project), 1, :width, :height, 'px')
				""").param("id", presentation.toString()).param("project", job.projectId().toString())
			.param("width", SlideLayouts.WIDTH).param("height", SlideLayouts.HEIGHT).update();
		List<Slide> slides = (List<Slide>) output;
		for (int position = 0; position < slides.size(); position++) {
			UUID slide = UUID.randomUUID();
			jdbc.sql("""
					INSERT INTO slides (id, project_id, presentation_id, generation, position, layout_id)
					VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:project), UUID_TO_BIN(:presentation), 1, :position, :layout)
					""").param("id", slide.toString()).param("project", job.projectId().toString())
				.param("presentation", presentation.toString()).param("position", position)
				.param("layout", slides.get(position).layout()).update();
			List<SlideLayouts.Element> elements = slides.get(position).elements();
			for (int z = 0; z < elements.size(); z++) {
				SlideLayouts.Element element = elements.get(z);
				jdbc.sql("""
						INSERT INTO slide_elements (id, project_id, slide_id, type, x, y, width, height, z_order, content, style)
						VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:project), UUID_TO_BIN(:slide), :type, :x, :y, :width, :height,
						        :z, CAST(:content AS JSON), CAST(:style AS JSON))
						""").param("id", UUID.randomUUID().toString()).param("project", job.projectId().toString())
					.param("slide", slide.toString()).param("type", element.type()).param("x", element.x())
					.param("y", element.y()).param("width", element.width()).param("height", element.height())
					.param("z", z).param("content", json.writeValueAsString(element.content()))
					.param("style", json.writeValueAsString(element.style())).update();
			}
		}
		ObjectNode payload = json.createObjectNode().put("presentationId", presentation.toString())
			.put("presentationVersion", 1).put("generation", 1);
		events.append(job.projectId(), "presentation.replaced", job.requesterId(), null, presentation, payload);
		return json.createObjectNode().put("type", "presentation").put("projectId", job.projectId().toString())
			.put("presentationId", presentation.toString()).put("presentationVersion", 1);
	}

	@Override
	public void settle(JobQueue.Job job, String status) {
		// 발행 전에는 공유 문서를 만들지 않는다
	}

	private Input input(JobQueue.Job job) {
		JsonNode raw = job.input().path("input");
		if (!Set.of(PROMPT_VERSION, PREVIOUS_PROMPT).contains(raw.path("promptVersion").asString("")) || raw.path("snapshot").path("schemaVersion").asInt(0) != SCHEMA_VERSION) {
			throw stale();
		}
		return json.treeToValue(raw, Input.class);
	}

	// 요청 뒤에 권한이나 입력이 바뀌었으면 만들지 않는다
	private List<Evidence> current(JobQueue.Job job, Input input, boolean withText) {
		try {
			access.requireMember(job.projectId(), job.requesterId());
		}
		catch (ApiException ex) {
			throw new JobFailure("JOB_PRESENTATION_ACCESS_REVOKED", "프로젝트 접근 권한이 없어 발표 자료를 만들지 않았어요.", false);
		}
		if (presentationExists(job.projectId())) {
			throw new JobFailure("JOB_INPUT_STALE", "이미 발표 자료가 있어 새로 만들지 않았어요.", false);
		}
		Snapshot snapshot = input.snapshot();
		if (outlines.get(job.requesterId(), job.projectId()).version() != snapshot.outline().version()
				|| designs.get(job.requesterId(), job.projectId()).version() != snapshot.designSettings().version()) {
			throw stale();
		}
		List<UUID> ids = snapshot.sources().stream().map(Source::materialId).toList();
		List<Evidence> evidence = evidenceStore.read(job.projectId(), ids, withText);
		if (!evidence.stream().map(Evidence::reference).toList().equals(snapshot.sources())) {
			throw stale();
		}
		return evidence;
	}

	private boolean presentationExists(UUID projectId) {
		return jdbc.sql("SELECT COUNT(*) FROM presentations WHERE project_id = UUID_TO_BIN(?)")
			.param(projectId.toString()).query(Integer.class).single() > 0;
	}

	private JsonNode template(UUID id) {
		return jdbc.sql("""
				SELECT JSON_OBJECT('key', template_key, 'preview', preview, 'fonts', fonts)
				FROM templates WHERE id = UUID_TO_BIN(?)
				""").param(id.toString()).query(String.class).optional()
			.map(json::readTree).orElse(json.createObjectNode());
	}

	private Theme theme(DesignService.Settings design, String style, JsonNode template) {
		if (template != null) {
			Theme guide = templateTheme(template);
			SlideLayouts.Look layout = SlideLayouts.custom(style, guide.accent());
			SlideLayouts.Look look = new SlideLayouts.Look(layout.style(), layout.background(), layout.ink(),
					guide.accent(), guide.accent2());
			return Theme.of(guide.font(), display(guide.font(), style), look);
		}
		// 프로젝트 글꼴은 화면이 글꼴 파일을 불러와 등록하는 이름으로 적는다
		JsonNode custom = design.custom();
		String font = custom.hasNonNull("fontAssetId") ? "ProjectFont-" + custom.get("fontAssetId").asString()
				: custom.path("font").asString("");
		font = font.isBlank() ? FONT : font;
		SlideLayouts.Look look = SlideLayouts.custom(style, color(custom.path("primaryColor"), "#2864E8"));
		return Theme.of(font, display(font, look.style()), look);
	}

	// 템플릿 행의 key, preview, fonts로 테마를 만든다. 미리보기도 같은 규칙을 쓴다
	static Theme templateTheme(JsonNode template) {
		SlideLayouts.Look look = SlideLayouts.TEMPLATES.get(template.path("key").asString(""));
		if (look == null) {
			look = SlideLayouts.custom("focus", color(template.path("preview").path("headingColor"), "#212735"));
		}
		String font = template.path("fonts").path(0).asString(FONT);
		return Theme.of(font, display(font, look.style()), look);
	}

	// 팝 계열은 기본 글꼴일 때만 제목에 Gmarket Sans를 쓴다
	private static String display(String font, String style) {
		return "pop".equals(style) && FONT.equals(font) ? DISPLAY_FONT : font;
	}

	private static String color(JsonNode node, String fallback) {
		String value = node.asString("");
		return COLOR.matcher(value).matches() ? value.toUpperCase() : fallback;
	}

	private static String citations(JsonNode used, OutlineService.Item item, List<Evidence> evidence) {
		if (!used.isArray() || used.size() > evidence.size()) {
			throw rejected("sourceNumbers", "invalid selection");
		}
		List<Integer> seen = new ArrayList<>();
		List<String> titles = new ArrayList<>();
		for (JsonNode number : used) {
			if (!number.isInt() || number.asInt() < 1 || number.asInt() > evidence.size() || seen.contains(number.asInt())) {
				throw rejected("sourceNumbers", "invalid reference");
			}
			Evidence source = evidence.get(number.asInt() - 1);
			if (!item.sourceRefs().isEmpty() && item.sourceRefs().stream()
					.noneMatch(ref -> ref.materialId().equals(source.reference().materialId()))) {
				throw rejected("sourceNumbers", "source outside outline item");
			}
			seen.add(number.asInt());
			titles.add(source.title());
		}
		return sourceLine(titles);
	}

	private static String sourceLine(List<String> titles) {
		if (titles.isEmpty()) {
			return null;
		}
		List<String> shown = titles.stream().limit(SOURCE_TITLES_SHOWN).map(title -> {
			String value = title.strip().replaceAll("\\s+", " ");
			return value.codePointCount(0, value.length()) <= SOURCE_TITLE_MAX ? value
					: value.substring(0, value.offsetByCodePoints(0, SOURCE_TITLE_MAX)).strip();
		}).toList();
		String line = "출처: " + String.join(", ", shown);
		return titles.size() > shown.size() ? line + " 외 " + (titles.size() - shown.size()) + "건" : line;
	}

	private Deck parseResult(JsonNode generated, int itemCount) {
		try {
			OutlineInput.checkFields(generated, Set.of("title", "subtitle", "style", "slides", "closing"), "presentation");
			JsonNode slides = generated.path("slides");
			if (!slides.isArray() || slides.isEmpty() || slides.size() > Math.max(itemCount, CONTENT_SLIDES_MAX)) {
				throw rejected("slideCount", slides.size() + " of " + itemCount + " items");
			}
			// 항목 번호가 없는 응답은 항목마다 한 장씩 온 것으로 본다
			boolean numbered = slides.get(0).has("item");
			List<Section> sections = new ArrayList<>();
			List<Integer> items = new ArrayList<>();
			for (int index = 0; index < slides.size(); index++) {
				JsonNode slide = slides.get(index);
				if (slide.has("item") != numbered || numbered && !slide.get("item").isInt()) {
					throw rejected("itemNumber", "slide " + index);
				}
				int item = numbered ? slide.get("item").asInt() : index + 1;
				// 항목 순서대로 하나도 빠짐없이 와야 한다
				int last = items.isEmpty() ? 0 : items.getLast();
				if (item != last + 1 && (item != last || items.isEmpty())) {
					throw rejected("itemOrder", "slide " + index + " item " + item + " after " + last);
				}
				items.add(item);
				sections.add(section(slide, true));
			}
			if (items.getLast() != itemCount) {
				throw rejected("itemMissing", "last " + items.getLast() + " of " + itemCount);
			}
			// 모르는 계열은 기본 계열로 그린다
			String style = generated.path("style").asString("");
			return new Deck(line(generated.path("title"), "deckTitle", SlideLayouts.DECK_TITLE_MAX),
					line(generated.path("subtitle"), "subtitle", SlideLayouts.SUBTITLE_MAX),
					SlideLayouts.STYLES.contains(style) ? style : "focus", List.copyOf(sections),
					section(generated.path("closing"), false), List.copyOf(items));
		}
		catch (ApiException ex) {
			throw rejected("fields", ex.toString());
		}
	}

	private static Section section(JsonNode node, boolean body) {
		OutlineInput.checkFields(node, body ? SLIDE_FIELDS : CLOSING_FIELDS, "slides");
		JsonNode points = node.path("points");
		if (!points.isArray() || points.isEmpty() || points.size() > SlideLayouts.POINTS_MAX) {
			throw rejected("points", String.valueOf(points.size()));
		}
		List<Point> lines = new ArrayList<>();
		for (JsonNode point : points) {
			OutlineInput.checkFields(point, Set.of("head", "body", "figure"), "points");
			lines.add(new Point(line(point.path("head"), "head", SlideLayouts.HEAD_MAX),
					line(point.path("body"), "body", SlideLayouts.POINT_MAX),
					optional(point.path("figure"), "figure", SlideLayouts.FIGURE_MAX)));
		}
		// 모르는 배치는 목록으로 그린다. 핵심 문장은 비어 있어도 된다
		String layout = node.path("layout").asString("");
		return new Section(SlideLayouts.LAYOUTS.contains(layout) ? layout : "list",
				line(node.path("title"), "slideTitle", SlideLayouts.SLIDE_TITLE_MAX),
				optional(node.path("message"), "message", SlideLayouts.MESSAGE_MAX),
				optional(node.path("figure"), "figure", SlideLayouts.FIGURE_MAX), List.copyOf(lines));
	}

	// 비어 있어도 되는 글. 공백을 한 칸으로 줄이고 길이를 넘으면 비워서 생성을 계속한다
	private static String optional(JsonNode node, String field, int max) {
		String value = clean(node.asString(""));
		int length = value.codePointCount(0, value.length());
		if (length > max) {
			log.info("발표 생성 결과의 {} 길이 {}자가 {}자를 넘어 비웠어요", field, length, max);
			return "";
		}
		return value;
	}

	// 줄바꿈과 겹친 공백은 한 칸으로 줄이고 글상자에 넘치는 길이는 받지 않는다
	private static String line(JsonNode node, String field, int max) {
		String value = clean(OutlineInput.text(node, "presentation", Integer.MAX_VALUE));
		int length = value.codePointCount(0, value.length());
		if (value.isEmpty() || length > max) {
			throw rejected(field, length + " of " + max);
		}
		return value;
	}

	// 이모지와 장식 기호, 앞에 붙은 글머리표를 지우고 공백을 한 칸으로 줄인다. 도와 섭씨, 화씨 같은 문자형 단위와 넓이 단위는 남긴다
	static String clean(String text) {
		StringBuilder kept = new StringBuilder();
		text.codePoints().filter(cp -> !decoration(cp)).forEach(kept::appendCodePoint);
		return LEADING_MARK.matcher(kept.toString().replaceAll("\\s+", " ").strip()).replaceFirst("");
	}

	private static boolean decoration(int cp) {
		boolean unit = cp == 0xB0 || cp >= 0x2100 && cp <= 0x214F || cp >= 0x3380 && cp <= 0x33FF;
		return Character.getType(cp) == Character.OTHER_SYMBOL && !unit || cp >= 0x2190 && cp <= 0x21FF
				|| cp >= 0x1F3FB && cp <= 0x1F3FF || cp == 0x200D || cp == 0x20E3 || cp == 0xFE0F || cp == 0xFE0E
				|| cp == 0x2022;
	}

	// 어느 검사에서 거절했는지만 남기고 생성된 글은 남기지 않는다
	private static JobFailure rejected(String check, String detail) {
		log.warn("발표 생성 결과를 거절했어요 check={} detail={}", check, detail);
		return OpenAiPresentationClient.invalidResult();
	}

	private static JobFailure stale() {
		return new JobFailure("JOB_INPUT_STALE", "저장한 발표 구성이나 디자인, 자료가 바뀌었어요. 최신 값으로 다시 만들어 주세요.", false);
	}
}
