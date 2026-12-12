package com.teamplespace.billing.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.Base64;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import jakarta.annotation.PreDestroy;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;

import com.teamplespace.billing.infra.TossClient;
import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 토스페이먼츠 웹훅. 서명을 확인해 기록만 하고 반영은 작업기에서 한다. 결제 성공은 웹훅으로 정하지 않는다
// ponytail: 처리한 웹훅 기록을 지우지 않는다. 쌓인 양이 문제가 되면 오래된 기록을 지우는 작업을 둔다
@Service
public class BillingWebhookService {

	private record Event(UUID id, String type, String paymentKey, byte[] billingKeyHash, int attempts) {
	}

	private static final Logger log = LoggerFactory.getLogger(BillingWebhookService.class);

	public static final int MAX_BODY = 64 * 1024;

	// 발송 시각이 이보다 멀면 다시 보낸 요청으로 보고 받지 않는다
	private static final Duration SKEW = Duration.ofMinutes(5);

	private static final Duration LEASE = Duration.ofMinutes(3);

	private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);

	// 기본 간격이면 마지막 시도까지 1시간 넘게 걸린다. 빌링키 발급과 승인 재시도가 끝나는 시간보다 길다
	private static final int MAX_ATTEMPTS = 10;

	// 결제 기록은 이 순서로만 바뀐다
	private static final List<String> STATES = List.of("done", "partial_canceled", "canceled");

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	private final String securityKey;

	// 토스 조회는 최대 65초라 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public BillingWebhookService(JdbcClient jdbc, ObjectMapper json, Clock clock, BillingService billing, TossClient toss,
			TransactionTemplate transaction, @Value("${teamplespace.billing.retry-delay:10s}") Duration retryDelay,
			@Value("${teamplespace.billing.toss.security-key:}") String securityKey) {
		this.jdbc = jdbc;
		this.json = json;
		this.clock = clock;
		this.billing = billing;
		this.toss = toss;
		this.transaction = transaction;
		this.retryDelay = retryDelay;
		this.securityKey = securityKey == null ? "" : securityKey;
	}

	// 같은 이벤트는 한 번만 기록한다. eventId가 없으면 본문으로 가린다
	public void receive(String signature, String time, byte[] body) {
		billing.requireEnabled();
		if (securityKey.isBlank()) {
			throw new ApiException(ErrorCode.SERVICE_UNAVAILABLE);
		}
		if (!fresh(time) || !signed(signature, time, body)) {
			throw new ApiException(ErrorCode.UNAUTHENTICATED);
		}
		JsonNode event;
		try {
			event = json.readTree(body);
		}
		catch (RuntimeException ex) {
			throw new ApiException(ErrorCode.BAD_REQUEST);
		}
		String type = text(event.path("eventType"));
		if (type == null) {
			throw new ApiException(ErrorCode.BAD_REQUEST);
		}
		String paymentKey = type.equals("PAYMENT_STATUS_CHANGED") ? text(event.path("data").path("paymentKey")) : null;
		String billingKey = type.equals("BILLING_DELETED") ? text(event.path("data").path("billingKey")) : null;
		if ((paymentKey == null || paymentKey.length() > 200) && billingKey == null) {
			return;
		}
		String eventId = text(event.path("eventId"));
		Instant now = clock.instant();
		jdbc.sql("""
				INSERT INTO billing_webhook_inbox (id, provider, event_key, event_type, payment_key, billing_key_hash, state,
				                                   next_attempt_at, received_at)
				VALUES (UUID_TO_BIN(:id), 'toss', :key, :type, :payment, :billing, 'received', :now, :now)
				ON DUPLICATE KEY UPDATE id = id
				""")
			.param("id", UUID.randomUUID().toString())
			.param("key", CheckoutService.sha256(eventId != null ? "id:" + eventId
					: "body:" + new String(body, StandardCharsets.UTF_8)))
			.param("type", type)
			.param("payment", billingKey == null ? paymentKey : null)
			.param("billing", billingKey == null ? null : CheckoutService.sha256(billingKey))
			.param("now", CheckoutService.utc(now))
			.update();
		poll();
	}

	@Scheduled(fixedDelayString = "${teamplespace.billing.poll-interval:1s}")
	public void poll() {
		if (!billing.enabled() || !draining.compareAndSet(false, true)) {
			return;
		}
		worker.execute(() -> {
			try {
				Optional<Event> event;
				while ((event = transaction.execute(status -> claim())).isPresent()) {
					handle(event.get());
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

	private Optional<Event> claim() {
		Instant now = clock.instant();
		Optional<Event> found = jdbc.sql("""
				SELECT BIN_TO_UUID(id), event_type, payment_key, billing_key_hash, attempts FROM billing_webhook_inbox
				WHERE state = 'received' AND next_attempt_at <= ?
				ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
				""")
			.param(CheckoutService.utc(now))
			.query((rs, n) -> new Event(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getString(3), rs.getBytes(4),
					rs.getInt(5) + 1))
			.optional();
		// 처리하다 멈추면 임대 시간 뒤에 다시 잡는다. 반영은 몇 번 되풀이해도 결과가 같다
		found.ifPresent(event -> jdbc.sql("""
				UPDATE billing_webhook_inbox SET attempts = attempts + 1, next_attempt_at = ? WHERE id = UUID_TO_BIN(?)
				""").params(CheckoutService.utc(now.plus(LEASE)), event.id().toString()).update());
		return found;
	}

	private void handle(Event event) {
		if (event.billingKeyHash() != null) {
			// 빌링키가 지워지면 그 카드로 다시 결제할 수 없으니 결제 수단을 비운다
			transaction.executeWithoutResult(status -> {
				int cleared = jdbc.sql("""
						UPDATE billing_customers SET billing_key_ciphertext = NULL, billing_key_iv = NULL, billing_key_version = NULL,
						       billing_key_hash = NULL, card_issuer_code = NULL, card_last4 = NULL
						WHERE billing_key_hash = ?
						""").param(event.billingKeyHash()).update();
				// 발급 응답을 저장하기 전에 삭제가 먼저 올 수 있어 없으면 한동안 다시 찾는다. 결제 수단 변경으로 지운 이전 빌링키는 끝난 것이다
				boolean replaced = cleared == 0 && jdbc.sql("SELECT 1 FROM billing_key_deletions WHERE billing_key_hash = ? LIMIT 1")
					.param(event.billingKeyHash()).query(Integer.class).optional().isPresent();
				if (cleared > 0 || replaced) {
					finish(event, "processed", null);
				}
				else if (event.attempts() < MAX_ATTEMPTS) {
					retry(event, "BILLING_KEY_NOT_FOUND");
				}
				else {
					finish(event, "ignored", "BILLING_KEY_NOT_FOUND");
				}
			});
			return;
		}
		boolean ours = jdbc.sql("SELECT 1 FROM billing_transactions WHERE provider = 'toss' AND payment_key = ? LIMIT 1")
			.param(event.paymentKey()).query(Integer.class).optional().isPresent();
		if (!ours) {
			// 승인 응답을 저장하기 전에 올 수 있어 한동안 다시 찾는다. 그동안 토스는 부르지 않는다
			transaction.executeWithoutResult(status -> {
				if (event.attempts() < MAX_ATTEMPTS) {
					retry(event, "TRANSACTION_NOT_FOUND");
				}
				else {
					finish(event, "ignored", "TRANSACTION_NOT_FOUND");
				}
			});
			return;
		}
		// 웹훅 본문 대신 토스에서 지금 상태를 읽는다. 순서가 바뀌어 와도 마지막 상태로 맞춰진다
		TossClient.Result result = toss.payment(event.paymentKey());
		transaction.executeWithoutResult(status -> {
			if (result instanceof TossClient.Paid paid) {
				int rank = STATES.indexOf(paid.status().toLowerCase(Locale.ROOT));
				if (rank > 0) {
					jdbc.sql("""
							UPDATE billing_transactions SET state = :state
							WHERE provider = 'toss' AND payment_key = :key AND kind = 'charge' AND state IN (:earlier)
							""")
						.param("state", STATES.get(rank))
						.param("key", event.paymentKey())
						.param("earlier", STATES.subList(0, rank))
						.update();
				}
				finish(event, "processed", null);
			}
			else if (result instanceof TossClient.Failure failure && failure.unknown() && event.attempts() < MAX_ATTEMPTS) {
				retry(event, code(failure));
			}
			else {
				TossClient.Failure failure = (TossClient.Failure) result;
				finish(event, failure.status() == 404 ? "ignored" : "failed", code(failure));
				if (failure.status() != 404) {
					log.error("결제 상태 변경 웹훅을 반영하지 못했습니다 event={} status={} code={}", event.id(), failure.status(),
							failure.code());
				}
			}
		});
	}

	private void retry(Event event, String code) {
		Duration delay = retryDelay.multipliedBy(1L << Math.min(event.attempts() - 1, 10));
		jdbc.sql("UPDATE billing_webhook_inbox SET next_attempt_at = ?, error_code = ? WHERE id = UUID_TO_BIN(?)")
			.params(CheckoutService.utc(clock.instant().plus(delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay)), code,
					event.id().toString())
			.update();
	}

	private void finish(Event event, String state, String code) {
		jdbc.sql("""
				UPDATE billing_webhook_inbox SET state = ?, error_code = ?, processed_at = ? WHERE id = UUID_TO_BIN(?)
				""").params(state, code, CheckoutService.utc(clock.instant()), event.id().toString()).update();
	}

	private boolean fresh(String time) {
		try {
			Instant sent = OffsetDateTime.parse(time).toInstant();
			return Duration.between(sent, clock.instant()).abs().compareTo(SKEW) <= 0;
		}
		catch (DateTimeParseException | NullPointerException ex) {
			return false;
		}
	}

	// 서명 헤더에는 v1: 서명이 여러 개 올 수 있고 하나만 맞으면 된다
	private boolean signed(String header, String time, byte[] body) {
		if (header == null) {
			return false;
		}
		byte[] suffix = (":" + time).getBytes(StandardCharsets.UTF_8);
		byte[] message = new byte[body.length + suffix.length];
		System.arraycopy(body, 0, message, 0, body.length);
		System.arraycopy(suffix, 0, message, body.length, suffix.length);
		List<byte[]> expected = new ArrayList<>();
		expected.add(hmac(securityKey.getBytes(StandardCharsets.UTF_8), message));
		// 문서가 키를 문자열로 쓰는지 hex로 풀어 쓰는지 밝히지 않아 둘 다 받는다
		if (securityKey.matches("[0-9a-fA-F]{64}")) {
			expected.add(hmac(HexFormat.of().parseHex(securityKey), message));
		}
		for (String part : header.split(",")) {
			String value = part.trim();
			if (!value.startsWith("v1:")) {
				continue;
			}
			byte[] given;
			try {
				given = Base64.getDecoder().decode(value.substring(3));
			}
			catch (IllegalArgumentException ex) {
				continue;
			}
			for (byte[] candidate : expected) {
				if (MessageDigest.isEqual(candidate, given)) {
					return true;
				}
			}
		}
		return false;
	}

	private static byte[] hmac(byte[] key, byte[] message) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(key, "HmacSHA256"));
			return mac.doFinal(message);
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException(ex);
		}
	}

	private static String code(TossClient.Failure failure) {
		String code = failure.code() == null ? "HTTP_" + failure.status() : failure.code();
		return code.length() <= 64 ? code : code.substring(0, 64);
	}

	private static String text(JsonNode node) {
		return node != null && node.isString() ? node.asString() : null;
	}
}
