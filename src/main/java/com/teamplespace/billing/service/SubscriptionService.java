package com.teamplespace.billing.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Map;
import java.util.UUID;
import java.util.function.Consumer;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import com.teamplespace.platform.error.ApiException;
import com.teamplespace.platform.error.ErrorCode;
import com.teamplespace.platform.idempotency.IdempotencyStore;
import com.teamplespace.platform.json.CanonicalJson;

import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

// 해지 예약과 되돌리기, 하위 요금제 예약, 상위 변경 견적, 환불 요청. 상위 변경 결제는 CheckoutService가, 환불은 RefundService가 한다
@Service
public class SubscriptionService {

	private record Live(UUID id, String planKey, long amountMinor, String status, Instant start, Instant end,
			Instant nextChargeAt, boolean cancel) {
	}

	public record Quote(String planKey, String planVersion, long amountDiffMinor, long remainingDays, long periodDays,
			long amountDueMinor, Map<String, Object> usageAfter) {
	}

	private static final ZoneId PERIOD_ZONE = ZoneId.of("Asia/Seoul");

	private final JdbcClient jdbc;

	private final ObjectMapper json;

	private final Clock clock;

	private final BillingService billing;

	private final IdempotencyStore idempotency;

	public SubscriptionService(JdbcClient jdbc, ObjectMapper json, Clock clock, BillingService billing,
			IdempotencyStore idempotency) {
		this.jdbc = jdbc;
		this.json = json;
		this.clock = clock;
		this.billing = billing;
		this.idempotency = idempotency;
	}

	// 기간 끝까지 유료 한도를 두고 다음 결제를 하지 않는다. 재시도 중인 구독은 결제되지 않은 기간이라 바로 끝낸다
	@Transactional
	public CheckoutService.Reply cancel(UUID actor, String key) {
		return write(actor, key, "POST", "/v1/me/subscription/cancel", null, live -> {
			// 새 카드로 밀린 결제를 승인하는 중이면 정기 결제처럼 표시만 하고 승인 결과를 본 뒤 끝낸다
			boolean charging = jdbc.sql("""
					SELECT 1 FROM checkout_sessions
					WHERE open_user_id = UUID_TO_BIN(?) AND kind = 'card_change' AND status = 'processing' AND step = 'approve'
					""").param(actor.toString()).query(Integer.class).optional().isPresent();
			if (live.status().equals("past_due") && live.nextChargeAt() != null && !charging) {
				jdbc.sql("""
						UPDATE subscriptions SET status = 'canceled', cancel_at_period_end = TRUE, ended_reason = 'canceled',
						       ended_at = ?, next_charge_at = NULL
						WHERE id = UUID_TO_BIN(?)
						""").params(utc(clock.instant()), live.id().toString()).update();
				return;
			}
			// 처리 중인 정기 결제가 실패하면 작업기가 이 표시를 보고 바로 끝낸다
			jdbc.sql("UPDATE subscriptions SET cancel_at_period_end = TRUE WHERE id = UUID_TO_BIN(?)")
				.param(live.id().toString()).update();
		});
	}

