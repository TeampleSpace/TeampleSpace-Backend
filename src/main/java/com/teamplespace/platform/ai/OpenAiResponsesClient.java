package com.teamplespace.platform.ai;

import java.io.IOException;
import java.net.URI;
import java.time.Duration;

import org.apache.hc.client5.http.classic.methods.HttpPost;
import org.apache.hc.client5.http.config.ConnectionConfig;
import org.apache.hc.client5.http.config.RequestConfig;
import org.apache.hc.client5.http.impl.classic.CloseableHttpClient;
import org.apache.hc.client5.http.impl.classic.HttpClients;
import org.apache.hc.client5.http.impl.io.PoolingHttpClientConnectionManagerBuilder;
import org.apache.hc.core5.http.ClassicHttpResponse;
import org.apache.hc.core5.http.ContentType;
import org.apache.hc.core5.http.io.entity.StringEntity;
import org.apache.hc.core5.util.Timeout;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import jakarta.annotation.PreDestroy;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;
import tools.jackson.databind.node.ObjectNode;

@Component
public class OpenAiResponsesClient {

	public static final class Failure extends RuntimeException {
		private final boolean invalidResult;
		private final boolean retryable;

		private Failure(boolean invalidResult, boolean retryable) {
			this.invalidResult = invalidResult;
			this.retryable = retryable;
		}

		public boolean invalidResult() {
			return invalidResult;
		}

		public boolean retryable() {
			return retryable;
		}
	}

	private static final Logger log = LoggerFactory.getLogger(OpenAiResponsesClient.class);

	private static final int MAX_RESPONSE_BYTES = 256 * 1024;

	private final ObjectMapper json;
	private final CloseableHttpClient http;
	private final RequestConfig defaults = RequestConfig.custom().setConnectionRequestTimeout(Timeout.ofSeconds(5))
		.setResponseTimeout(Timeout.ofSeconds(40)).build();

	public OpenAiResponsesClient(ObjectMapper json) {
		this.json = json;
		var connections = PoolingHttpClientConnectionManagerBuilder.create()
			.setDefaultConnectionConfig(ConnectionConfig.custom().setConnectTimeout(Timeout.ofSeconds(5))
					.setSocketTimeout(Timeout.ofSeconds(40)).build())
			.build();
		http = HttpClients.custom().setConnectionManager(connections)
			.setDefaultRequestConfig(defaults)
			.disableRedirectHandling().disableAutomaticRetries().build();
	}

	public ObjectNode structuredRequest(String model, String instructions, String input, int outputTokens,
			String format, String schema) {
		var request = json.createObjectNode().put("model", model).put("instructions", instructions).put("input", input)
			.put("store", false).put("max_output_tokens", outputTokens);
		request.putObject("text").putObject("format").put("type", "json_schema").put("name", format).put("strict", true)
			.set("schema", json.readTree(schema));
		return request;
	}

	public JsonNode generate(URI endpoint, String apiKey, ObjectNode request) {
		return generate(endpoint, apiKey, request, null);
	}

	// 응답이 긴 요청은 기본 대기 시간보다 길게 기다린다
	public JsonNode generate(URI endpoint, String apiKey, ObjectNode request, Duration responseTimeout) {
		JsonNode response = response(endpoint, apiKey, request, responseTimeout);
		try {
			return output(response);
		}
		catch (JacksonException ex) {
			log.warn("AI 제공자 결과 글이 JSON이 아님");
			throw new Failure(true, false);
		}
	}

