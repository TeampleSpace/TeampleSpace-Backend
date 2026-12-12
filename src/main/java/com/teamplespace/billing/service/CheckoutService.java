package com.teamplespace.billing.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import com.teamplespace.billing.infra.TossClient;
import com.teamplespace.identity.service.AuthService;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 결제 시작, 카드 등록 확인, 상태 조회와 빌링키 발급. 토스 호출은 요청 스레드가 아니라 작업기에서 한다
@Service
public class CheckoutService {

	public record Reply(int status, JsonNode body) {
	}

	private record Row(UUID id, UUID customerId, String customerKey, String kind, String status, String step,
			String planKey, String planVersion, long amountMinor, String currency, String orderName, String termsVersion,
			Instant expiresAt, String failureCode) {
	}

	private record Claim(UUID id, UUID customerId, String customerKey, byte[] authKey, byte[] authIv, int attempts,
			byte[] token) {
	}

	private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final Duration PENDING_TTL = Duration.ofMinutes(30);

	private static final Duration LEASE = Duration.ofMinutes(3);

	private static final int MAX_ATTEMPTS = 6;

	// 새 결제는 사용자마다 시간당 이만큼만 연다. 실패와 재시작을 되풀이해 토스를 끝없이 부르지 못하게 한다
	public static final int HOURLY_STARTS = 10;

	// 토스 오류 코드 중 카드사 거절로 보는 것
	private static final Set<String> DECLINED = Set.of("REJECT_CARD_PAYMENT", "REJECT_CARD_COMPANY",
			"INVALID_STOPPED_CARD", "INVALID_REJECT_CARD", "INVALID_CARD_EXPIRATION", "INVALID_CARD_NUMBER",
			"EXCEED_MAX_AUTH_COUNT", "NOT_SUPPORTED_CARD_TYPE");

	// 키나 계약 문제로 사용자가 고칠 수 없는 것
	private static final Set<String> PROVIDER = Set.of("UNAUTHORIZED_KEY", "INVALID_API_KEY",
			"INCORRECT_BASIC_AUTH_FORMAT", "NOT_SUPPORTED_METHOD", "INVALID_IDEMPOTENCY_KEY", "INVALID_RESPONSE");

	private static final Map<String, String> MESSAGES = Map.of(
			"BILLING_CARD_DECLINED", "카드사에서 카드를 받지 않았어요. 다른 카드로 다시 시도해 주세요.",
			"BILLING_CARD_REGISTRATION_FAILED", "카드 등록을 확인하지 못했어요. 처음부터 다시 시도해 주세요.",
			"BILLING_PROVIDER_UNAVAILABLE", "결제 서비스를 사용할 수 없어요. 잠시 후 다시 시도해 주세요.");

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final IdempotencyStore idempotency;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	private final AuthService auth;

