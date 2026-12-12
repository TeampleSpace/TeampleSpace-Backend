package com.teamplespace.billing.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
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

// 구독 정기 결제. 결제일이 된 구독마다 이번 시도의 결제 기록을 먼저 만들고 고정한 주문 번호와 멱등 키로 한 번만 승인한다
// 실패하면 past_due로 두고 RETRY_INTERVAL마다 MAX_RETRIES번 다시 시도한 뒤 모두 실패하면 구독을 끝낸다
@Service
public class RenewalService {

	private record Due(UUID id, String status, boolean cancel, Instant anchor, int index, int retries, UUID user,
			long amountMinor, Long pendingAmountMinor) {
	}

	private record Charge(UUID id, UUID subscription, UUID customerId, String customerKey, byte[] billingKey,
			byte[] billingIv, String orderId, long amountMinor, String planKey, int attempts, byte[] token, Instant periodEnd) {
	}

	private static final Logger log = LoggerFactory.getLogger(RenewalService.class);

	public static final int MAX_RETRIES = 3;

	public static final Duration RETRY_INTERVAL = Duration.ofDays(3);

	private static final Duration LEASE = Duration.ofMinutes(3);

	// 결과를 모르는 승인을 확인하는 횟수. 결제 시작과 같다
	private static final int MAX_ATTEMPTS = 6;

	private static final Duration MAX_RETRY_DELAY = Duration.ofMinutes(15);

	private static final ZoneId PERIOD_ZONE = ZoneId.of("Asia/Seoul");

	private final JdbcClient jdbc;

	private final Clock clock;

	private final BillingService billing;

	private final TossClient toss;

	private final TransactionTemplate transaction;

	private final Duration retryDelay;

	// 토스 승인은 최대 65초라 전용 스레드에서 한다
	private final ExecutorService worker = Executors.newSingleThreadExecutor();

	private final AtomicBoolean draining = new AtomicBoolean();

