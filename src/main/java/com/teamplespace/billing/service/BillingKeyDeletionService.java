package com.teamplespace.billing.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Optional;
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
import org.springframework.transaction.support.TransactionTemplate;

import com.teamplespace.billing.infra.TossClient;

// 결제 수단을 바꾼 뒤 이전 빌링키를 토스에서 지운다. 결과를 모르면 다시 시도하고 끝나면 저장한 빌링키를 비운다
@Service
public class BillingKeyDeletionService {

	private record Deletion(UUID id, byte[] billingKey, byte[] billingIv, int attempts, byte[] token) {
	}

	private static final Logger log = LoggerFactory.getLogger(BillingKeyDeletionService.class);

	private static final Duration LEASE = Duration.ofMinutes(3);

	private static final Duration MAX_RETRY_DELAY = Duration.ofHours(1);

	private final JdbcClient jdbc;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	// 토스 호출은 최대 65초라 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public BillingKeyDeletionService(JdbcClient jdbc, Clock clock, BillingService billing, TossClient toss,
			TransactionTemplate transaction, @Value("${teamplespace.billing.retry-delay:10s}") Duration retryDelay) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.billing = billing;
		this.toss = toss;
		this.transaction = transaction;
		this.retryDelay = retryDelay;
	}

	// 빌링키를 토스에서 지우도록 맡긴다. 부른 쪽의 트랜잭션에 같이 저장된다
	public void enqueue(UUID user, String billingKey) {
		UUID id = UUID.randomUUID();
		BillingCipher.Sealed sealed = new BillingCipher(billing.encryptionKey()).seal(billingKey, CheckoutService.aad(id));
		jdbc.sql("""
				INSERT INTO billing_key_deletions (id, user_id, billing_key_ciphertext, billing_key_iv, billing_key_hash, state,
				                                   next_attempt_at)
				VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:user), :ciphertext, :iv, :hash, 'pending', :now)
				""")
			.param("id", id.toString())
			.param("user", user.toString())
			.param("ciphertext", sealed.ciphertext())
			.param("iv", sealed.iv())
			.param("hash", CheckoutService.sha256(billingKey))
			.param("now", utc(clock.instant()))
			.update();
	}

	// 탈퇴하는 사용자의 저장한 빌링키를 토스에서 지우도록 맡기고 결제 고객 기록의 빌링키와 카드 표시 정보를 비운다
	// 부른 쪽의 트랜잭션에 같이 저장된다. 결제가 꺼져 있거나 빌링키를 읽지 못해도 탈퇴는 막지 않고 저장 값은 비운다
	public void forget(UUID user) {
		record Saved(UUID customer, byte[] billingKey, byte[] billingIv) {
		}
		List<Saved> saved = jdbc.sql("""
				SELECT BIN_TO_UUID(id), billing_key_ciphertext, billing_key_iv FROM billing_customers
				WHERE user_id = UUID_TO_BIN(?) AND billing_key_hash IS NOT NULL FOR UPDATE
				""")
			.param(user.toString())
			.query((rs, n) -> new Saved(UUID.fromString(rs.getString(1)), rs.getBytes(2), rs.getBytes(3)))
			.list();
		for (Saved card : saved) {
			String billingKey = null;
			try {
				billingKey = new BillingCipher(billing.encryptionKey()).open(card.billingKey(), card.billingIv(),
						CheckoutService.aad(card.customer()));
			}
			catch (RuntimeException ex) {
				// 빌링키 값은 남기지 않는다. 고객 키가 남아 있어 운영에서 토스에서 직접 지울 수 있다
				log.error("탈퇴한 사용자의 빌링키를 읽지 못해 토스에서 지우지 않습니다 customer={}", card.customer());
			}
			if (billingKey != null) {
				enqueue(user, billingKey);
			}
			jdbc.sql("""
					UPDATE billing_customers SET billing_key_ciphertext = NULL, billing_key_iv = NULL, billing_key_version = NULL,
					       billing_key_hash = NULL, card_issuer_code = NULL, card_last4 = NULL
					WHERE id = UUID_TO_BIN(?)
					""").param(card.customer().toString()).update();
		}
	}

	@Scheduled(fixedDelayString = "${teamplespace.billing.poll-interval:1s}")
	public void poll() {
		if (!billing.enabled() || !draining.compareAndSet(false, true)) {
			return;
		}
		worker.execute(() -> {
			try {
				Optional<Deletion> deletion;
				while ((deletion = transaction.execute(status -> claim())).isPresent()) {
					delete(deletion.get());
				}
			}
			finally {
				draining.set(false);
			}
		});
	}

	@PreDestroy
	public void stop() {
		worker.shutdownNow();
	}

	private Optional<Deletion> claim() {
		LocalDateTime now = utc(clock.instant());
		Optional<Deletion> found = jdbc.sql("""
				SELECT BIN_TO_UUID(id), billing_key_ciphertext, billing_key_iv, attempts
				FROM billing_key_deletions
				WHERE state = 'pending' AND next_attempt_at <= :now AND (lease_expires_at IS NULL OR lease_expires_at < :now)
				ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
				""")
			.param("now", now)
			.query((rs, n) -> new Deletion(UUID.fromString(rs.getString(1)), rs.getBytes(2), rs.getBytes(3), rs.getInt(4) + 1,
					CheckoutService.uuidBytes()))
			.optional();
		found.ifPresent(deletion -> jdbc.sql("""
				UPDATE billing_key_deletions SET lease_token = :token, lease_expires_at = :until, attempts = attempts + 1
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("token", deletion.token())
			.param("until", utc(clock.instant().plus(LEASE)))
			.param("id", deletion.id().toString())
			.update());
		return found;
	}

	private void delete(Deletion deletion) {
		TossClient.Result result;
		try {
			String billingKey = new BillingCipher(billing.encryptionKey()).open(deletion.billingKey(), deletion.billingIv(),
					CheckoutService.aad(deletion.id()));
			result = toss.deleteBillingKey(billingKey);
		}
		catch (RuntimeException ex) {
			result = new TossClient.Failure(0, "BILLING_KEY_UNREADABLE", false);
		}
		TossClient.Result outcome = result;
		transaction.executeWithoutResult(status -> finish(deletion, outcome));
	}

	// 토스에 없는 빌링키는 이미 지워진 것이다
	private void finish(Deletion deletion, TossClient.Result result) {
		boolean held = jdbc.sql("""
				SELECT 1 FROM billing_key_deletions WHERE id = UUID_TO_BIN(?) AND state = 'pending' AND lease_token = ? FOR UPDATE
				""").params(deletion.id().toString(), deletion.token()).query(Integer.class).optional().isPresent();
		if (!held) {
			return;
		}
		TossClient.Failure failure = result instanceof TossClient.Failure found ? found : null;
		if (failure != null && failure.unknown()) {
			Duration delay = retryDelay.multipliedBy(1L << Math.min(deletion.attempts() - 1, 10));
			jdbc.sql("""
					UPDATE billing_key_deletions SET lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :next
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("next", utc(clock.instant().plus(delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay)))
				.param("id", deletion.id().toString())
				.update();
			log.warn("이전 빌링키 삭제 결과를 알 수 없어 다시 시도합니다 deletion={} status={} code={}", deletion.id(),
					failure.status(), failure.code());
			return;
		}
		boolean done = failure == null || failure.status() == 404;
		jdbc.sql("""
				UPDATE billing_key_deletions SET state = :state, failure_code = :code, billing_key_ciphertext = NULL,
				       billing_key_iv = NULL, lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("state", done ? "done" : "failed")
			.param("code", done ? null : CheckoutService.clip(failure.code(), 64))
			.param("id", deletion.id().toString())
			.update();
		if (!done) {
			log.error("이전 빌링키를 지우지 못했습니다 deletion={} status={} code={}", deletion.id(), failure.status(), failure.code());
		}
	}

	private static LocalDateTime utc(Instant instant) {
		return CheckoutService.utc(instant);
	}
}