	// 토스 호출은 최대 65초라 공용 스케줄러가 아닌 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public CheckoutService(JdbcClient jdbc, ObjectMapper json, Clock clock, BillingService billing, TossClient toss,
			IdempotencyStore idempotency, TransactionTemplate transaction, AuthService auth,
			@Value("${teamplespace.billing.retry-delay:10s}") Duration retryDelay) {
		this.auth = auth;
		this.jdbc = jdbc;
		this.json = json;
		this.clock = clock;
		this.billing = billing;
		this.toss = toss;
		this.idempotency = idempotency;
		this.transaction = transaction;
		this.retryDelay = retryDelay;
	}

	// 금액, 요금제, 약관 버전은 서버 값으로 고정한다. 같은 요금제의 대기 중인 결제가 있으면 그것을 돌려준다
	@Transactional
	public Reply start(UUID actor, String keyValue, JsonNode body) {
		billing.requireEnabled();
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		// 두 탭에서 동시에 시작해도 결제는 하나만 열린다
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(actor.toString()).query(Integer.class).single();
		var key = IdempotencyStore.Key.of(actor, "POST", "/v1/billing/checkouts", keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(body));
		if (stored.isPresent()) {
			return new Reply(stored.get().status(), json.readTree(stored.get().body()));
		}
		if (!"subscribe".equals(text(body, "kind"))) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "kind", "NOT_ALLOWED", "지금은 구독 시작만 할 수 있어요.");
		}
		String planKey = text(body, "planKey");
		BillingProperties.Plan plan = billing.plan(planKey);
		if (plan == null || plan.amountMinor() <= 0) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "planKey", "INVALID", "결제할 수 있는 요금제가 아니에요.");
		}
		if (!body.path("termsAccepted").isBoolean() || !body.path("termsAccepted").asBoolean()) {
			throw new ApiException(ErrorCode.REQUIRED_CONSENT);
		}
		BillingProperties properties = billing.properties();
		String planVersion = text(body, "planVersion");
		String termsVersion = text(body, "termsVersion");
		if (!properties.planVersion().equals(planVersion) || !properties.termsVersion().equals(termsVersion)) {
			throw new ApiException(ErrorCode.VERSION_CONFLICT);
		}

		Instant now = clock.instant();
		UUID customer = customer(actor);
		Optional<Row> open = rows("WHERE c.open_user_id = UUID_TO_BIN(?) FOR UPDATE", actor.toString()).stream().findFirst();
		Row checkout = null;
		if (open.isPresent()) {
			Row row = open.get();
			if (row.status().equals("processing")) {
				throw new ApiException(ErrorCode.BILLING_CHECKOUT_IN_PROGRESS);
			}
			// 대기 중인 결제는 토스를 부르기 전이라 바꿔도 된다
			if (row.planKey().equals(planKey) && row.planVersion().equals(planVersion)
					&& row.termsVersion().equals(termsVersion) && row.expiresAt().isAfter(now)) {
				checkout = row;
			}
			else {
				jdbc.sql("UPDATE checkout_sessions SET status = 'expired' WHERE id = UUID_TO_BIN(?)").param(row.id().toString()).update();
			}
		}
		int status = 200;
		if (checkout == null) {
			auth.rateLimit("checkout:" + actor, HOURLY_STARTS, 3600);
			UUID id = UUID.randomUUID();
			jdbc.sql("""
					INSERT INTO checkout_sessions (id, user_id, customer_id, kind, plan_key, plan_version, amount_minor, currency,
					                               order_id, order_name, terms_version, terms_accepted_at, status, expires_at)
					VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:user), UUID_TO_BIN(:customer), 'subscribe', :plan, :planVersion,
					        :amount, 'KRW', :orderId, :orderName, :terms, :now, 'pending', :expires)
					""")
				.param("id", id.toString())
				.param("user", actor.toString())
				.param("customer", customer.toString())
				.param("plan", planKey)
				.param("planVersion", planVersion)
				.param("amount", plan.amountMinor())
				.param("orderId", "c" + id.toString().replace("-", ""))
				.param("orderName", "TeampleSpace " + planKey + " 요금제 1개월")
				.param("terms", termsVersion)
				.param("now", utc(now))
				.param("expires", utc(now.plus(PENDING_TTL)))
				.update();
			checkout = row(actor, id);
			status = 201;
		}
		Map<String, Object> tossView = new LinkedHashMap<>();
		tossView.put("clientKey", properties.toss().clientKey());
		tossView.put("customerKey", checkout.customerKey());
		String fake = properties.toss().fakeAuthUrl();
		tossView.put("authUrl", fake == null || fake.isBlank() ? null : fake);
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("checkout", view(checkout));
		result.put("toss", tossView);
		JsonNode response = json.valueToTree(result);
		idempotency.complete(key, true, status, json.writeValueAsString(response), checkout.id());
		return new Reply(status, response);
	}

	// 카드 등록 뒤 받은 인증 키를 맡긴다. 이미 처리 중이거나 끝난 결제는 바꾸지 않고 지금 상태를 돌려준다
	@Transactional
	public Reply confirm(UUID actor, UUID checkoutId, JsonNode body) {
		billing.requireEnabled();
		String authKey = text(body, "authKey");
		if (authKey == null || authKey.isBlank() || authKey.length() > 300) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "authKey", "INVALID", "카드 등록 결과를 확인해 주세요.");
		}
		Row row = rows("WHERE c.id = UUID_TO_BIN(?) AND c.user_id = UUID_TO_BIN(?) FOR UPDATE", checkoutId.toString(),
				actor.toString()).stream().findFirst().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
		if (!row.customerKey().equals(text(body, "customerKey"))) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "customerKey", "MISMATCH", "카드 등록 결과를 확인해 주세요.");
		}
		Instant now = clock.instant();
		if (row.status().equals("expired") || (row.status().equals("pending") && !row.expiresAt().isAfter(now))) {
			throw new ApiException(ErrorCode.BILLING_CHECKOUT_EXPIRED);
		}
		if (!row.status().equals("pending")) {
			return status(row, 200);
		}
		BillingCipher.Sealed sealed = cipher().seal(authKey, aad(checkoutId));
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'processing', step = 'issue', auth_key_ciphertext = :ciphertext,
				       auth_key_iv = :iv, next_attempt_at = :now
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("ciphertext", sealed.ciphertext())
			.param("iv", sealed.iv())
			.param("now", utc(now))
			.param("id", checkoutId.toString())
			.update();
		return status(row(actor, checkoutId), 202);
	}

	@Transactional(readOnly = true)
	public Reply get(UUID actor, UUID checkoutId) {
		billing.requireEnabled();
		return status(row(actor, checkoutId), 200);
	}

	// 한 번에 하나씩 처리한다. 외부 호출 중에는 행 잠금 대신 임대를 쥔다
	@Scheduled(fixedDelayString = "${teamplespace.billing.poll-interval:1s}")
	public void poll() {
		if (!billing.enabled() || !draining.compareAndSet(false, true)) {
			return;
		}
		worker.execute(() -> {
			try {
				Optional<Claim> claim;
				while ((claim = transaction.execute(status -> claim())).isPresent()) {
					issue(claim.get());
				}
			}
			finally {
				draining.set(false);
			}
		});
	}

	@PreDestroy
	void stop() {
		worker.shutdownNow();
	}

	private Optional<Claim> claim() {
		LocalDateTime now = utc(clock.instant());
		Optional<Claim> found = jdbc.sql("""
				SELECT BIN_TO_UUID(c.id), BIN_TO_UUID(c.customer_id), b.customer_key, c.auth_key_ciphertext, c.auth_key_iv, c.attempts
				FROM checkout_sessions c JOIN billing_customers b ON b.id = c.customer_id
				WHERE c.status = 'processing' AND c.step = 'issue' AND c.next_attempt_at <= :now
				  AND (c.lease_expires_at IS NULL OR c.lease_expires_at < :now)
				ORDER BY c.next_attempt_at LIMIT 1 FOR UPDATE OF c SKIP LOCKED
				""")
			.param("now", now)
			.query((rs, n) -> new Claim(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)), rs.getString(3),
					rs.getBytes(4), rs.getBytes(5), rs.getInt(6) + 1, uuidBytes()))
			.optional();
		found.ifPresent(claim -> jdbc.sql("""
				UPDATE checkout_sessions SET lease_token = :token, lease_expires_at = :until, attempts = attempts + 1
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("token", claim.token())
			.param("until", utc(clock.instant().plus(LEASE)))
			.param("id", claim.id().toString())
			.update());
		return found;
	}

	private void issue(Claim claim) {
		TossClient.Result result;
		if (claim.authKey() == null) {
			result = new TossClient.Failure(0, "INVALID_RESPONSE", false);
		}
		else {
			String authKey = null;
			try {
				authKey = cipher().open(claim.authKey(), claim.authIv(), aad(claim.id()));
			}
			catch (RuntimeException ex) {
				// 암호화 키가 바뀌면 다시 읽을 수 없으니 임대 만료마다 되풀이하지 않고 끝낸다
				log.error("인증 키를 복호화하지 못했습니다 checkout={}", claim.id());
			}
			// 같은 결제는 같은 멱등 키로 불러 빌링키가 두 번 발급되지 않는다
			result = authKey == null ? new TossClient.Failure(0, "AUTH_KEY_UNREADABLE", false)
					: toss.issueBillingKey(authKey, claim.customerKey(), "issue-" + claim.id());
		}
		TossClient.Result outcome = result;
		transaction.executeWithoutResult(status -> finish(claim, outcome));
	}

	private void finish(Claim claim, TossClient.Result result) {
		boolean held = jdbc.sql("""
				SELECT 1 FROM checkout_sessions
				WHERE id = UUID_TO_BIN(?) AND status = 'processing' AND step = 'issue' AND lease_token = ? FOR UPDATE
				""").params(claim.id().toString(), claim.token()).query(Integer.class).optional().isPresent();
		if (!held) {
			return;
		}
		Instant now = clock.instant();
		if (result instanceof TossClient.Issued issued) {
			BillingCipher.Sealed sealed = cipher().seal(issued.billingKey(), aad(claim.customerId()));
			String number = issued.cardNumber();
			jdbc.sql("""
					UPDATE billing_customers SET billing_key_ciphertext = :ciphertext, billing_key_iv = :iv, billing_key_version = 1,
					       billing_key_hash = :hash, billing_key_issued_at = :now, card_issuer_code = :issuer, card_last4 = :last4
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("ciphertext", sealed.ciphertext())
				.param("iv", sealed.iv())
				.param("hash", sha256(issued.billingKey()))
				.param("now", utc(now))
				.param("issuer", clip(issued.issuerCode(), 8))
				.param("last4", number == null || number.length() < 4 ? null : number.substring(number.length() - 4))
				.param("id", claim.customerId().toString())
				.update();
			// 승인 단계는 다음 변경에서 이어 받는다
			jdbc.sql("""
					UPDATE checkout_sessions SET step = 'approve', auth_key_ciphertext = NULL, auth_key_iv = NULL,
					       lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :now
					WHERE id = UUID_TO_BIN(:id)
					""").param("now", utc(now)).param("id", claim.id().toString()).update();
			log.info("빌링키를 저장했습니다 checkout={}", claim.id());
			return;
		}
		TossClient.Failure failure = (TossClient.Failure) result;
		if (failure.unknown() && claim.attempts() < MAX_ATTEMPTS) {
			Duration delay = retryDelay.multipliedBy(1L << (claim.attempts() - 1));
			jdbc.sql("""
					UPDATE checkout_sessions SET lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :next
					WHERE id = UUID_TO_BIN(:id)
					""").param("next", utc(now.plus(delay))).param("id", claim.id().toString()).update();
			log.warn("빌링키 발급 결과를 알 수 없어 다시 시도합니다 checkout={} status={} code={}", claim.id(), failure.status(), failure.code());
			return;
		}
		// 본문에 코드가 없는 응답도 공급사 쪽 문제로 본다
		String code = failure.unknown() || failure.status() == 401 || failure.code() == null || PROVIDER.contains(failure.code())
				? "BILLING_PROVIDER_UNAVAILABLE"
				: DECLINED.contains(failure.code()) ? "BILLING_CARD_DECLINED" : "BILLING_CARD_REGISTRATION_FAILED";
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'failed', failure_code = :code, provider_failure_code = :provider,
				       auth_key_ciphertext = NULL, auth_key_iv = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("code", code)
			.param("provider", clip(failure.code(), 64))
			.param("id", claim.id().toString())
			.update();
		log.warn("빌링키를 발급하지 못했습니다 checkout={} status={} code={}", claim.id(), failure.status(), failure.code());
	}

	// 사용자마다 토스 고객 하나. customerKey는 사용자 id와 무관한 무작위 값이다
	private UUID customer(UUID actor) {
		Optional<String> found = jdbc.sql("SELECT BIN_TO_UUID(id) FROM billing_customers WHERE user_id = UUID_TO_BIN(?) AND provider = 'toss'")
			.param(actor.toString()).query(String.class).optional();
		if (found.isPresent()) {
			return UUID.fromString(found.get());
		}
		UUID id = UUID.randomUUID();
		jdbc.sql("INSERT INTO billing_customers (id, user_id, provider, customer_key) VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'toss', ?)")
			.params(id.toString(), actor.toString(), UUID.randomUUID().toString())
			.update();
		return id;
	}

	private Row row(UUID actor, UUID checkoutId) {
		return rows("WHERE c.id = UUID_TO_BIN(?) AND c.user_id = UUID_TO_BIN(?)", checkoutId.toString(), actor.toString())
			.stream().findFirst().orElseThrow(() -> new ApiException(ErrorCode.NOT_FOUND));
	}

	private List<Row> rows(String where, Object... params) {
		return jdbc.sql("""
				SELECT BIN_TO_UUID(c.id), BIN_TO_UUID(c.customer_id), b.customer_key, c.kind, c.status, c.step, c.plan_key,
				       c.plan_version, c.amount_minor, c.currency, c.order_name, c.terms_version, c.expires_at, c.failure_code
				FROM checkout_sessions c JOIN billing_customers b ON b.id = c.customer_id
				""" + where)
			.params(params)
			.query((rs, n) -> new Row(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)), rs.getString(3),
					rs.getString(4), rs.getString(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getLong(9),
					rs.getString(10), rs.getString(11), rs.getString(12),
					rs.getObject(13, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getString(14)))
			.list();
	}

	private Reply status(Row row, int status) {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("checkout", view(row));
		// 구독은 승인을 여는 변경에서 채운다
		result.put("subscription", null);
		return new Reply(status, json.valueToTree(result));
	}

	// 기한이 지난 대기 결제는 행을 바꾸지 않고 만료로 보여 준다
	private Map<String, Object> view(Row row) {
		String status = row.status().equals("pending") && !row.expiresAt().isAfter(clock.instant()) ? "expired" : row.status();
		Map<String, Object> view = new LinkedHashMap<>();
		view.put("id", row.id().toString());
		view.put("kind", row.kind());
		view.put("status", status);
		view.put("planKey", row.planKey());
		view.put("planVersion", row.planVersion());
		view.put("amountMinor", row.amountMinor());
		view.put("currency", row.currency());
		view.put("orderName", row.orderName());
		view.put("expiresAt", row.expiresAt());
		view.put("failure", row.failureCode() == null ? null
				: Map.of("code", row.failureCode(), "message", MESSAGES.getOrDefault(row.failureCode(), "결제를 처리하지 못했어요."),
						"retryable", true));
		return view;
	}

	private BillingCipher cipher() {
		return new BillingCipher(billing.encryptionKey());
	}

	private static byte[] aad(UUID id) {
		return id.toString().getBytes(StandardCharsets.UTF_8);
	}

	private static byte[] uuidBytes() {
		byte[] token = new byte[16];
		RANDOM.nextBytes(token);
		return token;
	}

	private static byte[] sha256(String value) {
		try {
			return MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8));
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String text(JsonNode body, String field) {
		JsonNode node = body == null ? null : body.get(field);
		return node != null && node.isString() ? node.asString() : null;
	}

	private static String clip(String value, int max) {
		return value == null || value.length() <= max ? value : value.substring(0, max);
	}

	private static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