	// 환불할 결제마다 환불 기록을 만들고 202로 답한다. 이미 처리 중이면 새로 만들지 않는다
	@Transactional
	public CheckoutService.Reply refund(UUID actor, String key) {
		return write(actor, key, "POST", "/v1/me/subscription/refund", null, 202, live -> {
			BillingService.Refund refund = billing.refund(actor);
			if (refund != null && "processing".equals(refund.status())) {
				return;
			}
			if (refund == null || !refund.eligible()) {
				throw new ApiException(ErrorCode.BILLING_REFUND_NOT_ALLOWED);
			}
			// 상위 변경 결제가 처리 중이면 그 결과가 정해진 뒤에 환불한다
			boolean upgrading = jdbc.sql("SELECT 1 FROM checkout_sessions WHERE open_user_id = UUID_TO_BIN(?) AND kind = 'upgrade'")
				.param(actor.toString()).query(Integer.class).optional().isPresent();
			if (upgrading) {
				throw new ApiException(ErrorCode.BILLING_CHECKOUT_IN_PROGRESS);
			}
			// 웹훅이 기준 결제를 바꾸지 못하게 잠근 뒤 아직 승인 상태인지 다시 본다
			boolean base = jdbc.sql("""
					SELECT t.state = 'done' FROM billing_transactions t
					LEFT JOIN checkout_sessions c ON c.id = t.checkout_session_id
					WHERE t.subscription_id = UUID_TO_BIN(?) AND t.kind = 'charge' AND t.approved_at = ?
					  AND (c.kind IS NULL OR c.kind <> 'upgrade')
					FOR UPDATE OF t
					""").params(live.id().toString(), utc(refund.paidAt())).query(Boolean.class).optional().orElse(false);
			if (!base) {
				throw new ApiException(ErrorCode.BILLING_REFUND_NOT_ALLOWED);
			}
			Instant now = clock.instant();
			int rows = jdbc.sql("""
					INSERT INTO billing_transactions (id, user_id, subscription_id, provider, order_id, payment_key, kind, state,
					                                  amount_minor, currency, occurred_at, next_attempt_at, order_name, test_mode)
					SELECT UUID_TO_BIN(UUID()), user_id, subscription_id, provider, order_id, payment_key, 'refund', 'pending',
					       amount_minor, currency, :now, :now, order_name, test_mode
					FROM billing_transactions
					WHERE subscription_id = UUID_TO_BIN(:id) AND kind = 'charge' AND state = 'done' AND approved_at >= :paid
					""")
				.param("now", utc(now))
				.param("id", live.id().toString())
				.param("paid", utc(refund.paidAt()))
				.update();
			if (rows == 0) {
				throw new ApiException(ErrorCode.BILLING_REFUND_NOT_ALLOWED);
			}
		});
	}

