package com.teamplespace.billing.service;

import java.net.URI;
import java.time.Clock;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

import com.teamplespace.platform.ai.OpenAiResponsesClient;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

// 요금제와 내 구독, 사용량. 한도 판정도 이 사용량을 쓴다
@Service
@EnableConfigurationProperties(BillingProperties.class)
public class BillingService {

	public static final String OWNED_PROJECTS = "ownedProjects";
	public static final String UPLOAD_BYTES = "uploadBytes";

	// 작업 유형이 차감되는 한도. 목차 생성과 슬라이드 AI 수정은 세지 않는다. 출처 대조와 발표 대본은 생길 작업이다
	public static final Map<String, String> JOB_METRICS = Map.of(
			"presentation_generation", "presentationGeneration",
			"material_summary", "materialAi",
			"material_research", "materialAi",
			"material_verification", "materialAi",
			"presentation_script", "materialAi");

	static final List<String> METRICS = List.of("presentationGeneration", "materialAi", OWNED_PROJECTS, UPLOAD_BYTES);

	private static final String FREE = "free";
	private static final ZoneId PERIOD_ZONE = ZoneId.of("Asia/Seoul");

	public record Usage(long used, Long limit) {
	}

	public record Period(Instant start, Instant end) {
	}

	private final JdbcClient jdbc;
	private final Clock clock;
	private final BillingProperties properties;
	private final boolean enabled;
	private final boolean testMode;
	private final byte[] encryptionKey;

