package com.teamplespace.billing.service;

import java.net.URI;
import java.time.Clock;
import java.time.Duration;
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
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;
import java.util.stream.Stream;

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

	// 환불에서 사용으로 보는 작업 유형. 한도에서 차감하는 작업에 차감하지 않는 AI 작업을 더한다
	// 새 AI 작업 유형이 생기면 한도에 넣지 않더라도 여기에 더한다. AI를 쓰지 않는 본문 추출은 넣지 않는다
	static final Set<String> REFUND_USE = Stream.concat(JOB_METRICS.keySet().stream(),
			Stream.of("outline_generation", "slide_revision")).collect(Collectors.toUnmodifiableSet());

	static final List<String> METRICS = List.of("presentationGeneration", "materialAi", OWNED_PROJECTS, UPLOAD_BYTES);

	private static final String FREE = "free";
	private static final ZoneId PERIOD_ZONE = ZoneId.of("Asia/Seoul");

	public record Usage(long used, Long limit) {
	}

	public record Period(Instant start, Instant end) {
	}

	// 지금 적용되는 요금제와 기간. 살아 있는 구독이 없으면 free와 달력 월이다. refunding이면 환불을 처리하는 중이다
	record Current(String planKey, String status, Period period, boolean cancelAtPeriodEnd, boolean hasCard,
			String issuerCode, String last4, int retryCount, Instant nextChargeAt, String pendingPlanKey, boolean refunding) {
	}

	// 환불 판단. paidAt은 기준 결제의 승인 시각이고 reason은 period_passed, used, status는 processing, failed다
	record Refund(Instant paidAt, boolean eligible, String reason, Instant deadline, String status) {
	}

	static final Duration REFUND_WINDOW = Duration.ofDays(7);

	// 토스페이먼츠 카드사 두 자리 코드. 모르는 코드는 카드로 보여 준다
	private static final Map<String, String> CARD_COMPANIES = Map.ofEntries(Map.entry("3K", "기업BC"),
			Map.entry("46", "광주"), Map.entry("71", "롯데"), Map.entry("30", "산업"), Map.entry("31", "BC"),
			Map.entry("51", "삼성"), Map.entry("38", "새마을"), Map.entry("41", "신한"), Map.entry("62", "신협"),
			Map.entry("36", "씨티"), Map.entry("33", "우리"), Map.entry("W1", "우리"), Map.entry("37", "우체국"),
			Map.entry("39", "저축은행"), Map.entry("35", "전북"), Map.entry("42", "제주"), Map.entry("15", "카카오뱅크"),
			Map.entry("3A", "케이뱅크"), Map.entry("24", "토스뱅크"), Map.entry("21", "하나"), Map.entry("61", "현대"),
			Map.entry("11", "KB국민"), Map.entry("91", "NH농협"), Map.entry("34", "Sh수협"), Map.entry("6D", "다이너스"),
			Map.entry("4M", "마스터"), Map.entry("3C", "유니온페이"), Map.entry("7A", "아메리칸 익스프레스"),
			Map.entry("4J", "JCB"), Map.entry("4V", "VISA"));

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
		result.put("checkoutEnabled", true);
		result.put("testMode", testMode);
		result.put("plans", plans);
		return result;
	}

	public Map<String, Object> subscription(UUID user) {
		requireEnabled();
		Current current = current(user);
		Map<String, Object> usage = usage(user, current, current.planKey());
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("planKey", current.planKey());
		result.put("status", current.status());
		result.put("currentPeriod", Map.of("start", current.period().start(), "end", current.period().end()));
		result.put("cancelAtPeriodEnd", current.cancelAtPeriodEnd());
		boolean paid = !FREE.equals(current.planKey());
		boolean pastDue = current.status().equals("past_due");
		result.put("nextChargeAt", !paid || current.cancelAtPeriodEnd() ? null
				: pastDue ? current.nextChargeAt() : current.period().end());
		// 토스에서 빌링키가 지워졌으면 결제 수단이 없다
		result.put("paymentMethod", paid && current.hasCard() ? Map.of("cardCompany", current.issuerCode() == null ? "카드"
				: CARD_COMPANIES.getOrDefault(current.issuerCode(), "카드"),
				"last4", current.last4() == null ? "" : current.last4()) : null);
		Map<String, Object> retry = null;
		if (pastDue) {
			// 처리 중인 재시도는 다음 시각이 없다
			retry = new LinkedHashMap<>();
			retry.put("attempt", current.retryCount());
			retry.put("maxAttempts", RenewalService.MAX_RETRIES);
			retry.put("nextAttemptAt", current.nextChargeAt());
		}
		result.put("retry", retry);
		// 해지를 예약했으면 하위 변경은 적용되지 않는다
		result.put("pendingPlan", current.pendingPlanKey() == null || current.cancelAtPeriodEnd() ? null
				: Map.of("planKey", current.pendingPlanKey(), "effectiveAt", current.period().end()));
		Refund refund = paid ? refund(user) : null;
		Map<String, Object> refundView = null;
		if (refund != null) {
			refundView = new LinkedHashMap<>();
			refundView.put("eligible", refund.eligible());
			refundView.put("reason", refund.reason());
			refundView.put("deadline", refund.deadline());
			refundView.put("status", refund.status());
		}
		result.put("refund", refundView);
		result.put("lastEnded", paid ? null : lastEnded(user));
		result.put("testMode", testMode);
		result.put("usage", usage);
		return result;
	}

	// 살아 있는 구독. 기간이 끝났어도 정기 결제가 갱신하거나 끝낼 때까지는 그 요금제다. 재시도 중에도 유료 한도를 둔다
	Current current(UUID user) {
		return jdbc.sql("""
				SELECT s.plan_key, s.status, s.current_period_start, s.current_period_end, s.cancel_at_period_end,
				       b.billing_key_hash IS NOT NULL, b.card_issuer_code, b.card_last4, s.retry_count, s.next_charge_at,
				       s.pending_plan_key,
				       EXISTS (SELECT 1 FROM billing_transactions r WHERE r.subscription_id = s.id AND r.kind = 'refund' AND r.state = 'pending')
				FROM subscriptions s JOIN billing_customers b ON b.id = s.customer_id
				WHERE s.live_user_id = UUID_TO_BIN(?)
				""")
			.param(user.toString())
			.query((rs, n) -> new Current(rs.getString(1), rs.getString(2),
					new Period(rs.getObject(3, LocalDateTime.class).toInstant(ZoneOffset.UTC),
							rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC)),
					rs.getBoolean(5), rs.getBoolean(6), rs.getString(7), rs.getString(8), rs.getInt(9),
					instant(rs.getObject(10, LocalDateTime.class)), rs.getString(11), rs.getBoolean(12)))
			.optional()
			.orElseGet(this::free);
	}

	private Current free() {
		return new Current(FREE, FREE, period(), false, false, null, null, 0, null, null, false);
	}

	// 환불 기준은 살아 있는 구독의 가장 최근 결제다. 상위 변경 차액은 기준이 아니고 기준 뒤의 차액은 같이 환불한다
	// 환불로 먼저 취소된 기준 결제도 승인됐던 결제라 기준으로 남겨 같은 요청의 처리 상태를 계속 보인다
	// 기준 결제 뒤 7일 안이고 그 뒤로 한도에서 차감되는 AI 작업이 없어야 환불할 수 있다. 구독이 없으면 null이다
	Refund refund(UUID user) {
		record Base(Instant paid, boolean done) {
		}
		Base base = jdbc.sql("""
				SELECT t.approved_at, t.state = 'done' FROM billing_transactions t
				JOIN subscriptions s ON s.id = t.subscription_id
				LEFT JOIN checkout_sessions c ON c.id = t.checkout_session_id
				WHERE s.live_user_id = UUID_TO_BIN(?) AND t.kind = 'charge' AND t.approved_at IS NOT NULL
				  AND (c.kind IS NULL OR c.kind <> 'upgrade')
				ORDER BY t.approved_at DESC LIMIT 1
				""")
			.param(user.toString())
			.query((rs, n) -> new Base(rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getBoolean(2)))
			.optional()
			.orElse(null);
		if (base == null) {
			return null;
		}
		Instant paid = base.paid();
		Instant deadline = paid.plus(REFUND_WINDOW);
		List<String> states = jdbc.sql("""
				SELECT r.state FROM billing_transactions r
				JOIN subscriptions s ON s.id = r.subscription_id
				JOIN billing_transactions t ON t.provider = r.provider AND t.order_id = r.order_id AND t.kind = 'charge'
				WHERE s.live_user_id = UUID_TO_BIN(:user) AND r.kind = 'refund' AND t.approved_at >= :paid
				""")
			.param("user", user.toString())
			.param("paid", utc(paid))
			.query(String.class)
			.list();
		if (states.contains("pending") || states.contains("failed")) {
			return new Refund(paid, false, null, deadline, states.contains("pending") ? "processing" : "failed");
		}
		// 환불 요청 없이 토스에서 취소된 기준 결제는 환불할 것이 없다
		if (states.isEmpty() && !base.done()) {
			return new Refund(paid, false, "canceled", deadline, null);
		}
		if (!clock.instant().isBefore(deadline)) {
			return new Refund(paid, false, "period_passed", deadline, null);
		}
		// 실패와 취소는 세지 않는다. 한도 차감과 같은 상태 기준이다
		long used = jdbc.sql("""
				SELECT COUNT(*) FROM jobs
				WHERE requester_id = UUID_TO_BIN(:user) AND type IN (:types) AND created_at >= :paid
				  AND status IN ('queued', 'running', 'succeeded')
				""")
			.param("user", user.toString())
			.param("types", REFUND_USE)
			.param("paid", utc(paid))
			.query(Long.class).single();
		return new Refund(paid, used == 0, used == 0 ? null : "used", deadline, null);
	}

	// 무료로 돌아온 이유와 시각. 가장 최근에 끝난 구독을 본다
	private Map<String, Object> lastEnded(UUID user) {
		return jdbc.sql("""
				SELECT ended_reason, ended_at FROM subscriptions
				WHERE user_id = UUID_TO_BIN(?) AND ended_reason IS NOT NULL
				ORDER BY ended_at DESC LIMIT 1
				""")
			.param(user.toString())
			.query((rs, n) -> Map.<String, Object>of("reason", rs.getString(1),
					"at", rs.getObject(2, LocalDateTime.class).toInstant(ZoneOffset.UTC)))
			.optional()
			.orElse(null);
	}

	// 내 결제와 실패, 취소 기록을 최근 순으로 나눠 준다. 승인 중인 정기 결제는 끝난 뒤에 보인다
	// 부분 취소된 결제는 결제가 남아 있어 done이다. 취소되어도 시각은 승인 시각 그대로라 목록 순서와 커서가 흔들리지 않는다
	// 커서는 앞 페이지 마지막 기록의 식별자이고 내 기록만 받는다
	public Map<String, Object> transactions(UUID actor, String cursor, Integer limit) {
		int size = limit == null ? 20 : limit;
		if (size < 1 || size > 100) {
			throw new ApiException(ErrorCode.VALIDATION_FAILED);
		}
		StringBuilder sql = new StringBuilder("""
				SELECT BIN_TO_UUID(id) AS id, kind, state, order_name, amount_minor, currency, occurred_at, receipt_url, test_mode
				FROM billing_transactions
				WHERE user_id = UUID_TO_BIN(:user) AND state <> 'pending'
				""");
		Map<String, Object> params = new LinkedHashMap<>();
		params.put("user", actor.toString());
		if (cursor != null && !cursor.isEmpty()) {
			String last;
			try {
				last = UUID.fromString(cursor).toString();
			}
			catch (IllegalArgumentException ex) {
				throw new ApiException(ErrorCode.INVALID_CURSOR);
			}
			LocalDateTime after = jdbc.sql("""
					SELECT occurred_at FROM billing_transactions
					WHERE id = UUID_TO_BIN(:id) AND user_id = UUID_TO_BIN(:user) AND state <> 'pending'
					""")
				.param("id", last)
				.param("user", actor.toString())
				.query(LocalDateTime.class)
				.optional()
				.orElseThrow(() -> new ApiException(ErrorCode.INVALID_CURSOR));
			sql.append(" AND (occurred_at < :after OR (occurred_at = :after AND id < UUID_TO_BIN(:cursor)))");
			params.put("after", after);
			params.put("cursor", last);
		}
		sql.append(" ORDER BY occurred_at DESC, id DESC LIMIT :limit");
		params.put("limit", size + 1);
		List<Map<String, Object>> rows = jdbc.sql(sql.toString()).params(params).query((rs, row) -> {
			Map<String, Object> item = new LinkedHashMap<>();
			item.put("id", rs.getString("id"));
			item.put("kind", rs.getString("kind").equals("charge") ? "payment" : rs.getString("kind"));
			item.put("description", rs.getString("order_name"));
			item.put("amountMinor", rs.getLong("amount_minor"));
			item.put("currency", rs.getString("currency"));
			item.put("status", rs.getString("state").equals("partial_canceled") ? "done" : rs.getString("state"));
			item.put("occurredAt", instant(rs.getObject("occurred_at", LocalDateTime.class)));
			item.put("receiptUrl", rs.getString("receipt_url"));
			item.put("testMode", rs.getBoolean("test_mode"));
			return item;
		}).list();
		Map<String, Object> page = new LinkedHashMap<>();
		page.put("items", rows.subList(0, Math.min(size, rows.size())));
		page.put("nextCursor", rows.size() > size ? rows.get(size - 1).get("id") : null);
		return page;
	}

	private static Instant instant(LocalDateTime value) {
		return value == null ? null : value.toInstant(ZoneOffset.UTC);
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
		Current current = current(user);
		if (current.refunding()) {
			// 환불을 처리하는 동안은 무료 한도로 본다. 끝나기 전에 쓴 유료 한도가 환불 뒤에 남지 않는다
			current = free();
		}
		Usage usage = usage(user, metric, current);
		if (usage.limit() == null || usage.used() + adding <= usage.limit()) {
			return;
		}
		Instant resetsAt = JOB_METRICS.containsValue(metric) ? current.period().end() : null;
		throw ApiException.usageLimit(metric, usage.limit(), usage.used(), resetsAt, current.planKey());
	}

	// 무료 사용량은 한국 시간 달력 월로 센다
	public Period period() {
		ZonedDateTime start = LocalDate.now(clock.withZone(PERIOD_ZONE)).withDayOfMonth(1).atStartOfDay(PERIOD_ZONE);
		return new Period(start.toInstant(), start.plusMonths(1).toInstant());
	}

	// 구독 중이면 그 요금제의 지금 한도를 쓰고 사용량은 구독 기간으로 센다
	private Usage usage(UUID user, String metric, Current current) {
		Long limit = limits(properties.plans().get(current.planKey())).get(metric);
		return new Usage(used(user, metric, current.period()), limit);
	}

	// 지금 기간의 사용량을 planKey의 한도로 보여 준다. 요금제를 바꾼 뒤의 사용량 미리 보기에도 쓴다
	Map<String, Object> usage(UUID user, Current current, String planKey) {
		Map<String, Object> usage = new LinkedHashMap<>();
		for (String metric : METRICS) {
			usage.put(metric, new Usage(used(user, metric, current.period()), limits(properties.plans().get(planKey)).get(metric)));
		}
		return usage;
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