	@Transactional
	public CheckoutService.Reply resume(UUID actor, String key) {
		return write(actor, key, "POST", "/v1/me/subscription/resume", null, live -> {
			// 기간이 끝난 해지 예약은 작업기가 끝내기 전이어도 되돌리지 않는다
			if (live.cancel() && !live.end().isAfter(clock.instant())) {
				throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE);
			}
			jdbc.sql("UPDATE subscriptions SET cancel_at_period_end = FALSE WHERE id = UUID_TO_BIN(?)")
				.param(live.id().toString()).update();
		});
	}

	// 다음 결제일부터 낮은 유료 요금제로 바꾼다. 금액은 지금 값으로 고정한다
	@Transactional
	public CheckoutService.Reply downgrade(UUID actor, String key, JsonNode body) {
		return write(actor, key, "POST", "/v1/me/subscription/downgrade", body, live -> {
			if (!live.status().equals("active")) {
				throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE);
			}
			String planKey = text(body, "planKey");
			BillingProperties.Plan plan = billing.plan(planKey);
			if (plan == null || plan.amountMinor() <= 0 || plan.amountMinor() >= live.amountMinor()) {
				throw ApiException.field(ErrorCode.VALIDATION_FAILED, "planKey", "NOT_DOWNGRADE",
						"지금보다 낮은 유료 요금제만 예약할 수 있어요. 무료로 바꾸려면 해지해 주세요.");
			}
			if (!billing.properties().planVersion().equals(text(body, "planVersion"))) {
				throw new ApiException(ErrorCode.VERSION_CONFLICT);
			}
			jdbc.sql("""
					UPDATE subscriptions SET pending_plan_key = :plan, pending_plan_version = :version, pending_amount_minor = :amount
					WHERE id = UUID_TO_BIN(:id)
					""")
				.param("plan", planKey)
				.param("version", billing.properties().planVersion())
				.param("amount", plan.amountMinor())
				.param("id", live.id().toString())
				.update();
		});
	}

	@Transactional
	public CheckoutService.Reply clearDowngrade(UUID actor, String key) {
		return write(actor, key, "DELETE", "/v1/me/subscription/downgrade", null, live -> jdbc.sql("""
				UPDATE subscriptions SET pending_plan_key = NULL, pending_plan_version = NULL, pending_amount_minor = NULL
				WHERE id = UUID_TO_BIN(?)
				""").param(live.id().toString()).update());
	}

	@Transactional(readOnly = true)
	public Quote quote(UUID actor, String planKey) {
		return quote(actor, planKey, false);
	}

	// 오늘 낼 금액은 월 요금 차액에 남은 일수 비율을 곱해 원 단위로 내린다. 남은 일수는 하루가 안 되어도 하루로 센다
	Quote quote(UUID actor, String planKey, boolean lock) {
		billing.requireEnabled();
		Live live = live(actor, lock);
		// 환불을 처리하는 구독은 바꾸지 않는다
		if (!live.status().equals("active") || billing.current(actor).refunding()) {
			throw new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE);
		}
		BillingProperties.Plan plan = billing.plan(planKey);
		if (plan == null || plan.amountMinor() <= live.amountMinor()) {
			throw ApiException.field(ErrorCode.VALIDATION_FAILED, "planKey", "NOT_UPGRADE", "지금보다 높은 요금제만 바로 바꿀 수 있어요.");
		}
		Instant now = clock.instant();
		// 정기 결제가 처리 중이거나 결제일이 지났으면 그 결제가 끝난 뒤 바꾼다
		if (live.nextChargeAt() == null || !live.nextChargeAt().isAfter(now) || !live.end().isAfter(now)) {
			throw new ApiException(ErrorCode.BILLING_CHECKOUT_IN_PROGRESS);
		}
		long periodDays = ChronoUnit.DAYS.between(live.start().atZone(PERIOD_ZONE), live.end().atZone(PERIOD_ZONE));
		// 초 미만도 남은 시간에 넣어 올림한다
		long day = Duration.ofDays(1).toNanos();
		long remainingDays = Math.min(periodDays, (Duration.between(now, live.end()).toNanos() + day - 1) / day);
		long diff = plan.amountMinor() - live.amountMinor();
		return new Quote(planKey, billing.properties().planVersion(), diff, remainingDays, periodDays,
				diff * remainingDays / periodDays, billing.usage(actor, billing.current(actor), planKey));
	}

	// 결제 시작과 같은 순서로 사용자 다음 구독을 잠근다. 같은 멱등 키는 저장한 응답을 돌려준다
	private CheckoutService.Reply write(UUID actor, String keyValue, String method, String path, JsonNode body,
			Consumer<Live> change) {
		return write(actor, keyValue, method, path, body, 200, change);
	}

	private CheckoutService.Reply write(UUID actor, String keyValue, String method, String path, JsonNode body, int status,
			Consumer<Live> change) {
		billing.requireEnabled();
		if (keyValue == null || keyValue.isBlank() || keyValue.length() > 128) {
			throw new ApiException(ErrorCode.IDEMPOTENCY_KEY_REQUIRED);
		}
		jdbc.sql("SELECT 1 FROM users WHERE id = UUID_TO_BIN(?) FOR UPDATE").param(actor.toString()).query(Integer.class).single();
		var key = IdempotencyStore.Key.of(actor, method, path, keyValue);
		var stored = idempotency.findOrClaim(key, CanonicalJson.sha256(body == null ? json.createObjectNode() : body));
		if (stored.isPresent()) {
			return new CheckoutService.Reply(stored.get().status(), json.readTree(stored.get().body()));
		}
		Live live = live(actor, true);
		change.accept(live);
		JsonNode response = json.valueToTree(Map.of("subscription", billing.subscription(actor)));
		idempotency.complete(key, true, status, json.writeValueAsString(response), live.id());
		return new CheckoutService.Reply(status, response);
	}

	private Live live(UUID actor, boolean lock) {
		return jdbc.sql("""
				SELECT BIN_TO_UUID(id), plan_key, amount_minor, status, current_period_start, current_period_end, next_charge_at,
				       cancel_at_period_end
				FROM subscriptions WHERE live_user_id = UUID_TO_BIN(?)
				""" + (lock ? " FOR UPDATE" : ""))
			.param(actor.toString())
			.query((rs, n) -> new Live(UUID.fromString(rs.getString(1)), rs.getString(2), rs.getLong(3), rs.getString(4),
					instant(rs.getObject(5, LocalDateTime.class)), instant(rs.getObject(6, LocalDateTime.class)),
					instant(rs.getObject(7, LocalDateTime.class)), rs.getBoolean(8)))
			.optional()
			.orElseThrow(() -> new ApiException(ErrorCode.BILLING_SUBSCRIPTION_NOT_ACTIVE));
	}

	private static String text(JsonNode body, String field) {
		JsonNode node = body == null ? null : body.get(field);
		return node != null && node.isString() ? node.asString() : null;
	}

	private static Instant instant(LocalDateTime value) {
		return value == null ? null : value.toInstant(ZoneOffset.UTC);
	}

	private static LocalDateTime utc(Instant instant) {
		return CheckoutService.utc(instant);
	}
}
