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

import com.sun.net.httpserver.HttpServer;

import tools.jackson.databind.ObjectMapper;

// 제공자 응답의 사용량을 실행 중인 작업 몫으로 모은다
class ProviderUsageTests {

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
		ProviderUsage.finish();
	}

	@Test
	void callsTokensAndSearchesAreSummedWhileCollecting() {
		ProviderUsage.start();
		reply.set(new String[] { "200", """
				{"status":"completed","usage":{"input_tokens":120,"output_tokens":30},"output":[
				{"type":"web_search_call","status":"completed"},{"type":"web_search_call","status":"completed"},
				{"type":"message","content":[{"type":"output_text","text":"{}"}]}]}""" });
		call();
		reply.set(new String[] { "500", "{}" });
		assertThatThrownBy(this::call).isInstanceOf(OpenAiResponsesClient.Failure.class);
		// 사용량이 없는 응답도 호출 수에만 더하고 처리는 같다
		reply.set(new String[] { "200", """
				{"status":"completed","output":[{"type":"message","content":[{"type":"output_text","text":"{}"}]}]}""" });
		call();
		assertThat(ProviderUsage.finish()).isEqualTo(new ProviderUsage.Totals(3, 120, 30, 2));
		// 모으는 중이 아니면 남기지 않는다
		call();
		assertThat(ProviderUsage.finish()).isEqualTo(new ProviderUsage.Totals(0, 0, 0, 0));
	}

	private void call() {
		client.generate(endpoint, "sk-test", client.structuredRequest("test-model", "지시", "입력", 100, "result",
				"{\"type\":\"object\"}"));
	}

}
