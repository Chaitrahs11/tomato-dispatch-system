package com.tomato.dispatch.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.Locale;
import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class GroqSupportAssistantTests {

	private final SupportOrderFacts facts = new SupportOrderFacts("READY", "SUCCEEDED", false, "AWAITING_RIDER");
	private MockRestServiceServer server;
	private GroqSupportAssistant assistant;

	@BeforeEach
	void setup() {
		RestClient.Builder builder = RestClient.builder();
		server = MockRestServiceServer.bindTo(builder).build();
		assistant = new GroqSupportAssistant(builder.build(), "test-token", "test-model");
	}

	@Test
	void callsAuthorizedToolAndAnswersWithMinimalFacts() {
		server.expect(requestTo("https://api.groq.com/openai/v1/chat/completions"))
				.andExpect(header("Authorization", "Bearer test-token"))
				.andExpect(jsonPath("$.model").value("test-model"))
				.andExpect(jsonPath("$.tool_choice").value("required"))
				.andExpect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andRespond(withSuccess("""
						{"choices":[{"message":{"content":null,"tool_calls":[
						  {"id":"call-1","type":"function",
						   "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}}]}
						""", MediaType.APPLICATION_JSON));
		server.expect(jsonPath("$.tool_choice").value("none"))
				.andExpect(jsonPath("$.messages[2].tool_calls[0].function.arguments").value("{}"))
				.andExpect(jsonPath("$.messages[3].tool_call_id").value("call-1"))
				.andExpect(content().string(org.hamcrest.Matchers.containsString("Order status: READY")))
				.andExpect(content().string(org.hamcrest.Matchers.not(
						org.hamcrest.Matchers.containsString("order_id"))))
				.andRespond(withSuccess("""
						{"choices":[{"message":{"content":"Your order is ready."}}]}
						""", MediaType.APPLICATION_JSON));
		AtomicInteger calls = new AtomicInteger();
		var result = assistant.answer("ORDER_STATUS", () -> {
			calls.incrementAndGet();
			return facts;
		});
		assertEquals(1, calls.get());
		assertTrue(result.isPresent());
		assertEquals("Your order is ready.", result.orElseThrow().text());
		assertEquals(facts, result.orElseThrow().facts());
		server.verify();
	}

	@Test
	void rejectsUnauthorizedToolWithoutReadingFacts() {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"choices":[{"message":{"tool_calls":[
						  {"id":"call-1","type":"function",
						   "function":{"name":"other_tool","arguments":"{}"}}]}}]}
						""", MediaType.APPLICATION_JSON));
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(0, calls.get());
		server.verify();
	}

	@Test
	void fallsBackWithoutLoggingProviderDetails(CapturedOutput output) {
		server.expect(jsonPath("$.model").value("test-model"))
				.andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS).body("private-provider-details"));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("HTTP 429"));
		assertFalse(output.getOut().contains("private-provider-details"));
		assertFalse(output.getOut().contains("test-token"));
		server.verify();
	}

	@Test
	void doesNotCallProviderWithoutToken() {
		var unconfigured = new GroqSupportAssistant(RestClient.create(), "", "test-model");
		assertFalse(unconfigured.isConfigured());
		assertTrue(unconfigured.answer("GENERAL", () -> facts).isEmpty());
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
}
