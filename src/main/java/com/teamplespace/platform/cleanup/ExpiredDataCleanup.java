package com.teamplespace.platform.cleanup;

import java.time.Duration;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Map;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import com.teamplespace.materials.infra.FileStorage;

// 만료되거나 보관 기간이 지난 기록을 주기적으로 지운다. 문장마다 batchSize개씩 지워 잠금을 짧게 둔다
@Component
public class ExpiredDataCleanup {

	private static final Logger log = LoggerFactory.getLogger(ExpiredDataCleanup.class);

	// 한 번 실행에서 표마다 돌리는 최대 묶음 수. 남은 행은 다음 실행에서 지운다
	private static final int ROUNDS = 20;

	// 세션을 참조하는 코드와 외부 로그인 기록을 세션보다 먼저 지운다
	private static final Map<String, String> TARGETS = new LinkedHashMap<>();

	static {
		// 만료 뒤 하루는 남겨 만료된 코드와 외부 로그인에 만료 오류를 그대로 알린다
		TARGETS.put("auth_challenges",
				"DELETE FROM auth_challenges WHERE expires_at < UTC_TIMESTAMP(6) - INTERVAL 1 DAY LIMIT ?");
		TARGETS.put("auth_transactions",
				"DELETE FROM auth_transactions WHERE expires_at < UTC_TIMESTAMP(6) - INTERVAL 1 DAY LIMIT ?");
		TARGETS.put("auth_sessions", """
				DELETE FROM auth_sessions WHERE expires_at < UTC_TIMESTAMP(6)
				  AND NOT EXISTS (SELECT 1 FROM auth_challenges c WHERE c.session_id = auth_sessions.id)
				  AND NOT EXISTS (SELECT 1 FROM auth_transactions t WHERE t.session_id = auth_sessions.id)
				LIMIT ?""");
		TARGETS.put("idempotency_records", "DELETE FROM idempotency_records WHERE expires_at < NOW(6) LIMIT ?");
		// 빈도 제한 구간은 한 시간이라 하루 지난 행은 다시 쓰이지 않는다
		TARGETS.put("auth_rate_limits",
				"DELETE FROM auth_rate_limits WHERE window_started_at < UTC_TIMESTAMP(6) - INTERVAL 1 DAY LIMIT ?");
		// 이벤트는 7일 보관한다. 지운 구간의 커서로 다시 연결하면 스냅샷을 다시 읽게 된다
		// 프로젝트 안에서 중간이 먼저 빠지지 않도록 오래된 것부터 지운다. 인덱스 순서와 같아 따로 정렬하지 않는다
		TARGETS.put("project_events", """
				DELETE FROM project_events WHERE created_at < NOW(6) - INTERVAL 7 DAY
				ORDER BY created_at, project_id, seq LIMIT ?""");
	}

	private final JdbcClient jdbc;

	private final FileStorage storage;

	private final boolean enabled;

	private final int batchSize;

	public ExpiredDataCleanup(JdbcClient jdbc, FileStorage storage, @Value("${teamplespace.cleanup.enabled:true}") boolean enabled,
			@Value("${teamplespace.cleanup.batch-size:1000}") int batchSize) {
		if (batchSize < 1) {
			throw new IllegalStateException("teamplespace.cleanup.batch-size는 1 이상이어야 합니다.");
		}
		this.jdbc = jdbc;
		this.storage = storage;
		this.enabled = enabled;
		this.batchSize = batchSize;
	}

	// 작업 임대 연장은 따로 도는 스레드라 이 작업이 길어져도 막히지 않는다
	@Scheduled(initialDelayString = "${teamplespace.cleanup.interval:10m}",
			fixedDelayString = "${teamplespace.cleanup.interval:10m}")
	public void scheduled() {
		if (enabled) {
			run();
		}
	}

	// 지운 행 수를 돌려준다. 한 표에서 실패해도 다른 표는 계속 지운다
	public long run() {
		long total = 0;
		for (var target : TARGETS.entrySet()) {
			long deleted = 0;
			try {
				for (int round = 0; round < ROUNDS; round++) {
					int count = jdbc.sql(target.getValue()).param(batchSize).update();
					deleted += count;
					if (count < batchSize) {
						break;
					}
				}
			}
			catch (RuntimeException ex) {
				log.warn("만료 기록 정리 실패 {}", target.getKey(), ex);
			}
			if (deleted > 0) {
				log.info("만료 기록 정리 {} {}건", target.getKey(), deleted);
			}
			total += deleted;
		}
		// 조사 때 확인하려고 받아 둔 웹 이미지 원본. 자료로 저장할 때는 복사본을 쓰므로 7일 지나면 지운다
		try {
			int files = storage.deleteOlderThan("research-images", Instant.now().minus(Duration.ofDays(7)), batchSize);
			if (files > 0) {
				log.info("만료 기록 정리 research-images {}건", files);
			}
			total += files;
		}
		catch (RuntimeException ex) {
			log.warn("만료 기록 정리 실패 research-images", ex);
		}
		return total;
	}
}
