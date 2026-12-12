package com.teamplespace.platform.cleanup;

import static org.assertj.core.api.Assertions.assertThat;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.attribute.FileTime;
import java.security.SecureRandom;
import java.time.Instant;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.jdbc.core.simple.JdbcClient;

import com.teamplespace.collaboration.service.ProjectEvents;
import com.teamplespace.materials.infra.FileStorage;
import com.teamplespace.support.DocumentFixture;

// 만료 기록 정리가 지난 행만 묶음으로 지우고 쓰는 행은 남기는지 실제 MySQL에서 확인
@SpringBootTest(properties = "teamplespace.cleanup.batch-size=2")
class ExpiredDataCleanupTests {

	static final long HOUR = 3600;

	static final long DAY = 24 * HOUR;

	@Autowired
	ExpiredDataCleanup cleanup;

	@Autowired
	ProjectEvents events;

	@Autowired
	JdbcClient jdbc;

	@Autowired
	FileStorage storage;

	final SecureRandom random = new SecureRandom();

	@Test
	void expiredRowsAreRemovedInBatchesAndLiveRowsStay() {
		DocumentFixture fixture = new DocumentFixture(jdbc);
		fixture.reset();

		String oldSession = session(-2 * DAY);
		String oldChallenge = challenge(oldSession, -2 * DAY);
		String oldTransaction = transaction(oldSession, -2 * DAY);
		// 만료된 지 하루가 안 된 코드와 외부 로그인 기록은 만료 오류로 알리도록 남기고 그 세션도 남는다
		String recentSession = session(-2 * HOUR);
		String recentChallenge = challenge(recentSession, -HOUR);
		String recentTransaction = transaction(recentSession, -HOUR);
		String liveSession = session(DAY);
		String liveChallenge = challenge(liveSession, 300);
		// 막 만료된 세션에 아직 유효한 코드가 남아 있으면 코드가 만료될 때까지 둔다
		String endingSession = session(-60);
		String endingChallenge = challenge(endingSession, 240);

		String[] oldKeys = { idempotency(-60), idempotency(-DAY), idempotency(-2 * DAY) };
		String liveKey = idempotency(DAY);
		byte[][] oldBuckets = { bucket(-2 * DAY), bucket(-3 * DAY), bucket(-4 * DAY) };
		byte[] liveBucket = bucket(-2 * HOUR);

		for (int seq = 1; seq <= 4; seq++) {
			jdbc.sql("""
					INSERT INTO project_events (project_id, seq, type, payload, occurred_at, created_at)
					VALUES (UUID_TO_BIN(?), ?, 'element.updated', JSON_OBJECT(), UTC_TIMESTAMP(6),
					        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND))
					""").params(fixture.projectId.toString(), seq, seq < 4 ? -8 * DAY : -DAY).update();
		}
		jdbc.sql("UPDATE projects SET event_seq = 4 WHERE id = UUID_TO_BIN(?)").param(fixture.projectId.toString()).update();

		// 다른 시험이 남긴 만료 행도 함께 지우므로 더 지울 것이 없을 때까지 돌린다
		for (int round = 0; cleanup.run() > 0 && round < 10000; round++) {
		}

		assertThat(count("auth_sessions", "id", oldSession)).isZero();
		assertThat(count("auth_challenges", "id", oldChallenge)).isZero();
		assertThat(count("auth_transactions", "id", oldTransaction)).isZero();
		assertThat(count("auth_sessions", "id", recentSession)).isOne();
		assertThat(count("auth_challenges", "id", recentChallenge)).isOne();
		assertThat(count("auth_transactions", "id", recentTransaction)).isOne();
		assertThat(count("auth_sessions", "id", liveSession)).isOne();
		assertThat(count("auth_challenges", "id", liveChallenge)).isOne();
		assertThat(count("auth_sessions", "id", endingSession)).isOne();
		assertThat(count("auth_challenges", "id", endingChallenge)).isOne();
		for (String key : oldKeys) {
			assertThat(count("idempotency_records", "id", key)).isZero();
		}
		assertThat(count("idempotency_records", "id", liveKey)).isOne();
		for (byte[] bucket : oldBuckets) {
			assertThat(buckets(bucket)).isZero();
		}
		assertThat(buckets(liveBucket)).isOne();

		// 보관 기간이 지난 이벤트만 지우고 지운 구간의 커서로는 스냅샷을 다시 읽게 한다
		assertThat(jdbc.sql("SELECT seq FROM project_events WHERE project_id = UUID_TO_BIN(?)")
			.param(fixture.projectId.toString()).query(Long.class).list()).containsExactly(4L);
		assertThat(events.after(fixture.userB, fixture.projectId, "1", 100).snapshotRequired()).isTrue();
		var replay = events.after(fixture.userB, fixture.projectId, "3", 100);
		assertThat(replay.snapshotRequired()).isFalse();
		assertThat(replay.events()).hasSize(1);
	}

