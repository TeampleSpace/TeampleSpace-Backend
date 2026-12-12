package com.teamplespace.billing.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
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

	private record Claim(UUID id, UUID user, UUID customerId, String customerKey, String step, byte[] authKey,
			byte[] authIv, int attempts, byte[] token, String orderId, long amountMinor, String orderName, byte[] billingKey,
			byte[] billingIv, String kind, String planKey, String planVersion) {
	}

	private static final Logger log = LoggerFactory.getLogger(CheckoutService.class);

	private static final SecureRandom RANDOM = new SecureRandom();

	private static final Duration PENDING_TTL = Duration.ofMinutes(30);

	private static final Duration LEASE = Duration.ofMinutes(3);

	private static final int MAX_ATTEMPTS = 6;

	// 결과를 모르는 승인은 실패로 끝내지 않고 이 간격까지 늘려 가며 확인한다
	private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(15);

	private static final ZoneId PERIOD_ZONE = ZoneId.of("Asia/Seoul");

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
			"BILLING_PROVIDER_UNAVAILABLE", "결제 서비스를 사용할 수 없어요. 잠시 후 다시 시도해 주세요.",
			"BILLING_PAYMENT_FAILED", "결제가 승인되지 않았어요. 처음부터 다시 시도해 주세요.");

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final IdempotencyStore idempotency;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	private final AuthService auth;

	private final SubscriptionService subscriptions;

	private final BillingKeyDeletionService deletions;

	// 토스 호출은 최대 65초라 공용 스케줄러가 아닌 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public CheckoutService(JdbcClient jdbc, ObjectMapper json, Clock clock, BillingService billing, TossClient toss,
			IdempotencyStore idempotency, TransactionTemplate transaction, AuthService auth, SubscriptionService subscriptions,
			BillingKeyDeletionService deletions, @Value("${teamplespace.billing.retry-delay:10s}") Duration retryDelay) {
		this.auth = auth;
		this.deletions = deletions;
		this.subscriptions = subscriptions;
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
		if ("upgrade".equals(text(body, "kind"))) {
			return upgrade(actor, key, body);
		}
		if ("card_change".equals(text(body, "kind"))) {
			return cardChange(actor, key);
		}
		if (!"subscribe".equals(text(body, "kind"))) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "kind", "NOT_ALLOWED",
					"구독 시작, 상위 요금제 변경, 결제 수단 변경만 할 수 있어요.");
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
		// 기간이 끝난 구독도 정기 결제가 갱신하거나 끝낼 때까지는 살아 있는 구독이다
		if (jdbc.sql("SELECT 1 FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?)").param(actor.toString())
			.query(Integer.class).optional().isPresent()) {
			throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_EXISTS);
		}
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
		return started(key, checkout, status);
	}

	// 카드 등록과 확인은 구독 시작과 같다. 새 빌링키를 받은 뒤에만 바꾸고 재시도 중이면 새 카드로 한 번 결제한다
	private Reply cardChange(UUID actor, IdempotencyStore.Key key) {
		if (jdbc.sql("SELECT 1 FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?) FOR UPDATE").param(actor.toString())
			.query(Integer.class).optional().isEmpty()) {
			throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE);
		}
		// 환불 중인 구독은 곧 끝나므로 카드를 바꾸지 않는다
		if (billing.current(actor).refunding()) {
			throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE);
		}
		Instant now = clock.instant();
		Optional<Row> open = rows("WHERE c.open_user_id = UUID_TO_BIN(?) FOR UPDATE", actor.toString()).stream().findFirst();
		Row checkout = null;
		if (open.isPresent()) {
			Row row = open.get();
			if (row.status().equals("processing")) {
				throw new ApiException(ErrorCode.BILLING_CHECKOUT_IN_PROGRESS);
			}
			if (row.kind().equals("card_change") && row.expiresAt().isAfter(now)) {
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
			// 금액은 재시도 중인 구독을 바로 결제할 때 정한다
			jdbc.sql("""
					INSERT INTO checkout_sessions (id, user_id, customer_id, kind, plan_key, plan_version, amount_minor, currency,
					                               order_id, order_name, terms_version, terms_accepted_at, status, expires_at)
					SELECT UUID_TO_BIN(:id), user_id, customer_id, 'card_change', plan_key, plan_version, 0, 'KRW', :orderId,
					       CONCAT('TeampleSpace ', plan_key, ' 요금제 1개월'), terms_version, :now, 'pending', :expires
					FROM subscriptions WHERE live_user_id = UUID_TO_BIN(:user)
					""")
				.param("id", id.toString())
				.param("orderId", "k" + id.toString().replace("-", ""))
				.param("now", utc(now))
				.param("expires", utc(now.plus(PENDING_TTL)))
				.param("user", actor.toString())
				.update();
			checkout = row(actor, id);
			status = 201;
		}
		return started(key, checkout, status);
	}

	private Reply started(IdempotencyStore.Key key, Row checkout, int status) {
		BillingProperties properties = billing.properties();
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

	// 저장한 빌링키로 남은 기간의 차액을 결제한다. 금액은 서버가 다시 계산하고 견적과 다르면 받지 않는다
	private Reply upgrade(UUID actor, IdempotencyStore.Key key, JsonNode body) {
		if (!billing.properties().planVersion().equals(text(body, "planVersion"))) {
			throw new ApiException(ErrorCode.VERSION_CONFLICT);
		}
		String planKey = text(body, "planKey");
		SubscriptionService.Quote quote = subscriptions.quote(actor, planKey, true);
		JsonNode expected = body.get("expectedAmountMinor");
		if (expected == null || !expected.isIntegralNumber()) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "expectedAmountMinor", "INVALID", "견적을 다시 받아 주세요.");
		}
		if (expected.asLong() != quote.amountDueMinor()) {
			throw new ApiException(ErrorCode.VERSION_CONFLICT);
		}
		if (!jdbc.sql("SELECT billing_key_hash IS NOT NULL FROM billing_customers WHERE user_id = UUID_TO_BIN(?) AND provider = 'toss'")
			.param(actor.toString()).query(Boolean.class).optional().orElse(false)) {
			throw new ApiException(ErrorCode.BILLING_PAYMENT_METHOD_REQUIRED);
		}
		Optional<Row> open = rows("WHERE c.open_user_id = UUID_TO_BIN(?) FOR UPDATE", actor.toString()).stream().findFirst();
		if (open.isPresent()) {
			if (open.get().status().equals("processing")) {
				throw new ApiException(ErrorCode.BILLING_CHECKOUT_IN_PROGRESS);
			}
			jdbc.sql("UPDATE checkout_sessions SET status = 'expired' WHERE id = UUID_TO_BIN(?)").param(open.get().id().toString()).update();
		}
		auth.rateLimit("checkout:" + actor, HOURLY_STARTS, 3600);
		Instant now = clock.instant();
		UUID id = UUID.randomUUID();
		// 카드 등록 없이 바로 승인 단계로 넣는다. 약관은 구독할 때 동의한 버전을 그대로 둔다
		jdbc.sql("""
				INSERT INTO checkout_sessions (id, user_id, customer_id, kind, plan_key, plan_version, amount_minor, currency,
				                               order_id, order_name, terms_version, terms_accepted_at, status, step, next_attempt_at,
				                               expires_at)
				SELECT UUID_TO_BIN(:id), user_id, customer_id, 'upgrade', :plan, :planVersion, :amount, 'KRW', :orderId, :orderName,
				       terms_version, :now, 'processing', 'approve', :now, :expires
				FROM subscriptions WHERE live_user_id = UUID_TO_BIN(:user)
				""")
			.param("id", id.toString())
			.param("plan", planKey)
			.param("planVersion", quote.planVersion())
			.param("amount", quote.amountDueMinor())
			.param("orderId", "u" + id.toString().replace("-", ""))
			.param("orderName", "TeampleSpace " + planKey + " 요금제 변경 차액")
			.param("now", utc(now))
			.param("expires", utc(now.plus(PENDING_TTL)))
			.param("user", actor.toString())
			.update();
		Reply reply = status(actor, row(actor, id), 202);
		idempotency.complete(key, true, 202, json.writeValueAsString(reply.body()), id);
		return reply;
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
			return status(actor, row, 200);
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
		return status(actor, row(actor, checkoutId), 202);
	}

	@Transactional(readOnly = true)
	public Reply get(UUID actor, UUID checkoutId) {
		billing.requireEnabled();
		return status(actor, row(actor, checkoutId), 200);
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
					if (claim.get().step().equals("issue")) {
						issue(claim.get());
					}
					else {
						approve(claim.get());
					}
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
				SELECT BIN_TO_UUID(c.id), BIN_TO_UUID(c.user_id), BIN_TO_UUID(c.customer_id), b.customer_key, c.step,
				       c.auth_key_ciphertext, c.auth_key_iv, c.attempts, c.order_id, c.amount_minor, c.order_name,
				       b.billing_key_ciphertext, b.billing_key_iv, c.kind, c.plan_key, c.plan_version
				FROM checkout_sessions c JOIN billing_customers b ON b.id = c.customer_id
				WHERE c.status = 'processing' AND c.next_attempt_at <= :now
				  AND (c.lease_expires_at IS NULL OR c.lease_expires_at < :now)
				ORDER BY c.next_attempt_at LIMIT 1 FOR UPDATE OF c SKIP LOCKED
				""")
			.param("now", now)
			.query((rs, n) -> new Claim(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
					UUID.fromString(rs.getString(3)), rs.getString(4), rs.getString(5), rs.getBytes(6), rs.getBytes(7),
					rs.getInt(8) + 1, uuidBytes(), rs.getString(9), rs.getLong(10), rs.getString(11), rs.getBytes(12),
					rs.getBytes(13), rs.getString(14), rs.getString(15), rs.getString(16)))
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
		// 결제 시작과 같은 순서로 사용자 다음 결제를 잠근다
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(claim.user().toString())
			.query(Integer.class).optional();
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
			if (claim.kind().equals("card_change")) {
				// 이전 빌링키는 새 빌링키로 바꾼 뒤 작업기가 토스에서 지운다. 읽지 못하면 카드 변경은 그대로 하고 남긴다
				jdbc.sql("""
						SELECT billing_key_ciphertext, billing_key_iv FROM billing_customers
						WHERE id = UUID_TO_BIN(?) AND billing_key_hash IS NOT NULL AND billing_key_hash <> ?
						""")
					.params(claim.customerId().toString(), sha256(issued.billingKey()))
					.query((rs, n) -> new byte[][] { rs.getBytes(1), rs.getBytes(2) })
					.optional()
					.ifPresent(old -> {
						String key;
						try {
							key = cipher().open(old[0], old[1], aad(claim.customerId()));
						}
						catch (RuntimeException ex) {
							log.error("이전 빌링키를 읽지 못해 지우지 않습니다 checkout={}", claim.id());
							return;
						}
						deletions.enqueue(claim.user(), key);
					});
			}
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
			if (claim.kind().equals("card_change")) {
				changed(claim, now);
				return;
			}
			// 승인 단계는 시도 횟수를 새로 센다
			jdbc.sql("""
					UPDATE checkout_sessions SET step = 'approve', auth_key_ciphertext = NULL, auth_key_iv = NULL, attempts = 0,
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

	// 재시도 중인 구독은 새 카드로 바로 한 번 결제한다. 해지를 예약했거나 기간이 지났거나 정기 결제가 처리 중이면 정기 결제에 맡긴다
	private void changed(Claim claim, Instant now) {
		Optional<Long> amount = jdbc.sql("""
				SELECT s.amount_minor FROM subscriptions s
				WHERE s.live_user_id = UUID_TO_BIN(:user) AND s.status = 'past_due' AND NOT s.cancel_at_period_end
				  AND s.current_period_end > :now
				  AND NOT EXISTS (SELECT 1 FROM billing_transactions t WHERE t.subscription_id = s.id AND t.kind = 'charge'
				                  AND t.state = 'pending')
				FOR UPDATE
				""")
			.param("user", claim.user().toString())
			.param("now", utc(now))
			.query(Long.class)
			.optional();
		if (amount.isPresent()) {
			jdbc.sql("""
					UPDATE checkout_sessions SET step = 'approve', amount_minor = :amount, auth_key_ciphertext = NULL,
					       auth_key_iv = NULL, attempts = 0, lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :now
					WHERE id = UUID_TO_BIN(:id)
					""").param("amount", amount.get()).param("now", utc(now)).param("id", claim.id().toString()).update();
			log.info("결제 수단을 바꾸고 밀린 결제를 시도합니다 checkout={}", claim.id());
			return;
		}
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'succeeded', auth_key_ciphertext = NULL, auth_key_iv = NULL, lease_token = NULL,
				       lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(?)
				""").param(claim.id().toString()).update();
		log.info("결제 수단을 바꿨습니다 checkout={}", claim.id());
	}

	// 같은 결제는 고정한 주문 번호와 같은 멱등 키로 불러 두 번 승인되지 않는다
	// 앞 시도의 결과를 모르면 주문 번호로 먼저 찾고 없을 때만 다시 승인을 부른다
	private void approve(Claim claim) {
		// 승인 전에 서버가 멈춰 재시도 중인 기간이 지났으면 새로 승인하지 않는다. 앞 시도가 승인됐는지만 찾는다
		if (claim.kind().equals("card_change") && !overdue(claim.user())) {
			TossClient.Result found = claim.attempts() > 1 ? toss.paymentByOrderId(claim.orderId()) : null;
			if (found instanceof TossClient.Paid paid && paid.status().equals("DONE")) {
				transaction.executeWithoutResult(status -> finishApprove(claim, paid));
			}
			else if (found instanceof TossClient.Failure failure && failure.status() != 404) {
				transaction.executeWithoutResult(
						status -> finishApprove(claim, new TossClient.Failure(failure.status(), failure.code(), true)));
			}
			else {
				transaction.executeWithoutResult(status -> skip(claim));
			}
			return;
		}
		String billingKey = null;
		try {
			billingKey = claim.billingKey() == null ? null
					: cipher().open(claim.billingKey(), claim.billingIv(), aad(claim.customerId()));
		}
		catch (RuntimeException ex) {
			log.error("빌링키를 복호화하지 못했습니다 checkout={}", claim.id());
		}
		// 마지막 시도는 기본 간격이면 마지막 승인 뒤 160초로 승인 제한 시간 65초보다 길다
		TossClient.Result result = toss.charge(billingKey, claim.customerKey(), claim.orderId(), claim.amountMinor(),
				claim.orderName(), "approve-" + claim.id(), claim.attempts() > 1, claim.attempts() >= MAX_ATTEMPTS);
		transaction.executeWithoutResult(status -> finishApprove(claim, result));
	}

	private void finishApprove(Claim claim, TossClient.Result result) {
		// 결제 시작과 같은 순서로 사용자 다음 결제를 잠근다
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(claim.user().toString())
			.query(Integer.class).optional();
		boolean held = jdbc.sql("""
				SELECT 1 FROM checkout_sessions
				WHERE id = UUID_TO_BIN(?) AND status = 'processing' AND step = 'approve' AND lease_token = ? FOR UPDATE
				""").params(claim.id().toString(), claim.token()).query(Integer.class).optional().isPresent();
		if (!held) {
			return;
		}
		Instant now = clock.instant();
		if (result instanceof TossClient.Paid paid && paid.status().equals("DONE")) {
			if (paid.totalAmount() != claim.amountMinor()) {
				log.error("승인 금액이 결제 금액과 다릅니다 checkout={}", claim.id());
			}
			if (claim.kind().equals("upgrade")) {
				upgraded(claim, paid, now);
				return;
			}
			if (claim.kind().equals("card_change")) {
				recharged(claim, paid, now);
				return;
			}
			// 기간은 승인을 확인한 시각부터 한국 시간으로 한 달이다. 다음 달에 같은 날이 없으면 그 달 말일에 끝난다
			ZonedDateTime start = now.atZone(PERIOD_ZONE);
			UUID subscription = UUID.randomUUID();
			jdbc.sql("""
					INSERT INTO subscriptions (id, user_id, customer_id, checkout_session_id, plan_key, plan_version, amount_minor,
					                           currency, terms_version, status, current_period_start, current_period_end,
					                           billing_anchor, next_charge_at)
					SELECT UUID_TO_BIN(:subscription), user_id, customer_id, id, plan_key, plan_version, amount_minor, currency,
					       terms_version, 'active', :start, :end, :start, :end
					FROM checkout_sessions WHERE id = UUID_TO_BIN(:id)
					""")
				.param("subscription", subscription.toString())
				.param("start", utc(start.toInstant()))
				.param("end", utc(start.plusMonths(1).toInstant()))
				.param("id", claim.id().toString())
				.update();
			record(claim, subscription, "done", paid, paid.totalAmount(), null, null, now);
			jdbc.sql("""
					UPDATE checkout_sessions SET status = 'succeeded', lease_token = NULL, lease_expires_at = NULL
					WHERE id = UUID_TO_BIN(?)
					""").param(claim.id().toString()).update();
			log.info("구독을 시작했습니다 checkout={}", claim.id());
			return;
		}
		TossClient.Failure failure = result instanceof TossClient.Failure found ? found
				: new TossClient.Failure(200, ((TossClient.Paid) result).status(), false);
		// 주문 번호가 이미 쓰였다는 응답은 앞 승인이 있었다는 뜻이라 조회로 확인한다
		if (failure.unknown() || "DUPLICATED_ORDER_ID".equals(failure.code())) {
			Duration delay = retryDelay.multipliedBy(1L << Math.min(claim.attempts() - 1, 10));
			delay = delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay;
			jdbc.sql("""
					UPDATE checkout_sessions SET lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :next
					WHERE id = UUID_TO_BIN(:id)
					""").param("next", utc(now.plus(delay))).param("id", claim.id().toString()).update();
			if (claim.attempts() >= MAX_ATTEMPTS) {
				log.error("결제 승인 결과를 계속 확인하지 못했습니다 checkout={} status={} code={}", claim.id(), failure.status(),
						failure.code());
			}
			else {
				log.warn("결제 승인 결과를 알 수 없어 다시 확인합니다 checkout={} status={} code={}", claim.id(), failure.status(),
						failure.code());
			}
			return;
		}
		String code = failureCode(failure);
		boolean changed = claim.kind().equals("card_change");
		// 결제 수단 변경은 카드가 이미 바뀌었다. 밀린 결제가 거절돼도 재시도 일정과 횟수는 그대로 두고 결과만 남긴다
		record(claim, changed ? live(claim.user()).orElse(null) : null, "failed", null, claim.amountMinor(), code, failure.code(), now);
		jdbc.sql("""
				UPDATE checkout_sessions SET status = :status, failure_code = :code, provider_failure_code = :provider,
				       lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("status", changed ? "succeeded" : "failed")
			.param("code", code)
			.param("provider", clip(failure.code(), 64))
			.param("id", claim.id().toString())
			.update();
		if (changed) {
			// 승인하는 동안 해지를 예약했으면 정기 결제 작업기가 바로 끝내게 한다
			jdbc.sql("""
					UPDATE subscriptions SET next_charge_at = ?
					WHERE live_user_id = UUID_TO_BIN(?) AND status = 'past_due' AND cancel_at_period_end
					""").params(utc(now), claim.user().toString()).update();
		}
		log.warn("결제가 승인되지 않았습니다 checkout={} status={} code={}", claim.id(), failure.status(), failure.code());
	}

	// 재시도 중인 기간이 아직 남아 새 카드로 받을 수 있는지 본다
	private boolean overdue(UUID user) {
		return jdbc.sql("SELECT 1 FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?) AND status = 'past_due' AND current_period_end > ?")
			.params(user.toString(), utc(clock.instant())).query(Integer.class).optional().isPresent();
	}

	// 새 카드로 결제하지 않고 카드 변경만 끝낸다. 지금이 든 기간은 정기 결제가 맡는다
	private void skip(Claim claim) {
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(claim.user().toString())
			.query(Integer.class).optional();
		int updated = jdbc.sql("""
				UPDATE checkout_sessions SET status = 'succeeded', amount_minor = 0, lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(?) AND status = 'processing' AND step = 'approve' AND lease_token = ?
				""").params(claim.id().toString(), claim.token()).update();
		if (updated > 0) {
			log.warn("기간이 지나 새 카드로 밀린 결제를 하지 않습니다 checkout={}", claim.id());
		}
	}

	// 새 카드로 밀린 결제가 승인되면 결제일은 그대로 두고 active로 돌린다
	private void recharged(Claim claim, TossClient.Paid paid, Instant now) {
		Optional<UUID> subscription = live(claim.user());
		subscription.ifPresent(id -> jdbc.sql("""
				UPDATE subscriptions SET status = 'active', retry_count = 0, next_charge_at = current_period_end
				WHERE id = UUID_TO_BIN(?) AND status = 'past_due'
				""").param(id.toString()).update());
		if (subscription.isEmpty()) {
			log.error("밀린 결제가 승인됐지만 살아 있는 구독이 없습니다 checkout={}", claim.id());
		}
		record(claim, subscription.orElse(null), "done", paid, paid.totalAmount(), null, null, now);
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'succeeded', lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(?)
				""").param(claim.id().toString()).update();
		log.info("새 카드로 밀린 결제를 승인했습니다 checkout={}", claim.id());
	}

	private Optional<UUID> live(UUID user) {
		return jdbc.sql("SELECT BIN_TO_UUID(id) FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?) FOR UPDATE")
			.param(user.toString()).query(String.class).optional().map(UUID::fromString);
	}

	// 차액 결제가 확인된 뒤에만 요금제를 올린다. 결제일과 기간은 그대로이고 다음 결제부터 새 요금제 금액이다
	private void upgraded(Claim claim, TossClient.Paid paid, Instant now) {
		Optional<String> subscription = jdbc.sql("SELECT BIN_TO_UUID(id) FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?) FOR UPDATE")
			.param(claim.user().toString()).query(String.class).optional();
		if (subscription.isPresent()) {
			jdbc.sql("""
					UPDATE subscriptions SET plan_key = :plan, plan_version = :version, amount_minor = :amount, pending_plan_key = NULL,
					       pending_plan_version = NULL, pending_amount_minor = NULL
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("plan", claim.planKey())
				.param("version", claim.planVersion())
				.param("amount", billing.properties().plans().get(claim.planKey()).amountMinor())
				.param("id", subscription.get())
				.update();
			log.info("요금제를 올렸습니다 checkout={}", claim.id());
		}
		else {
			log.error("차액이 승인됐지만 살아 있는 구독이 없습니다 checkout={}", claim.id());
		}
		record(claim, subscription.map(UUID::fromString).orElse(null), "done", paid, paid.totalAmount(), null, null, now);
		jdbc.sql("""
				UPDATE checkout_sessions SET status = 'succeeded', lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(?)
				""").param(claim.id().toString()).update();
	}

	static String failureCode(TossClient.Failure failure) {
		return failure.status() == 0 || failure.status() == 401 || failure.status() >= 500 || failure.code() == null
				|| PROVIDER.contains(failure.code()) || failure.code().equals("BILLING_KEY_UNREADABLE") ? "BILLING_PROVIDER_UNAVAILABLE"
				: DECLINED.contains(failure.code()) ? "BILLING_CARD_DECLINED" : "BILLING_PAYMENT_FAILED";
	}

	// 결제 기록은 주문마다 하나이고 지우지 않는다. 승인되지 않은 결제는 paid가 null이다
	private void record(Claim claim, UUID subscription, String state, TossClient.Paid paid, long amount, String code,
			String providerCode, Instant now) {
		jdbc.sql("""
				INSERT INTO billing_transactions (id, user_id, subscription_id, checkout_session_id, provider, order_id, payment_key,
				                                  kind, state, amount_minor, currency, approved_at, failure_code,
				                                  provider_failure_code, occurred_at, order_name, receipt_url, test_mode)
				VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:user), UUID_TO_BIN(:subscription), UUID_TO_BIN(:checkout), 'toss', :orderId,
				        :paymentKey, 'charge', :state, :amount, 'KRW', :approvedAt, :code, :provider, :now, :orderName, :receipt,
				        :testMode)
				""")
			.param("id", UUID.randomUUID().toString())
			.param("user", claim.user().toString())
			.param("subscription", subscription == null ? null : subscription.toString())
			.param("checkout", claim.id().toString())
			.param("orderId", claim.orderId())
			.param("paymentKey", paid == null ? null : clip(paid.paymentKey(), 200))
			.param("state", state)
			.param("amount", amount)
			.param("approvedAt", state.equals("done") ? utc(now) : null)
			.param("code", code)
			.param("provider", clip(providerCode, 64))
			.param("now", utc(now))
			.param("orderName", claim.orderName())
			.param("receipt", paid == null ? null : paid.receiptUrl())
			.param("testMode", billing.testMode())
			.update();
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

	private Reply status(UUID actor, Row row, int status) {
		Map<String, Object> result = new LinkedHashMap<>();
		result.put("checkout", view(row));
		result.put("subscription", row.status().equals("succeeded") ? billing.subscription(actor) : null);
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

	static byte[] aad(UUID id) {
		return id.toString().getBytes(StandardCharsets.UTF_8);
	}

	static byte[] uuidBytes() {
		byte[] token = new byte[16];
		RANDOM.nextBytes(token);
		return token;
	}

	static byte[] sha256(String value) {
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

	static String clip(String value, int max) {
		return value == null || value.length() <= max ? value : value.substring(0, max);
	}

	static LocalDateTime utc(Instant instant) {
		return LocalDateTime.ofInstant(instant, ZoneOffset.UTC);
	}
}