	// 출력 글 말고 응답 전체가 필요한 요청에 쓴다. 출력 글은 output으로 읽는다
	public JsonNode response(URI endpoint, String apiKey, ObjectNode request, Duration responseTimeout) {
		var post = new HttpPost(endpoint);
		if (responseTimeout != null) {
			post.setConfig(RequestConfig.copy(defaults).setResponseTimeout(Timeout.of(responseTimeout)).build());
		}
		post.setHeader("Authorization", "Bearer " + apiKey);
		post.setHeader("Accept", "application/json");
		post.setEntity(new StringEntity(json.writeValueAsString(request), ContentType.APPLICATION_JSON));
		// 실패한 호출도 호출 수에 넣는다
		ProviderUsage.record(1, 0, 0, 0);
		try {
			return http.execute(post, response -> {
				int status = response.getCode();
				if (status < 200 || status >= 300) {
					logProviderError(status, response);
					throw new Failure(false, status == 408 || status == 429 || status >= 500);
				}
				if (response.getEntity() == null) {
					log.warn("AI 제공자 응답 본문 없음");
					throw new Failure(true, false);
				}
				byte[] body = response.getEntity().getContent().readNBytes(MAX_RESPONSE_BYTES + 1);
				if (body.length > MAX_RESPONSE_BYTES) {
					log.warn("AI 제공자 응답이 너무 큼");
					throw new Failure(true, false);
				}
				JsonNode parsed = json.readTree(body);
				recordUsage(parsed);
				return parsed;
			});
		}
		catch (JacksonException ex) {
			log.warn("AI 제공자 응답이 JSON이 아님");
			throw new Failure(true, false);
		}
		catch (IOException ex) {
			log.warn("AI 제공자 연결 실패 {}", ex.getClass().getSimpleName());
			throw new Failure(false, true);
		}
	}

	// 토큰 수와 웹 검색 횟수만 읽는다. 사용량이 없는 응답은 0이다
	private static void recordUsage(JsonNode response) {
		long searches = 0;
		for (JsonNode item : response.path("output")) {
			if ("web_search_call".equals(item.path("type").asString(""))) {
				searches++;
			}
		}
		JsonNode usage = response.path("usage");
		ProviderUsage.record(0, usage.path("input_tokens").asLong(0), usage.path("output_tokens").asLong(0), searches);
	}

	// 오류 본문에서 종류와 코드만 남긴다. 메시지에는 키 일부나 요청 내용이 섞일 수 있어 남기지 않는다
	private void logProviderError(int status, ClassicHttpResponse response) {
		JsonNode error = null;
		try {
			if (response.getEntity() != null) {
				error = json.readTree(response.getEntity().getContent().readNBytes(16 * 1024)).path("error");
			}
		}
		catch (IOException | JacksonException ex) {
			// 본문을 못 읽어도 상태 코드는 남긴다
		}
		log.warn("AI 제공자 오류 응답 상태 {} 종류 {} 코드 {}", status, token(error, "type"), token(error, "code"));
	}

	private static String token(JsonNode node, String field) {
		String value = node == null ? "" : node.path(field).asString("");
		return value.matches("[A-Za-z0-9_.-]{1,64}") ? value : "없음";
	}

	public JsonNode output(JsonNode response) {
		if (response != null && "completed".equals(response.path("status").asString(""))) {
			for (JsonNode message : response.path("output")) {
				if ("message".equals(message.path("type").asString(""))
						&& !"commentary".equals(message.path("phase").asString(""))) {
					for (JsonNode part : message.path("content")) {
						if ("output_text".equals(part.path("type").asString("")) && part.path("text").isString()) {
							return json.readTree(part.path("text").asString());
						}
					}
				}
			}
		}
		log.warn("AI 제공자 응답에 결과가 없음 상태 {} 이유 {}", token(response, "status"),
				token(response == null ? null : response.path("incomplete_details"), "reason"));
		throw new Failure(true, false);
	}

	public static boolean validEndpoint(URI uri) {
		if (uri.getHost() == null || uri.getUserInfo() != null || uri.getQuery() != null || uri.getFragment() != null) {
			return false;
		}
		return "https".equals(uri.getScheme()) || ("http".equals(uri.getScheme()) && "127.0.0.1".equals(uri.getHost()));
	}

	@PreDestroy
	void destroy() throws IOException {
		http.close();
	}
}
