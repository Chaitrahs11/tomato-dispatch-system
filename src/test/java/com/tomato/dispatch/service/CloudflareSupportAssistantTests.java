package com.tomato.dispatch.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.content;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.jsonPath;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

import java.util.concurrent.atomic.AtomicInteger;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.extension.ExtendWith;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.boot.test.system.CapturedOutput;
import org.springframework.boot.test.system.OutputCaptureExtension;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestClient;

@ExtendWith(OutputCaptureExtension.class)
class CloudflareSupportAssistantTests {

	private MockRestServiceServer server;
	private CloudflareSupportAssistant assistant;
	private final SupportOrderFacts facts = new SupportOrderFacts("READY", "SUCCEEDED", false, "AWAITING_RIDER");

	@BeforeEach
	void setup() {
		RestClient.Builder builder = RestClient.builder();
		server = MockRestServiceServer.bindTo(builder).build();
		assistant = new CloudflareSupportAssistant(builder.build(), "test-account", "test-token", "test-model");
	}

	@Test
	void callsOnlyAllowedToolAndSendsMinimalFacts() {
		server.expect(jsonPath("$.messages[1].content").value(
						"Request category: ORDER_STATUS. Call get_authorized_order_facts before answering."))
				.andExpect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andRespond(withSuccess("""
						{"success":true,"result":{"tool_calls":[{"id":"call-1","type":"function",
						  "function":{"name":"get_authorized_order_facts","arguments":{}}}]}}
						""", MediaType.APPLICATION_JSON));
		server.expect(jsonPath("$.messages[3].tool_call_id").value("call-1"))
				.andExpect(content().string(org.hamcrest.Matchers.containsString("Order status: READY")))
				.andExpect(content().string(org.hamcrest.Matchers.not(
						org.hamcrest.Matchers.containsString("order_id"))))
				.andRespond(withSuccess("""
						{"success":true,"result":{"response":"Your order is ready."}}
						""", MediaType.APPLICATION_JSON));

		var answer = assistant.answer("ORDER_STATUS", () -> facts);
		assertTrue(answer.isPresent());
		assertEquals("Your order is ready.", answer.orElseThrow().text());
		assertEquals(facts, answer.orElseThrow().facts());
		server.verify();
	}

	@Test
	@EnabledIfEnvironmentVariable(named = "TOMATO_CLOUDFLARE_LIVE_TEST", matches = "true")
	void callsCloudflareWithSyntheticFacts() {
		String accountId = System.getenv("CLOUDFLARE_ACCOUNT_ID");
		String token = System.getenv("CLOUDFLARE_API_TOKEN");
		assertTrue(accountId != null && !accountId.isBlank(), "Cloudflare account ID is required");
		assertTrue(token != null && !token.isBlank(), "Cloudflare API token is required");
		var liveAssistant = new CloudflareSupportAssistant(RestClient.create(), accountId, token,
				"@cf/ibm-granite/granite-4.0-h-micro");
		AtomicInteger calls = new AtomicInteger();
		var answer = liveAssistant.answer("ORDER_STATUS", () -> {
			calls.incrementAndGet();
			return facts;
		});
		assertEquals(1, calls.get(), "The model must request the authorized facts tool");
		assertTrue(answer.isPresent(), "Cloudflare must return a support answer");
		assertEquals(facts, answer.orElseThrow().facts());
	}

