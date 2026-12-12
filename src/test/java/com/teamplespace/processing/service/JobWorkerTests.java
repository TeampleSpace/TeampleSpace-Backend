package com.teamplespace.processing.service;

import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.timeout;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

import java.time.Duration;
import java.util.Optional;
import java.util.concurrent.CountDownLatch;

import org.junit.jupiter.api.Test;

class JobWorkerTests {

	// 임대 연장은 다른 예약 작업과 나뉜 자기 스레드에서 돌고 한 번 실패해도 멈추지 않는다
	@Test
	void heartbeatRunsOnItsOwnThreadAndSurvivesFailures() throws Exception {
		JobQueue queue = mock(JobQueue.class);
		JobQueue.Claim claim = new JobQueue.Claim(null, 1, new byte[0]);
		when(queue.claim(anyString())).thenReturn(Optional.of(claim), Optional.empty());
		CountDownLatch release = new CountDownLatch(1);
		doAnswer(call -> {
			release.await();
			return null;
		}).when(queue).run(claim);
		when(queue.heartbeat(claim)).thenThrow(new IllegalStateException("DB 지연"), new AssertionError("예상하지 못한 오류"))
			.thenReturn(JobQueue.Lease.HELD);
		JobWorker worker = new JobWorker(queue, 1, Duration.ofMillis(20));
		try {
			worker.poll();
			// 아무도 heartbeat를 부르지 않아도 연장되고 예외나 Error가 난 뒤에도 이어진다
			verify(queue, timeout(2000).atLeast(4)).heartbeat(claim);
		}
		finally {
			release.countDown();
			worker.stop();
		}
	}

}
