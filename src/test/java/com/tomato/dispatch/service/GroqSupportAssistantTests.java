package com.tomato.dispatch.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Queue;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

import com.sun.net.httpserver.HttpServer;
import com.tomato.dispatch.dto.SupportAskRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.jdbc.autoconfigure.DataSourceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@ExtendWith(OutputCaptureExtension.class)
class GroqSupportAssistantTests {

	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final String TOOL_RESPONSE = """
			{"id":"chatcmpl-mock","object":"chat.completion","created":1,"model":"test-model",
			 "choices":[{"index":0,"finish_reason":"tool_calls","message":{"role":"assistant",
			   "content":null,"reasoning":"synthetic reasoning","tool_calls":[{"id":"call-1","type":"function",
			   "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}}]}
			""";
	private static final String FINAL_RESPONSE = """
			{"id":"chatcmpl-mock","object":"chat.completion","created":1,"model":"test-model",
			 "choices":[{"index":0,"finish_reason":"stop",
			   "message":{"role":"assistant","content":"Your order is ready."}}]}
			""";

	private final SupportOrderFacts facts = new SupportOrderFacts("READY", "SUCCEEDED", false, "AWAITING_RIDER");
	private final List<JsonNode> requests = new ArrayList<>();
	private final List<String> authorizationHeaders = new ArrayList<>();
	private final Queue<Reply> replies = new ArrayDeque<>();
	private HttpServer server;
	private GroqSupportAssistant assistant;

	@BeforeEach
	void setup() throws Exception {
		server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
		server.createContext("/v1/chat/completions", exchange -> {
			try (exchange) {
				requests.add(MAPPER.readTree(exchange.getRequestBody()));
				authorizationHeaders.add(exchange.getRequestHeaders().getFirst("Authorization"));
				Reply reply = replies.remove();
				byte[] body = reply.body().getBytes(StandardCharsets.UTF_8);
				exchange.getResponseHeaders().set("Content-Type", "application/json");
				exchange.sendResponseHeaders(reply.status(), body.length);
				exchange.getResponseBody().write(body);
			}
		});
		server.start();
		assistant = new GroqSupportAssistant("http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
				"test-token", "test-model");
	}

	@AfterEach
	void stop() {
		server.stop(0);
	}

	@Test
	void callsAuthorizedToolAndAnswersWithMinimalFacts() {
		reply(200, TOOL_RESPONSE);
		reply(200, FINAL_RESPONSE);
		AtomicInteger calls = new AtomicInteger();
		var result = assistant.answer("ORDER_STATUS", () -> {
			calls.incrementAndGet();
			return facts;
		});

		assertEquals(1, calls.get());
		assertEquals("Your order is ready.", result.orElseThrow().text());
		assertEquals(facts, result.orElseThrow().facts());
		assertEquals(2, requests.size());
		assertEquals("Bearer test-token", authorizationHeaders.get(0));
		assertEquals("test-model", requests.get(0).path("model").asString());
		assertEquals("get_authorized_order_facts",
				requests.get(0).path("tools").get(0).path("function").path("name").asString());
		assertFalse(requests.get(1).path("messages").get(2).has("reasoning_content"));
		assertEquals("call-1", requests.get(1).path("messages").get(3).path("tool_call_id").asString());
		assertTrue(requests.get(1).path("messages").toString().contains("Order status: READY"));
		assertFalse(requests.get(1).toString().contains("order_id"));
	}

	@Test
	void supportServiceReturnsAiAnswerFromAuthorizedOrder() {
		reply(200, TOOL_RESPONSE);
		reply(200, FINAL_RESPONSE);
		UUID customerId = UUID.randomUUID();
		UUID orderId = UUID.randomUUID();
		var service = supportService(customerId, orderId);
		var jwt = Jwt.withTokenValue("test").header("alg", "none").subject(customerId.toString()).build();

		var result = service.ask(jwt, new SupportAskRequest(orderId, "where is my order?"));
		assertEquals("AI", result.answerSource());
		assertEquals("Your order is ready.", result.answer());
		assertEquals("READY", result.data().get("status"));
		assertEquals(2, requests.size());
	}

	@Test
	void supportServiceReturnsRuleBasedFallbackWhenGroqFails() {
		reply(429, """
				{"error":{"message":"rate limited","type":"rate_limit_error"}}
				""");
		UUID customerId = UUID.randomUUID();
		UUID orderId = UUID.randomUUID();
		var service = supportService(customerId, orderId);
		var jwt = Jwt.withTokenValue("test").header("alg", "none").subject(customerId.toString()).build();

		var result = service.ask(jwt, new SupportAskRequest(orderId, "where is my order?"));
		assertEquals("RULE_BASED_FALLBACK", result.answerSource());
		assertEquals("Your order is ready and is awaiting rider dispatch.", result.answer());
		assertEquals(1, requests.size());
	}

	@Test
	void rejectsUnauthorizedToolWithoutReadingFacts() {
		reply(200, TOOL_RESPONSE.replace("get_authorized_order_facts", "other_tool"));
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(0, calls.get());
		assertEquals(1, requests.size());
	}

