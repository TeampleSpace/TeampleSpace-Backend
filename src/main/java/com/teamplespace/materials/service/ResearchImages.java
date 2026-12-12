package com.teamplespace.materials.service;

import java.io.ByteArrayInputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;

import com.teamplespace.materials.infra.FileStorage;
import com.teamplespace.materials.infra.LinkFetcher;
import com.teamplespace.materials.infra.OpenAiResearchClient.Image;

import tools.jackson.databind.JsonNode;

// 조사가 찾은 웹 이미지를 확인해 보관하고 자료로 저장할 때 프로젝트 이미지로 복사한다
// ponytail: 보관한 원본은 지우지 않는다. 쌓이면 오래된 것을 정리하는 일정 작업을 둔다
@Service
class ResearchImages {

	static final int MAX = 6;

	private final LinkFetcher fetcher;
	private final FileStorage storage;
	private final JdbcClient jdbc;

	ResearchImages(LinkFetcher fetcher, FileStorage storage, JdbcClient jdbc) {
		this.fetcher = fetcher;
		this.storage = storage;
		this.jdbc = jdbc;
	}

	// 작업 실행 중 트랜잭션 밖에서 부른다. 링크 자료와 같은 차단 규칙으로 가져와 내용이 이미지인 것만 남긴다
	List<Image> verify(UUID projectId, List<Image> candidates) {
		List<Image> kept = new ArrayList<>();
		for (Image image : candidates) {
			if (kept.size() == MAX) {
				break;
			}
			String key = key(projectId, image.url());
			try {
				var fetched = fetcher.fetchImage(image.url());
				storage.receive(key, new ByteArrayInputStream(fetched.bytes()), MaterialFileType.IMAGE_MAX_BYTES);
				if (MaterialFileType.image(storage.path(key)) != null) {
					kept.add(image);
					continue;
				}
			}
			catch (RuntimeException ex) {
				// 확인하지 못한 이미지는 빼고 조사는 계속한다
			}
			storage.delete(key);
		}
		return kept;
	}

	// 저장 트랜잭션에서 부른다. 확인할 때 받은 파일을 올린 이미지와 같은 형식과 10MB 상한으로 다시 확인해 복사한다
	// 이미지와 바로 다음 줄의 출처를 본문 조각으로 돌려주고 복사하지 못한 이미지는 뺀다
	String markdown(UUID projectId, JsonNode images) {
		StringBuilder text = new StringBuilder();
		for (JsonNode image : images) {
			String staged = key(projectId, image.path("url").asString(""));
			UUID fileId = UUID.randomUUID();
			String finalKey = null;
			MaterialFileType type;
			byte[] checksum;
			long size;
			// 파일 하나를 복사하지 못하면 그 이미지와 부분 파일만 빼고 저장은 계속한다
			try {
				type = storage.exists(staged) && storage.size(staged) <= MaterialFileType.IMAGE_MAX_BYTES
						? MaterialFileType.image(storage.path(staged)) : null;
				if (type == null) {
					continue;
				}
				finalKey = "images/" + projectId + "/" + fileId + "." + type.extension;
				storage.promote(staged, finalKey);
				checksum = storage.sha256(finalKey);
				size = storage.size(finalKey);
			}
			catch (RuntimeException ex) {
				if (finalKey != null) {
					try {
						storage.delete(finalKey);
					}
					catch (RuntimeException ignored) {
						// 지우지 못한 부분 파일은 어디에도 연결되지 않는다
					}
				}
				continue;
			}
			String copied = finalKey;
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCompletion(int completion) {
					if (completion == STATUS_ROLLED_BACK) storage.delete(copied);
				}
			});
			jdbc.sql("""
					INSERT INTO file_objects (id, project_id, purpose, bucket_key, checksum, mime_type, size_bytes, state,
					                          verified_at)
					VALUES (UUID_TO_BIN(?), UUID_TO_BIN(?), 'research_image', ?, ?, ?, ?, 'ready', UTC_TIMESTAMP(6))
					""")
				.params(fileId.toString(), projectId.toString(), copied, checksum, type.mime, size)
				.update();
			String alt = image.path("alt").asString("").replace("\\", "\\\\").replace("[", "\\[").replace("]", "\\]");
			text.append("![").append(alt).append("](").append(UploadService.imageUrl(projectId, fileId)).append(")\n\n")
				.append("이미지 출처: <").append(image.path("sourceUrl").asString("")).append(">\n\n");
		}
		return text.toString();
	}

	private static String key(UUID projectId, String url) {
		try {
			byte[] hash = MessageDigest.getInstance("SHA-256").digest(url.getBytes(StandardCharsets.UTF_8));
			return "research-images/" + projectId + "/" + HexFormat.of().formatHex(hash);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException(ex);
		}
	}
}
