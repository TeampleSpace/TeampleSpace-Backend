package com.teamplespace.processing.service;

import java.time.Duration;
import java.util.Optional;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;

// API 프로세스 안에서 도는 제한된 실행 풀. 요청 스레드에서 오래 걸리는 처리를 하지 않게 한다
// 실행 환경을 나누게 되면 같은 JobQueue를 쓰는 별도 프로세스로 옮긴다
@Component
@ConditionalOnProperty(name = "teamplespace.jobs.worker-enabled", havingValue = "true", matchIfMissing = true)
public class JobWorker {

	private final JobQueue queue;

	private final int concurrency;

	private final ExecutorService pool;

	private final String workerId = "api-" + UUID.randomUUID();

	private final Map<JobQueue.Claim, FutureTask<Void>> running = new ConcurrentHashMap<>();

	private static final Logger log = LoggerFactory.getLogger(JobWorker.class);

	// 임대 연장은 다른 예약 작업이 늦어져도 밀리지 않게 자기 스레드에서 돈다
	private final ScheduledExecutorService heartbeats = Executors.newSingleThreadScheduledExecutor(task -> {
		Thread thread = new Thread(task, "job-heartbeat");
		thread.setDaemon(true);
		return thread;
	});

	public JobWorker(JobQueue queue, @Value("${teamplespace.jobs.concurrency:2}") int concurrency,
			@Value("${teamplespace.jobs.heartbeat-interval:15s}") Duration heartbeatInterval) {
		this.queue = queue;
		this.concurrency = concurrency;
		this.pool = Executors.newFixedThreadPool(concurrency);
		long interval = heartbeatInterval.toMillis();
		heartbeats.scheduleWithFixedDelay(this::heartbeat, interval, interval, TimeUnit.MILLISECONDS);
	}

	@Scheduled(fixedDelayString = "${teamplespace.jobs.poll-interval:1s}")
	public void poll() {
		queue.reapExpired();
		while (running.size() < concurrency) {
			Optional<JobQueue.Claim> claim = queue.claim(workerId);
			if (claim.isEmpty()) {
				return;
			}
			JobQueue.Claim next = claim.get();
			FutureTask<Void> task = new FutureTask<>(() -> {
				queue.run(next);
				return null;
			});
			running.put(next, task);
			pool.execute(() -> {
				try {
					task.run();
				}
				finally {
					running.remove(next);
				}
			});
		}
	}

	// 취소를 확정한 뒤 실행에 중단을 알린다. 늦은 결과는 임대 검사에서 거절한다
	void heartbeat() {
		running.forEach((claim, task) -> {
			try {
				JobQueue.Lease lease = queue.heartbeat(claim);
				if (lease == JobQueue.Lease.CANCEL_REQUESTED) {
					queue.acknowledgeCancellation(claim);
					task.cancel(true);
				}
				else if (lease == JobQueue.Lease.LOST) {
					task.cancel(true);
				}
			}
			catch (Throwable ex) {
				// Error까지 밖으로 나가면 예약 실행이 멈추므로 기록만 하고 다음 주기에 다시 연장한다
				log.warn("임대 연장 실패", ex);
			}
		});
	}

	@PreDestroy
	void stop() {
		heartbeats.shutdownNow();
		pool.shutdownNow();
	}

}