	@Test
	void rejectsToolArgumentsWithoutReadingFacts() {
		reply(200, TOOL_RESPONSE.replace("\"arguments\":\"{}\"", "\"arguments\":\"{\\\"order_id\\\":1}\""));
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(0, calls.get());
		assertEquals(1, requests.size());
	}

	@Test
	void rejectsAnswerThatDoesNotCallTool() {
		reply(200, FINAL_RESPONSE);
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(0, calls.get());
	}

	@Test
	void doesNotExecuteAdditionalToolRequests() {
		reply(200, TOOL_RESPONSE);
		reply(200, TOOL_RESPONSE);
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(1, calls.get());
		assertEquals(2, requests.size());
	}

	@Test
	void fallsBackWithoutLoggingProviderDetails(CapturedOutput output) {
		reply(429, """
				{"error":{"message":"private-provider-details test-token","type":"rate_limit_error"}}
				""");
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("HTTP 429"));
		assertFalse(output.getOut().contains("private-provider-details"));
		assertFalse(output.getOut().contains("test-token"));
	}

	@Test
	void fallsBackWhenFollowUpFails(CapturedOutput output) {
		reply(200, TOOL_RESPONSE);
		reply(400, """
				{"error":{"message":"private-provider-details test-token","type":"invalid_request_error"}}
				""");
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(1, calls.get());
		assertEquals(2, requests.size());
		assertTrue(output.getOut().contains("HTTP 400"));
		assertFalse(output.getOut().contains("private-provider-details"));
		assertFalse(output.getOut().contains("test-token"));
	}

	@Test
	void fallsBackForInvalidHeaderCharactersWithoutLoggingToken(CapturedOutput output) {
		var invalidToken = new GroqSupportAssistant("http://127.0.0.1:" + server.getAddress().getPort() + "/v1",
				"\u0016private-token", "test-model");
		assertTrue(invalidToken.isConfigured());
		assertTrue(invalidToken.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(requests.isEmpty());
		assertFalse(output.getOut().contains("private-token"));
	}

	@Test
	void propagatesFailureReadingAuthorizedFacts() {
		reply(200, TOOL_RESPONSE);
		var failure = new IllegalStateException("database failure");
		assertSame(failure, assertThrows(IllegalStateException.class,
				() -> assistant.answer("GENERAL", () -> { throw failure; })));
		assertEquals(1, requests.size());
	}

	@Test
	void doesNotCallProviderWithoutToken() {
		var unconfigured = new GroqSupportAssistant("", "test-model");
		assertFalse(unconfigured.isConfigured());
		assertTrue(unconfigured.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(requests.isEmpty());
	}

	@Test
	void springAiStarterDoesNotRequireAnOpenAiKey(CapturedOutput output) {
		new ApplicationContextRunner().withUserConfiguration(WithoutDatabase.class, GroqSupportAssistant.class,
				SupportService.class)
				.withBean(JdbcTemplate.class, () -> mock(JdbcTemplate.class))
				.withPropertyValues("spring.ai.openai.api-key=", "tomato.ai.groq.api-token=")
				.run(context -> {
					assertNull(context.getStartupFailure());
					assertTrue(context.getBeansOfType(ChatModel.class).isEmpty());
					assertNotNull(context.getBean(SupportService.class));
				});
		assertFalse(output.getOut().contains("Failed to introspect meta-annotation"));
	}

	@Test
	@EnabledIfEnvironmentVariable(named = "TOMATO_GROQ_LIVE_TEST", matches = "true")
	void callsGroqWithSyntheticFacts() {
		String token = System.getenv("GROQ_API_TOKEN");
		assertTrue(token != null && !token.isBlank(), "Groq API token is required");
		String model = System.getenv().getOrDefault("GROQ_AI_MODEL", "openai/gpt-oss-120b");
		var liveAssistant = new GroqSupportAssistant(token, model);
		AtomicInteger calls = new AtomicInteger();
		var result = liveAssistant.answer("ORDER_STATUS", () -> {
			calls.incrementAndGet();
			return facts;
		});
		assertEquals(1, calls.get(), "The model must request the authorized facts tool");
		assertTrue(result.isPresent(), "Groq must return a support answer");
		assertEquals(facts, result.orElseThrow().facts());
		assertTrue(result.orElseThrow().text().toLowerCase(Locale.ROOT).contains("ready"),
				"The answer must report the synthetic order's ready status");
	}

	private void reply(int status, String body) {
		replies.add(new Reply(status, body));
	}

	private SupportService supportService(UUID customerId, UUID orderId) {
		var jdbc = mock(JdbcTemplate.class);
		Map<String, Object> authorization = new HashMap<>();
		authorization.put("customer_id", customerId);
		authorization.put("rider_id", null);
		Map<String, Object> order = new HashMap<>();
		order.put("status", "READY");
		order.put("payment_status", "SUCCEEDED");
		order.put("rider_id", null);
		order.put("updated_at", Timestamp.from(Instant.now()));
		when(jdbc.queryForMap(anyString(), eq(orderId))).thenReturn(authorization).thenReturn(order);
		return new SupportService(jdbc, assistant);
	}

	private record Reply(int status, String body) {
	}

	@Configuration(proxyBeanMethods = false)
	@EnableAutoConfiguration(exclude = DataSourceAutoConfiguration.class)
	static class WithoutDatabase {
	}
}