	public BillingService(JdbcClient jdbc, Clock clock, BillingProperties properties) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.properties = properties;
		String client = properties.toss() == null || properties.toss().clientKey() == null ? "" : properties.toss().clientKey();
		String secret = properties.toss() == null || properties.toss().secretKey() == null ? "" : properties.toss().secretKey();
		boolean keys = !client.isBlank() && !secret.isBlank();
		// 키 값은 메시지에 넣지 않는다
		if (keys && client.startsWith("test_") != secret.startsWith("test_")) {
			throw new IllegalStateException("TOSS_CLIENT_KEY와 TOSS_SECRET_KEY는 둘 다 테스트 키이거나 둘 다 라이브 키여야 합니다");
		}
		if (properties.plans() == null || !properties.plans().containsKey(FREE)) {
			throw new IllegalStateException("teamplespace.billing.plans에 free 요금제가 필요합니다");
		}
		properties.plans().forEach((key, plan) -> {
			if (plan == null || plan.amountMinor() < 0) {
				throw new IllegalStateException("요금제 금액은 0 이상이어야 합니다: " + key);
			}
			limits(plan).forEach((metric, limit) -> {
				if (!METRICS.contains(metric)) {
					throw new IllegalStateException("알 수 없는 한도 이름입니다: " + key + "." + metric);
				}
				if (limit == null || limit < 0) {
					throw new IllegalStateException("한도는 0 이상이어야 합니다: " + key + "." + metric);
				}
			});
		});
		this.enabled = properties.enabled() && keys;
		this.testMode = keys && client.startsWith("test_");
		String fakeAuthUrl = properties.toss() == null ? null : properties.toss().fakeAuthUrl();
		if (keys && !testMode && fakeAuthUrl != null && !fakeAuthUrl.isBlank()) {
			throw new IllegalStateException("TOSS_FAKE_AUTH_URL은 토스페이먼츠 테스트 키와 함께만 쓸 수 있습니다");
		}
		if (enabled) {
			if (!OpenAiResponsesClient.validEndpoint(URI.create(properties.toss().apiBase()))) {
				throw new IllegalStateException("TOSS_API_BASE는 https 주소이거나 127.0.0.1의 http 주소여야 합니다");
			}
			byte[] key;
			try {
				key = Base64.getDecoder().decode(properties.encryptionKey() == null ? "" : properties.encryptionKey().strip());
			}
			catch (IllegalArgumentException ex) {
				key = new byte[0];
			}
			if (key.length != 32) {
				throw new IllegalStateException("BILLING_KEY_ENCRYPTION_KEY는 base64로 적은 32바이트여야 합니다");
			}
			this.encryptionKey = key;
		}
		else {
			this.encryptionKey = null;
		}
	}

	public boolean testMode() {
		return testMode;
	}

	public BillingProperties properties() {
		return properties;
	}

	// 구독이 켜져 있을 때만 있다
	public byte[] encryptionKey() {
		return encryptionKey;
	}

	public BillingProperties.Plan plan(String planKey) {
		return planKey == null || FREE.equals(planKey) ? null : properties.plans().get(planKey);
	}

	public boolean enabled() {
		return enabled;
	}

	public Map<String, Object> plans() {
		requireEnabled();
		List<Map<String, Object>> plans = properties.plans().entrySet().stream()
			.sorted(Comparator.comparingLong(entry -> entry.getValue().amountMinor()))
			.map(entry -> Map.<String, Object>of("planKey", entry.getKey(), "amountMinor", entry.getValue().amountMinor(),
					"interval", "month", "limits", limitView(entry.getValue())))
			.toList();
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("planVersion", properties.planVersion());
		result.put("currency", "KRW");
		result.put("termsVersion", properties.termsVersion());
		result.put("checkoutEnabled", false);
		result.put("testMode", testMode);
		result.put("plans", plans);
		return result;
	}

	// 결제 전이라 모든 사용자가 free다
	public Map<String, Object> subscription(UUID user) {
		requireEnabled();
		Period period = period();
		Map<String, Object> usage = new LinkedHashMap<>();
		for (String metric : METRICS) {
			usage.put(metric, usage(user, metric, period));
		}
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("planKey", FREE);
		result.put("status", FREE);
		result.put("currentPeriod", Map.of("start", period.start(), "end", period.end()));
		result.put("cancelAtPeriodEnd", false);
		result.put("testMode", testMode);
		result.put("usage", usage);
		return result;
	}

	// 작업 유형에 걸린 한도를 확인한다. 세지 않는 유형은 그냥 지나간다
	public void checkJob(UUID user, String type) {
		String metric = JOB_METRICS.get(type);
		if (metric != null) {
			check(user, metric, 1);
		}
	}

	// 더할 양까지 넣어 한도를 넘으면 거절한다. 구독이 꺼져 있으면 보지 않는다
	// 사용자 행을 잠가 같은 사용자의 판정과 생성을 줄 세운다. 커밋된 읽기라 잠근 뒤에 세면 앞 요청이 만든 것까지 보인다
	// 호출하는 쪽은 프로젝트를 먼저 잠가 프로젝트 다음 사용자 순서를 지킨다
	public void check(UUID user, String metric, long adding) {
		if (!enabled || user == null) {
			return;
		}
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(user.toString()).query(Integer.class)
			.optional();
		Period period = period();
		Usage usage = usage(user, metric, period);
		if (usage.limit() == null || usage.used() + adding <= usage.limit()) {
			return;
		}
		Instant resetsAt = JOB_METRICS.containsValue(metric) ? period.end() : null;
		throw ApiException.usageLimit(metric, usage.limit(), usage.used(), resetsAt, FREE);
	}

	public Usage usage(UUID user, String metric) {
		return usage(user, metric, period());
	}

	// 무료 사용량은 한국 시간 달력 월로 센다
	public Period period() {
		ZonedDateTime start = LocalDate.now(clock.withZone(PERIOD_ZONE)).withDayOfMonth(1).atStartOfDay(PERIOD_ZONE);
		return new Period(start.toInstant(), start.plusMonths(1).toInstant());
	}

	private Usage usage(UUID user, String metric, Period period) {
		Long limit = limits(properties.plans().get(FREE)).get(metric);
		return new Usage(used(user, metric, period), limit);
	}

	private long used(UUID user, String metric, Period period) {
		if (metric.equals(OWNED_PROJECTS)) {
			return jdbc.sql("SELECT COUNT(*) FROM projects WHERE owner_user_id = UUID_TO_BIN(?) AND status = 'active'")
				.param(user.toString()).query(Long.class).single();
		}
		if (metric.equals(UPLOAD_BYTES)) {
			// 살아 있는 프로젝트의 전송 중인 업로드, 지우지 않은 자료의 파일, 올린 메모 이미지를 올린 사람 기준으로 더한다
			// 조사 결과를 저장하며 서버가 복사한 웹 이미지는 업로드가 아니라 세지 않는다
			return jdbc.sql("""
					SELECT COALESCE(SUM(u.size_bytes), 0) FROM uploads u
					JOIN projects p ON p.id = u.project_id AND p.status = 'active'
					LEFT JOIN materials m ON m.source_file_id = u.file_object_id
					WHERE u.user_id = UUID_TO_BIN(:user)
					  AND ((u.state = 'prepared' AND u.expires_at > :now)
					    OR (u.state = 'consumed' AND (u.kind = 'image' OR (m.id IS NOT NULL AND m.deleted_at IS NULL))))
					""")
				.param("user", user.toString())
				.param("now", utc(clock.instant()))
				.query(Long.class).single();
		}
		List<String> types = JOB_METRICS.entrySet().stream().filter(entry -> entry.getValue().equals(metric))
			.map(Map.Entry::getKey).toList();
		if (types.isEmpty()) {
			throw new IllegalArgumentException(metric);
		}
		// 실패와 취소는 차감하지 않는다
		return jdbc.sql("""
				SELECT COUNT(*) FROM jobs
				WHERE requester_id = UUID_TO_BIN(:user) AND type IN (:types) AND created_at >= :start AND created_at < :end
				  AND status IN ('queued', 'running', 'succeeded')
				""")
			.param("user", user.toString())
			.param("types", types)
			.param("start", utc(period.start()))
			.param("end", utc(period.end()))
			.query(Long.class).single();
	}

	public void requireEnabled() {
		if (!enabled) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
	}

	private static Map<String, Long> limits(BillingProperties.Plan plan) {
		return plan == null || plan.limits() == null ? Map.of() : plan.limits();
	}

	// 적지 않은 한도는 null로 내려 무제한을 알린다
	private static Map<String, Long> limitView(BillingProperties.Plan plan) {
		Map<String, Long> view = new LinkedHashMap<>();
		for (String metric : METRICS) {
			view.put(metric, limits(plan).get(metric));
		}
		return view;
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
