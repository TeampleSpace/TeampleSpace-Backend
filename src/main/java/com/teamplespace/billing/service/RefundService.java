package com.teamplespace.billing.service;

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;

// 구독 환불. 가장 최근 결제 뒤 7일 안이고 그 뒤로 한도에서 차감되는 AI 작업이 없으면 전액 환불한다
@Service
public class RefundService {

	static final Duration WINDOW = Duration.ofDays(7);

	// reason은 period_passed, used 중 하나이고 환불할 수 있으면 null이다
	public record Eligibility(boolean eligible, String reason, Instant deadline) {
	}

	private final JdbcClient jdbc;

	private final Clock clock;

	public RefundService(JdbcClient jdbc, Clock clock) {
		this.jdbc = jdbc;
		this.clock = clock;
	}

	// 이어지는 구독의 가장 최근 승인 결제를 기준으로 본다. 구독이 없으면 null이다
	public Eligibility eligibility(UUID user) {
		Instant paid = jdbc.sql("""
				SELECT t.approved_at FROM billing_transactions t
				JOIN subscriptions s ON s.id = t.subscription_id
				WHERE s.live_user_id = UUID_TO_BIN(?) AND t.kind = 'charge' AND t.state = 'done'
				ORDER BY t.approved_at DESC LIMIT 1
				""")
			.param(user.toString())
			.query((rs, n) -> rs.getObject(1, LocalDateTime.class).toInstant(ZoneOffset.UTC))
			.optional()
			.orElse(null);
		if (paid == null) {
			return null;
		}
		Instant deadline = paid.plus(WINDOW);
		if (!clock.instant().isBefore(deadline)) {
			return new Eligibility(false, "period_passed", deadline);
		}
		// 실패와 취소는 차감하지 않는 것과 같은 기준이다
		long used = jdbc.sql("""
				SELECT COUNT(*) FROM jobs
				WHERE requester_id = UUID_TO_BIN(:user) AND type IN (:types) AND created_at >= :paid
				  AND status IN ('queued', 'running', 'succeeded')
				""")
			.param("user", user.toString())
			.param("types", BillingService.JOB_METRICS.keySet())
			.param("paid", LocalDateTime.ofInstant(paid, ZoneOffset.UTC))
			.query(Long.class).single();
		return used > 0 ? new Eligibility(false, "used", deadline) : new Eligibility(true, null, deadline);
	}
}