	@Test
	void logsOnlyAllowlistedProviderErrorDetails(CapturedOutput output) {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[{"message":{"tool_calls":[
						  {"id":"call-1","type":"function",
						  "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}}]}}
						""", MediaType.APPLICATION_JSON));
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withStatus(HttpStatus.BAD_REQUEST).contentType(MediaType.APPLICATION_JSON).body("""
						{"errors":[{"code":1234,"message":"Invalid tool_calls: missing content private-secret"}]}
						"""));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("provider codes=[1234]"));
		assertTrue(output.getOut().contains("recognized terms=[invalid, tool_calls, missing, content]"));
		assertFalse(output.getOut().contains("private-secret"));
		assertFalse(output.getOut().contains("test-token"));
		server.verify();
	}

	@Test
	void readsToolCallAndAnswerFromSingleChoice() {
		server.expect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[{"message":{"role":"assistant",
						  "content":null,"tool_calls":[{"id":"call-1","type":"function",
						  "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}}]}}
						""", MediaType.APPLICATION_JSON));
		server.expect(jsonPath("$.messages[2].tool_calls[0].function.arguments").value("{}"))
				.andExpect(jsonPath("$.messages[3].tool_call_id").value("call-1"))
				.andExpect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andExpect(content().string(org.hamcrest.Matchers.containsString("Order status: READY")))
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[{"message":{"role":"assistant",
						  "content":"Your order is ready."}}]}}
						""", MediaType.APPLICATION_JSON));

		var answer = assistant.answer("ORDER_STATUS", () -> facts);
		assertTrue(answer.isPresent());
		assertEquals("Your order is ready.", answer.orElseThrow().text());
		server.verify();
	}

	@Test
	void logsWhichRequestFailedWithoutLoggingProviderDetails(CapturedOutput output) {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[{"message":{"tool_calls":[
						  {"id":"call-1","type":"function",
						  "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}}]}}
						""", MediaType.APPLICATION_JSON));
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withStatus(HttpStatus.BAD_REQUEST).body("private-provider-details"));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("answer request returned HTTP 400"));
		assertFalse(output.getOut().contains("private-provider-details"));
		assertFalse(output.getOut().contains("test-token"));
		server.verify();
	}

	@Test
	void refusesUnexpectedToolInChoice() {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[{"message":{"tool_calls":[
						  {"id":"call-1","type":"function",
						  "function":{"name":"other_tool","arguments":"{}"}}]}}]}}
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
	void rejectsMultipleChoicesInsteadOfChoosingAnAmbiguousToolCall() {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"success":true,"result":{"choices":[
						  {"message":{"tool_calls":[{"id":"call-1","type":"function",
						    "function":{"name":"get_authorized_order_facts","arguments":"{}"}}]}},
						  {"message":{"tool_calls":[{"id":"call-2","type":"function",
						    "function":{"name":"other_tool","arguments":"{}"}}]}}]}}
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
	void refusesUnexpectedToolAndFallsBackOnProviderFailure() {
		server.expect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andRespond(withSuccess("""
						{"success":true,"result":{"tool_calls":[{"id":"call-1","type":"function",
						  "function":{"name":"other_tool","arguments":{}}}]}}
						""", MediaType.APPLICATION_JSON));
		AtomicInteger calls = new AtomicInteger();
		assertTrue(assistant.answer("GENERAL", () -> {
			calls.incrementAndGet();
			return facts;
		}).isEmpty());
		assertEquals(0, calls.get());
		server.verify();

		server.reset();
		server.expect(jsonPath("$.messages[1].content").exists())
				.andRespond(withStatus(HttpStatus.TOO_MANY_REQUESTS));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		server.verify();
	}

	@Test
	void doesNotCallProviderWithoutCredentials() {
		CloudflareSupportAssistant unconfigured =
				new CloudflareSupportAssistant(RestClient.create(), "", "", "test-model");
		assertFalse(unconfigured.isConfigured());
		assertTrue(unconfigured.answer("GENERAL", () -> facts).isEmpty());
	}

	@Test
	void logsSafeReasonWhenModelDoesNotCallATool(CapturedOutput output) {
		server.expect(jsonPath("$.tools[0].function.name").value("get_authorized_order_facts"))
				.andRespond(withSuccess("""
						{"success":true,"result":{"response":"private-model-text",
						  "choices":[{"content":"private-choice-text"}],
						  "private-field-name":"private-field-value"}}
						""", MediaType.APPLICATION_JSON));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("response=present, tool_calls=missing-or-null"));
		assertTrue(output.getOut().contains("recognized extra fields={choices=ARRAY}, other field count=1"));
		assertFalse(output.getOut().contains("private-model-text"));
		assertFalse(output.getOut().contains("private-choice-text"));
		assertFalse(output.getOut().contains("private-field-name"));
		assertFalse(output.getOut().contains("private-field-value"));
		assertFalse(output.getOut().contains("test-token"));
		server.verify();
	}

	@Test
	void logsNullAndEmptyResponseShapes(CapturedOutput output) {
		server.expect(jsonPath("$.tools[0].function.name").exists())
				.andRespond(withSuccess("""
						{"success":true,"result":{"response":"","tool_calls":[]}}
						""", MediaType.APPLICATION_JSON));
		assertTrue(assistant.answer("GENERAL", () -> facts).isEmpty());
		assertTrue(output.getOut().contains("response=blank, tool_calls=empty"));
		server.verify();
	}
}
