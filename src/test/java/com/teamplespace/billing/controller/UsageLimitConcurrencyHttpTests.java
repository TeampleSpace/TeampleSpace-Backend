package com.teamplespace.billing.controller;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.transaction.support.TransactionTemplate;

import com.teamplespace.platform.error.ApiException;
import com.teamplespace.processing.service.JobQueue;
import com.teamplespace.support.HttpIntegrationSupport;
import com.teamplespace.workspace.service.ProjectAccess;

// 같은 사용자가 멱등키가 다른 요청을 동시에 보내도 남은 한도만큼만 만든다
class UsageLimitConcurrencyHttpTests extends HttpIntegrationSupport {

	@Autowired
	private JobQueue jobs;

	@Autowired
	private ProjectAccess access;

	@Autowired
	private TransactionTemplate transaction;

	private static final int REQUESTS = 8;

	@DynamicPropertySource
	static void settings(DynamicPropertyRegistry properties) {
		properties.add("teamplespace.billing.enabled", () -> true);
		properties.add("teamplespace.billing.toss.client-key", () -> "test_ck_usage_concurrency");
		properties.add("teamplespace.billing.toss.secret-key", () -> "test_sk_usage_concurrency");
		properties.add("teamplespace.billing.encryption-key", () -> "dXNhZ2UtY29uY3VycmVuY3ktZW5jcnlwdGlvbi1rZXk=");
		properties.add("teamplespace.billing.plans.free.limits.materialAi", () -> 1);
		properties.add("teamplespace.billing.plans.free.limits.uploadBytes", () -> 1000);
		// 실행자가 작업을 실패로 끝내면 한도가 다시 비므로 등록된 그대로 둔다
		properties.add("teamplespace.jobs.worker-enabled", () -> false);
	}

	// 자료 조사는 사용자별 요청 횟수 행이 이미 줄을 세우므로 작업 등록 자체를 프로젝트마다 동시에 부른다
	@Test
	void jobRegistrationsAcrossProjectsStopAtTheLimit() throws Exception {
		Browser user = signup("동시 작업");
		UUID me = UUID.fromString(user.userId);
		List<String> projects = projects(user, "동시 작업");
		List<String> outcomes = together(i -> transaction.executeWithoutResult(status -> {
			UUID project = UUID.fromString(projects.get(i % projects.size()));
			access.lock(project);
			try {
				jobs.register(project, me, "material_summary", "project", project, json.createObjectNode());
			}
			catch (ApiException ex) {
				throw new AssertionError(ex.code().name());
			}
		}));
		assertOneCreated(outcomes);
		assertThat(count("SELECT COUNT(*) FROM jobs WHERE requester_id = UUID_TO_BIN(?)", user.userId)).isEqualTo(1);
	}

	@Test
	void projectCreatesStopAtTheLimit() throws Exception {
		Browser user = signup("동시 프로젝트");
		List<String> outcomes = together(i -> user.post("/projects", Map.of("name", "동시 프로젝트 " + i), 201));
		assertOneCreated(outcomes);
		assertThat(count("SELECT COUNT(*) FROM projects WHERE owner_user_id = UUID_TO_BIN(?)", user.userId)).isEqualTo(1);
	}

	@Test
	void uploadPreparesAcrossProjectsStopAtTheLimit() throws Exception {
		Browser user = signup("동시 업로드");
		List<String> projects = projects(user, "동시 업로드");
		List<String> outcomes = together(i -> user.post("/projects/" + projects.get(i % projects.size()) + "/uploads",
				Map.of("kind", "material_pdf", "fileName", "same" + i + ".pdf", "mimeType", "application/pdf",
						"sizeBytes", 600, "checksumSha256", "0".repeat(64)),
				201));
		assertOneCreated(outcomes);
		assertThat(count("SELECT COUNT(*) FROM uploads WHERE user_id = UUID_TO_BIN(?)", user.userId)).isEqualTo(1);
	}

	// 사용자의 프로젝트 하나와 다른 소유자의 프로젝트 셋에 참여한다
	private List<String> projects(Browser user, String name) throws Exception {
		List<String> projects = new ArrayList<>(List.of(createProject(user, name)));
		for (int i = 0; i < 3; i++) {
			Browser owner = signup(name + " 소유자 " + i);
			String project = createProject(owner, name + " " + i);
			join(owner, user, project);
			projects.add(project);
		}
		return projects;
	}

	private List<String> together(Request request) throws Exception {
		ExecutorService pool = Executors.newFixedThreadPool(REQUESTS);
		try {
			CountDownLatch start = new CountDownLatch(1);
			List<Future<String>> futures = new ArrayList<>();
			for (int i = 0; i < REQUESTS; i++) {
				int index = i;
				futures.add(pool.submit((Callable<String>) () -> {
					start.await();
					try {
						request.send(index);
						return "created";
					}
					catch (AssertionError ex) {
						return ex.getMessage().contains("USAGE_LIMIT_EXCEEDED") ? "limited" : ex.getMessage();
					}
				}));
			}
			start.countDown();
			List<String> outcomes = new ArrayList<>();
			for (Future<String> future : futures) {
				outcomes.add(future.get(60, TimeUnit.SECONDS));
			}
			return outcomes;
		}
		finally {
			pool.shutdownNow();
		}
	}

	private static void assertOneCreated(List<String> outcomes) {
		assertThat(outcomes).filteredOn("created"::equals).hasSize(1);
		assertThat(outcomes).filteredOn("limited"::equals).hasSize(REQUESTS - 1);
	}

	private long count(String sql, String userId) {
		return jdbc.sql(sql).param(userId).query(Long.class).single();
	}

	private interface Request {
		void send(int index) throws Exception;
	}
}