	public RenewalService(JdbcClient jdbc, Clock clock, BillingService billing, TossClient toss,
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
				while (Boolean.TRUE.equals(transaction.execute(status -> schedule()))) {
					// 결제일이 된 구독이 없을 때까지 결제 기록을 만든다
				}
				Optional<Charge> charge;
				while ((charge = transaction.execute(status -> claim())).isPresent()) {
					charge(charge.get());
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

	// 결제일이 된 구독 하나를 잠그고 이번 시도의 결제 기록을 만든다. 같은 시도는 주문 번호가 같아 두 번 만들 수 없다
	// 상위 변경 결제가 처리 중이면 그 결과로 정해질 요금제와 금액으로 결제하도록 끝날 때까지 기다린다. 환불 중이면 환불 결과를 기다린다
	// 결제 수단 변경이 처리 중이면 새 카드로 바로 하는 결제와 겹치지 않게 기다린다
	private boolean schedule() {
		Instant now = clock.instant();
		Optional<Due> found = jdbc.sql("""
				SELECT BIN_TO_UUID(id), status, cancel_at_period_end, billing_anchor, period_index, retry_count,
				       BIN_TO_UUID(user_id), amount_minor, pending_amount_minor
				FROM subscriptions
				WHERE status IN ('active', 'past_due') AND next_charge_at <= ?
				  AND NOT EXISTS (SELECT 1 FROM checkout_sessions c WHERE c.open_user_id = subscriptions.user_id AND c.status = 'processing'
				                  AND c.kind IN ('upgrade', 'card_change'))
				  AND NOT EXISTS (SELECT 1 FROM billing_transactions r WHERE r.subscription_id = subscriptions.id AND r.kind = 'refund'
				                  AND r.state = 'pending')
				ORDER BY next_charge_at LIMIT 1 FOR UPDATE OF subscriptions SKIP LOCKED
				""")
			.param(utc(now))
			.query((rs, n) -> new Due(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getBoolean(3),
					rs.getObject(4, LocalDateTime.class).toInstant(ZoneOffset.UTC), rs.getInt(5), rs.getInt(6),
					UUID.fromString(rs.getString(7)), rs.getLong(8), rs.getObject(9, Long.class)))
			.optional();
		if (found.isEmpty()) {
			return false;
		}
		Due due = found.get();
		if (due.cancel()) {
			// 해지를 예약한 구독은 결제하지 않고 기간 끝에 끝낸다. 재시도 중이면 결제되지 않은 새 기간이라 지금 끝낸다
			jdbc.sql("""
					UPDATE subscriptions SET status = 'canceled', ended_reason = 'canceled', ended_at = LEAST(current_period_end, ?),
					       next_charge_at = NULL
					WHERE id = UUID_TO_BIN(?)
					""").params(utc(now), due.id().toString()).update();
			log.info("해지를 예약한 구독을 끝냈습니다 subscription={}", due.id());
			return true;
		}
		int index = due.index();
		int retries = due.retries();
		String status = due.status();
		boolean apply = false;
		// 다음 기간은 처음 시작한 시각에서 센다. 서버가 오래 멈췄으면 재시도 중이던 기간도 지난 기간은 건너뛰고
		// 지금이 든 기간을 처음부터 결제한다
		if (status.equals("active") || !start(due.anchor(), index + 1).isAfter(now)) {
			index++;
			while (!start(due.anchor(), index + 1).isAfter(now)) {
				index++;
			}
			retries = 0;
			status = "active";
			// 예약한 하위 요금제는 새 기간부터 적용한다. 재시도는 같은 기간이라 그대로 둔다
			apply = due.pendingAmountMinor() != null;
		}
		// MySQL은 SET을 앞에서부터 적용하므로 예약 값을 옮긴 뒤에 비운다
		jdbc.sql("""
				UPDATE subscriptions SET status = :status, period_index = :index, retry_count = :retries,
				       current_period_start = :start, current_period_end = :end, next_charge_at = NULL,
				       plan_key = IF(:apply, pending_plan_key, plan_key), plan_version = IF(:apply, pending_plan_version, plan_version),
				       amount_minor = IF(:apply, pending_amount_minor, amount_minor),
				       pending_plan_key = IF(:apply, NULL, pending_plan_key),
				       pending_plan_version = IF(:apply, NULL, pending_plan_version),
				       pending_amount_minor = IF(:apply, NULL, pending_amount_minor)
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("apply", apply)
			.param("status", status)
			.param("index", index)
			.param("retries", retries)
			.param("start", utc(start(due.anchor(), index)))
			.param("end", utc(start(due.anchor(), index + 1)))
			.param("id", due.id().toString())
			.update();
		jdbc.sql("""
				INSERT INTO billing_transactions (id, user_id, subscription_id, provider, order_id, kind, state, amount_minor,
				                                  currency, occurred_at, next_attempt_at, order_name, test_mode)
				VALUES (UUID_TO_BIN(:id), UUID_TO_BIN(:user), UUID_TO_BIN(:subscription), 'toss', :orderId, 'charge', 'pending',
				        :amount, 'KRW', :now, :now,
				        (SELECT CONCAT('TeampleSpace ', plan_key, ' 요금제 1개월') FROM subscriptions WHERE id = UUID_TO_BIN(:subscription)),
				        :testMode)
				""")
			.param("id", UUID.randomUUID().toString())
			.param("user", due.user().toString())
			.param("subscription", due.id().toString())
			.param("orderId", "r" + due.id().toString().replace("-", "") + "-" + index + "-" + (retries + 1))
			.param("amount", apply ? due.pendingAmountMinor() : due.amountMinor())
			.param("now", utc(now))
			.param("testMode", billing.testMode())
			.update();
		return true;
	}

	private Optional<Charge> claim() {
		LocalDateTime now = utc(clock.instant());
		Optional<Charge> found = jdbc.sql("""
				SELECT BIN_TO_UUID(t.id), BIN_TO_UUID(s.id), BIN_TO_UUID(b.id), b.customer_key, b.billing_key_ciphertext,
				       b.billing_key_iv, t.order_id, t.amount_minor, s.plan_key, t.attempts, s.current_period_end
				FROM billing_transactions t
				JOIN subscriptions s ON s.id = t.subscription_id
				JOIN billing_customers b ON b.id = s.customer_id
				WHERE t.kind = 'charge' AND t.state = 'pending' AND t.next_attempt_at <= :now
				  AND (t.lease_expires_at IS NULL OR t.lease_expires_at < :now)
				ORDER BY t.next_attempt_at LIMIT 1 FOR UPDATE OF t SKIP LOCKED
				""")
			.param("now", now)
			.query((rs, n) -> new Charge(UUID.fromString(rs.getString(1)), UUID.fromString(rs.getString(2)),
					UUID.fromString(rs.getString(3)), rs.getString(4), rs.getBytes(5), rs.getBytes(6), rs.getString(7),
					rs.getLong(8), rs.getString(9), rs.getInt(10) + 1, CheckoutService.uuidBytes(),
					rs.getObject(11, LocalDateTime.class).toInstant(ZoneOffset.UTC)))
			.optional();
		found.ifPresent(charge -> jdbc.sql("""
				UPDATE billing_transactions SET lease_token = :token, lease_expires_at = :until, attempts = attempts + 1
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("token", charge.token())
			.param("until", utc(clock.instant().plus(LEASE)))
			.param("id", charge.id().toString())
			.update());
		return found;
	}

	private void charge(Charge charge) {
		if (!charge.periodEnd().isAfter(clock.instant())) {
			// 승인 전에 서버가 멈춰 기간이 지난 시도는 새로 승인하지 않는다. 앞 시도가 승인됐는지만 찾는다
			TossClient.Result found = charge.attempts() > 1 ? toss.paymentByOrderId(charge.orderId()) : null;
			if (found instanceof TossClient.Paid paid && paid.status().equals("DONE")) {
				transaction.executeWithoutResult(status -> finish(charge, paid));
			}
			else if (found instanceof TossClient.Failure failure && failure.status() != 404) {
				transaction.executeWithoutResult(
						status -> finish(charge, new TossClient.Failure(failure.status(), failure.code(), true)));
			}
			else {
				transaction.executeWithoutResult(status -> skip(charge));
			}
			return;
		}
		String billingKey = null;
		try {
			billingKey = charge.billingKey() == null ? null
					: new BillingCipher(billing.encryptionKey()).open(charge.billingKey(), charge.billingIv(),
							CheckoutService.aad(charge.customerId()));
		}
		catch (RuntimeException ex) {
			log.error("빌링키를 복호화하지 못했습니다 subscription={}", charge.subscription());
		}
		TossClient.Result result = toss.charge(billingKey, charge.customerKey(), charge.orderId(), charge.amountMinor(),
				"TeampleSpace " + charge.planKey() + " 요금제 1개월", "renew-" + charge.orderId(), charge.attempts() > 1,
				charge.attempts() >= MAX_ATTEMPTS);
		transaction.executeWithoutResult(status -> finish(charge, result));
	}

	// 승인되지 않은 지난 기간의 시도를 닫고 결제일로 돌려 지금이 든 기간을 처음 시도부터 결제하게 한다
	private void skip(Charge charge) {
		if (!held(charge)) {
			return;
		}
		jdbc.sql("""
				UPDATE billing_transactions SET state = 'failed', failure_code = 'BILLING_PERIOD_ENDED', occurred_at = :now,
				       lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""").param("now", utc(clock.instant())).param("id", charge.id().toString()).update();
		jdbc.sql("UPDATE subscriptions SET next_charge_at = ? WHERE id = UUID_TO_BIN(?)")
			.params(utc(clock.instant()), charge.subscription().toString()).update();
		log.warn("기간이 지난 정기 결제 시도를 건너뜁니다 subscription={}", charge.subscription());
	}

	private boolean held(Charge charge) {
		return jdbc.sql("""
				SELECT 1 FROM billing_transactions WHERE id = UUID_TO_BIN(?) AND state = 'pending' AND lease_token = ? FOR UPDATE
				""").params(charge.id().toString(), charge.token()).query(Integer.class).optional().isPresent();
	}

	private void finish(Charge charge, TossClient.Result result) {
		if (!held(charge)) {
			return;
		}
		int retries = jdbc.sql("SELECT retry_count FROM subscriptions WHERE id = UUID_TO_BIN(?) FOR UPDATE")
			.param(charge.subscription().toString()).query(Integer.class).single() + 1;
		Instant now = clock.instant();
		if (result instanceof TossClient.Paid paid && paid.status().equals("DONE")) {
			if (paid.totalAmount() != charge.amountMinor()) {
				log.error("정기 결제 금액이 구독 금액과 다릅니다 subscription={}", charge.subscription());
			}
			jdbc.sql("""
					UPDATE billing_transactions SET state = 'done', payment_key = :paymentKey, approved_at = :now, occurred_at = :now,
					       receipt_url = :receipt, lease_token = NULL, lease_expires_at = NULL
					WHERE id = UUID_TO_BIN(:id)
					""").param("paymentKey", paid.paymentKey()).param("receipt", paid.receiptUrl()).param("now", utc(now))
				.param("id", charge.id().toString()).update();
			jdbc.sql("""
					UPDATE subscriptions SET status = 'active', retry_count = 0, next_charge_at = current_period_end
					WHERE id = UUID_TO_BIN(?)
					""").param(charge.subscription().toString()).update();
			log.info("구독을 갱신했습니다 subscription={}", charge.subscription());
			return;
		}
		TossClient.Failure failure = result instanceof TossClient.Failure found ? found
				: new TossClient.Failure(200, ((TossClient.Paid) result).status(), false);
		if (failure.unknown() || "DUPLICATED_ORDER_ID".equals(failure.code())) {
			Duration delay = retryDelay.multipliedBy(1L << Math.min(charge.attempts() - 1, 10));
			jdbc.sql("""
					UPDATE billing_transactions SET lease_token = NULL, lease_expires_at = NULL, next_attempt_at = :next
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("next", utc(now.plus(delay.compareTo(MAX_RETRY_DELAY) > 0 ? MAX_RETRY_DELAY : delay)))
				.param("id", charge.id().toString())
				.update();
			log.warn("정기 결제 결과를 알 수 없어 다시 확인합니다 subscription={} status={} code={}", charge.subscription(),
					failure.status(), failure.code());
			return;
		}
		jdbc.sql("""
				UPDATE billing_transactions SET state = 'failed', failure_code = :code, provider_failure_code = :provider,
				       occurred_at = :now, lease_token = NULL, lease_expires_at = NULL
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("code", CheckoutService.failureCode(failure))
			.param("provider", CheckoutService.clip(failure.code(), 64))
			.param("now", utc(now))
			.param("id", charge.id().toString())
			.update();
		if (retries > MAX_RETRIES) {
			// 다시 시도도 모두 실패하면 구독을 끝내 무료 한도로 돌아간다
			jdbc.sql("""
					UPDATE subscriptions SET status = 'expired', retry_count = :retries, ended_reason = 'payment_failed',
					       ended_at = :now, next_charge_at = NULL
					WHERE id = UUID_TO_BIN(:id)
					""").param("retries", retries).param("now", utc(now)).param("id", charge.subscription().toString()).update();
			log.warn("정기 결제가 계속 실패해 구독을 끝냈습니다 subscription={} code={}", charge.subscription(), failure.code());
			return;
		}
		// 처리 중에 해지를 예약했으면 다시 시도하지 않고 바로 끝낸다
		jdbc.sql("""
				UPDATE subscriptions SET status = 'past_due', retry_count = :retries,
				       next_charge_at = IF(cancel_at_period_end, :now, :next)
				WHERE id = UUID_TO_BIN(:id)
				""")
			.param("retries", retries)
			.param("now", utc(now))
			.param("next", utc(now.plus(RETRY_INTERVAL)))
			.param("id", charge.subscription().toString())
			.update();
		log.warn("정기 결제가 실패해 다시 시도합니다 subscription={} retry={} code={}", charge.subscription(), retries,
				failure.code());
	}

	// 기간 index의 시작. 다음 달에 같은 날이 없으면 그 달 말일이고 그다음 달은 다시 처음 날로 돌아간다
	private static Instant start(Instant anchor, int index) {
		return anchor.atZone(PERIOD_ZONE).plusMonths(index).toInstant();
	}

	private static LocalDateTime utc(Instant instant) {
		return CheckoutService.utc(instant);
	}
}
