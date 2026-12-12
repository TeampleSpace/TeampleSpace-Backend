package com.teamplespace.billing.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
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

// 구독 환불 작업기. 환불 기록마다 고정한 멱등 키로 토스 결제를 전액 취소하고 같은 요청의 취소가 모두 확인되면 구독을 끝낸다
@Service
public class RefundService {

	private record Refund(UUID id, UUID user, UUID subscription, String orderId, String paymentKey, Instant requestedAt,
			int attempts, byte[] token) {
	}

	private static final Logger log = LoggerFactory.getLogger(RefundService.class);

	private static final Duration LEASE = Duration.ofMinutes(3);

	private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(15);

	private final JdbcClient jdbc;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	// 토스 취소는 최대 65초라 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public RefundService(JdbcClient jdbc, Clock clock, BillingService billing, TossClient toss,
			TransactionTemplate transaction, @Value("${teamplespace.billing.retry-delay:10s}") Duration retryDelay) {
		this.jdbc = jdbc;
		this.clock = clock;
		this.billing = billing;
		this.toss = toss;
		this.transaction = transaction;
		this.retryDelay = retryDelay;
	}

	@Scheduled(fixedDelayString = "${teamplespace.billing.poll-interval:1s}")
	public void poll() {
		if (!billing.enabled() || !draining.compareAndSet(false, true)) {
			return;
		}
		worker.execute(() -> {
			try {
				Optional<Refund> refund;
				while ((refund = transaction.execute(status -> claim())).isPresent()) {
					cancel(refund.get());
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

	private Optional<Refund> claim() {
		LocalDateTime now = utc(clock.instant());
		Optional<Refund> found = jdbc.sql("""
				SELECT BIN_TO_UUID(id), BIN_TO_UUID(user_id), BIN_TO_UUID(subscription_id), order_id, payment_key, occurred_at,
				       attempts
				FROM billing_transactions
				WHERE kind = 'refund' AND state = 'pending' AND next_attempt_at <= :now
				  AND (lease_expires_at IS NULL OR lease_expires_at < :now)
				ORDER BY next_attempt_at LIMIT 1 FOR UPDATE SKIP LOCKED
				""")
			.param("now", now)
			.query((rs, n) -> new Refund(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
					UUID.fromString(rs.getString(3)), rs.getString(4), rs.getString(5),
					rs.getObject(6, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getInt(7) + 1, CheckoutService.uuidBytes()))
			.optional();
		found.ifPresent(refund -> jdbc.sql("""
				UPDATE billing_transactions SET lease_token = :token, lease_expires_at = :until, attempts = attempts + 1
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("token", refund.token())
			.param("until", utc(clock.instant().plus(LEASE)))
			.param("id", refund.id().toString())
			.update());
		return found;
	}

	// 앞 시도가 있었으면 결제를 먼저 읽는다. 웹훅이나 앞 시도로 이미 취소됐으면 다시 부르지 않는다
	private void cancel(Refund refund) {
		TossClient.Result result = refund.attempts() > 1 ? toss.payment(refund.paymentKey()) : null;
		if (!canceled(result)) {
			result = toss.cancel(refund.paymentKey(), "구독 환불", "refund-" + refund.id());
			if (result instanceof TossClient.Failure failure && "ALREADY_CANCELED_PAYMENT".equals(failure.code())) {
				result = toss.payment(refund.paymentKey());
			}
		}
		TossClient.Result outcome = result;
		transaction.executeWithoutResult(status -> finish(refund, outcome));
	}

	private void finish(Refund refund, TossClient.Result result) {
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(refund.user().toString())
			.query(Integer.class).single();
		boolean held = jdbc.sql("""
				SELECT 1 FROM billing_transactions WHERE id = UUID_TO_BIN(?) AND state = 'pending' AND lease_token = ? FOR UPDATE
				""").params(refund.id().toString(), refund.token()).query(Integer.class).optional().isPresent();
		if (!held) {
			return;
		}
		Instant now = clock.instant();
		if (canceled(result)) {
			jdbc.sql("""
					UPDATE billing_transactions SET state = 'done', approved_at = :now, receipt_url = :receipt, lease_token = NULL,
					       lease_expires_at = NULL
					WHERE id = UUID_TO_BIN(:id)
					""").param("now", utc(now)).param("receipt", result instanceof TossClient.Paid paid ? paid.receiptUrl() : null)
				.param("id", refund.id().toString()).update();
			jdbc.sql("""
					UPDATE billing_transactions SET state = 'canceled'
					WHERE provider = 'toss' AND order_id = ? AND kind = 'charge' AND state IN ('done', 'partial_canceled')
					""").param(refund.orderId()).update();
			end(refund, now);
			return;
		}
		TossClient.Failure failure = result instanceof TossClient.Failure found ? found
				: new TossClient.Failure(200, ((TossClient.Paid) result).status(), true);
		if (failure.unknown()) {
			Duration delay = retryDelay.multipliedBy(1L << Math.min(refund.attempts() - 1, 10));
			jdbc.sql("""
					UPDATE billing_transactions SET lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :next
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("next", utc(now.plus(delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay)))
				.param("id", refund.id().toString())
				.update();
			log.warn("환불 결과를 알 수 없어 다시 확인합니다 refund={} status={} code={}", refund.id(), failure.status(),
					failure.code());
			return;
		}
		jdbc.sql("""
				UPDATE billing_transactions SET state = 'failed', failure_code = 'BILLING_REFUND_FAILED', provider_failure_code = :code,
				       lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""").param("code", CheckoutService.clip(failure.code(), 64)).param("id", refund.id().toString()).update();
		log.error("환불하지 못했습니다 refund={} status={} code={}", refund.id(), failure.status(), failure.code());
		end(refund, now);
	}

	// 같은 요청의 환불이 모두 끝났고 기준 결제의 환불이 확인되면 구독을 끝낸다. 차액 환불만 실패하면 기록과 오류 로그로 남는다
	// 기준 결제의 환불이 실패하면 차액이 환불됐어도 구독을 둔다
	private void end(Refund refund, Instant now) {
		boolean settled = jdbc.sql("""
				SELECT SUM(r.state = 'pending') = 0 AND SUM(r.state = 'done' AND (c.kind IS NULL OR c.kind <> 'upgrade')) > 0
				FROM billing_transactions r
				JOIN billing_transactions t ON t.provider = r.provider AND t.order_id = r.order_id AND t.kind = 'charge'
				LEFT JOIN checkout_sessions c ON c.id = t.checkout_session_id
				WHERE r.subscription_id = UUID_TO_BIN(?) AND r.kind = 'refund' AND r.occurred_at = ?
				""").params(refund.subscription().toString(), utc(refund.requestedAt())).query(Boolean.class).single();
		if (!settled) {
			return;
		}
		int ended = jdbc.sql("""
				UPDATE subscriptions SET status = 'canceled', ended_reason = 'refunded', ended_at = :now, next_charge_at = NULL,
				       pending_plan_key = NULL, pending_plan_version = NULL, pending_amount_minor = NULL
				WHERE id = UUID_TO_BIN(:id) AND status IN ('active', 'past_due')
				""").param("now", utc(now)).param("id", refund.subscription().toString()).update();
		log.info("환불로 구독을 끝냈습니다 subscription={} ended={}", refund.subscription(), ended);
	}

	private static boolean canceled(TossClient.Result result) {
		return result instanceof TossClient.Paid paid && paid.status().equals("CANCELED");
	}

	private static LocalDateTime utc(Instant instant) {
		return CheckoutService.utc(instant);
	}
}
