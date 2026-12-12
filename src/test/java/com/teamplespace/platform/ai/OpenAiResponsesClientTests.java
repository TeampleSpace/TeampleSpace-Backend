package com.teamplespace.platform.ai;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.net.InetSocketAddress;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicReference;

import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

// 제공자 실패 원인은 로그에 남기고 키와 요청, 제공자 메시지는 남기지 않는다
@ExtendWith(OutputCaptureExtension.class)
class OpenAiResponsesClientTests {

	private static final String KEY = "sk-test-key-not-for-logs";

	private final ObjectMapper json = new ObjectMapper();

	private final OpenAiResponsesClient client = new OpenAiResponsesClient(json);

	private final AtomicReference<String[]> reply = new AtomicReference<>();

	private HttpServer server;

	private URI endpoint;

	@BeforeEach
	void start() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/responses", exchange -> {
			exchange.getRequestBody().readAllBytes();
			byte[] body = reply.get()[1].getBytes(StandardCharsets.UTF_8);
			exchange.getResponseHeaders().add("Content-Type", "application/json");
			exchange.sendResponseHeaders(Integer.parseInt(reply.get()[0]), body.length);
			exchange.getResponseBody().write(body);
			exchange.close();
		});
		server.start();
		endpoint = URI.create("http://127.0.0.1:" + server.getAddress().getPort() + "/v1/responses");
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	@Test
	void providerErrorLogsStatusAndKindOnly(CapturedOutput output) {
		reply.set(new String[] { "401", """
				{"error":{"message":"Incorrect API key provided: sk-abc","type":"invalid_request_error","code":"invalid_api_key"}}""" });
		assertThatThrownBy(() -> call("비밀 자료 원문")).isInstanceOfSatisfying(OpenAiResponsesClient.Failure.class,
				failure -> assertThat(failure.retryable()).isFalse());

		reply.set(new String[] { "429", """
				{"error":{"message":"You exceeded your current quota","type":"insufficient_quota","code":"insufficient_quota"}}""" });
		assertThatThrownBy(() -> call("비밀 자료 원문")).isInstanceOfSatisfying(OpenAiResponsesClient.Failure.class,
				failure -> assertThat(failure.retryable()).isTrue());

		assertThat(output.getOut()).contains("401").contains("invalid_request_error").contains("invalid_api_key")
			.contains("429").contains("insufficient_quota")
			.doesNotContain("Incorrect").doesNotContain("sk-abc").doesNotContain(KEY).doesNotContain("비밀 자료 원문");
	}

	@Test
	void unusableResultLogsTheProviderStatus(CapturedOutput output) {
		reply.set(new String[] { "200", """
				{"status":"incomplete","incomplete_details":{"reason":"max_output_tokens"},"output":[]}""" });
		assertThatThrownBy(() -> call("비밀 자료 원문")).isInstanceOfSatisfying(OpenAiResponsesClient.Failure.class,
				failure -> assertThat(failure.invalidResult()).isTrue());
		assertThat(output.getOut()).contains("incomplete").contains("max_output_tokens").doesNotContain("비밀 자료 원문");
	}

	@Test
	void connectionFailureLogsItsKind(CapturedOutput output) {
		server.stop(0);
		assertThatThrownBy(() -> call("비밀 자료 원문")).isInstanceOfSatisfying(OpenAiResponsesClient.Failure.class,
				failure -> assertThat(failure.retryable()).isTrue());
		assertThat(output.getOut()).contains("ConnectException").doesNotContain(KEY);
	}

	private void call(String input) {
		client.generate(endpoint, KEY, client.structuredRequest("test-model", "지시", input, 100, "result", "{\"type\":\"object\"}"));
	}

}