	// 조사 때 받아 둔 이미지 원본은 7일이 지나면 지우고 다른 경로와 링크가 가리키는 파일은 두지 않는다
	@Test
	void oldResearchImageOriginalsAreRemovedAndOtherFilesStay() throws Exception {
		String project = UUID.randomUUID().toString();
		Path old = file("research-images/" + project + "/old", 8 * DAY);
		Path recent = file("research-images/" + project + "/recent", DAY);
		Path memoImage = file("images/" + project + "/old.png", 8 * DAY);
		Path material = file("files/" + project + "/old.pdf", 8 * DAY);
		Path staged = file("staging/" + project, 8 * DAY);
		// 링크와 링크된 폴더 안의 파일은 원본이 아니라 지우지 않는다
		Path link = Files.createSymbolicLink(storage.path("research-images/" + project + "/link"), memoImage);
		Path linkedFolder = Files.createSymbolicLink(storage.path("research-images/" + UUID.randomUUID()), material.getParent());
		try {
			for (int round = 0; cleanup.run() > 0 && round < 10000; round++) {
			}

			assertThat(old).doesNotExist();
			assertThat(recent).exists();
			assertThat(memoImage).exists();
			assertThat(material).exists();
			assertThat(staged).exists();
			assertThat(Files.isSymbolicLink(link)).isTrue();
			assertThat(Files.isSymbolicLink(linkedFolder)).isTrue();
		}
		finally {
			Files.deleteIfExists(link);
			Files.deleteIfExists(linkedFolder);
		}
	}

	private Path file(String key, long age) throws Exception {
		Path path = storage.path(key);
		Files.createDirectories(path.getParent());
		Files.write(path, bytes());
		Files.setLastModifiedTime(path, FileTime.from(Instant.now().minusSeconds(age)));
		return path;
	}

	private String session(long expiresIn) {
		String id = UUID.randomUUID().toString();
		jdbc.sql("""
				INSERT INTO auth_sessions (id, token_hash, csrf_hash, state, expires_at)
				VALUES (UUID_TO_BIN(?), ?, ?, 'anonymous', DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND))
				""").params(id, bytes(), bytes(), expiresIn).update();
		return id;
	}

	private String challenge(String session, long expiresIn) {
		String id = UUID.randomUUID().toString();
		jdbc.sql("""
				INSERT INTO auth_challenges (id, email_normalized, purpose, session_id, code_hash, state, expires_at)
				VALUES (UUID_TO_BIN(?), 'cleanup@example.com', 'login', UUID_TO_BIN(?), ?, 'pending',
				        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND))
				""").params(id, session, bytes(), expiresIn).update();
		return id;
	}

	private String transaction(String session, long expiresIn) {
		String id = UUID.randomUUID().toString();
		jdbc.sql("""
				INSERT INTO auth_transactions (id, session_id, type, provider, secret_hash, payload, expires_at)
				VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'oauth', 'google', ?, JSON_OBJECT(),
				        DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND))
				""").params(id, session, bytes(), expiresIn).update();
		return id;
	}

	private String idempotency(long expiresIn) {
		String id = UUID.randomUUID().toString();
		jdbc.sql("""
				INSERT INTO idempotency_records (id, actor_scope, route_key, key_hash, request_hash, state, expires_at)
				VALUES (UUID_TO_BIN(?), 'cleanup', 'cleanup', ?, ?, 'succeeded', DATE_ADD(NOW(6), INTERVAL ? SECOND))
				""").params(id, bytes(), bytes(), expiresIn).update();
		return id;
	}

	private byte[] bucket(long startedAgo) {
		byte[] hash = bytes();
		jdbc.sql("""
				INSERT INTO auth_rate_limits (bucket_hash, window_started_at, requests)
				VALUES (?, DATE_ADD(UTC_TIMESTAMP(6), INTERVAL ? SECOND), 1)
				""").params(hash, startedAgo).update();
		return hash;
	}

	private int count(String table, String column, String id) {
		return jdbc.sql("SELECT COUNT(*) FROM " + table + " WHERE " + column + " = UUID_TO_BIN(?)")
			.param(id)
			.query(Integer.class)
			.single();
	}

	private int buckets(byte[] hash) {
		return jdbc.sql("SELECT COUNT(*) FROM auth_rate_limits WHERE bucket_hash = ?").param(hash).query(Integer.class).single();
	}

	private byte[] bytes() {
		byte[] value = new byte[32];
		random.nextBytes(value);
		return value;
	}
}
