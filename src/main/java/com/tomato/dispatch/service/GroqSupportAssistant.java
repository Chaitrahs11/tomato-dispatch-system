package com.tomato.dispatch.service;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.function.Supplier;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;

@Service
public class GroqSupportAssistant implements SupportAssistant {

	private static final Logger log = LoggerFactory.getLogger(GroqSupportAssistant.class);
	private static final String ENDPOINT = "https://api.groq.com/openai/v1/chat/completions";

	private final RestClient client;
	private final String apiToken;
	private final String model;

	@Autowired
	public GroqSupportAssistant(@Value("${tomato.ai.groq.api-token:}") String apiToken,
			@Value("${tomato.ai.groq.model:openai/gpt-oss-120b}") String model) {
		this(createClient(), apiToken, model);
	}

	GroqSupportAssistant(RestClient client, String apiToken, String model) {
		this.client = client;
		this.apiToken = apiToken;
		this.model = model;
	}

	private static RestClient createClient() {
		SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
		factory.setConnectTimeout(5000);
		factory.setReadTimeout(30000);
		return RestClient.builder().requestFactory(factory).build();
	}

	@Override
	public boolean isConfigured() {
		return !apiToken.isBlank();
	}

	@Override
	public Optional<Answer> answer(String intent, Supplier<SupportOrderFacts> getAuthorizedOrderFacts) {
		if (!isConfigured()) {
			return Optional.empty();
		}
		try {
			Map<String, Object> system = Map.of("role", "system", "content", SupportAssistant.SYSTEM_PROMPT);
			Map<String, Object> user = Map.of("role", "user", "content",
					"Request category: " + intent + ". Call get_authorized_order_facts before answering.");
			ApiMessage first = request(Map.of("model", model, "messages", List.of(system, user),
					"tools", List.of(SupportAssistant.orderFactsTool()), "tool_choice", "required"), "tool request");
			if (first.tool_calls() == null || first.tool_calls().size() != 1) {
				throw new GroqAiException("Model did not request exactly one tool");
			}
			ApiToolCall toolCall = first.tool_calls().get(0);
			if (toolCall == null || !"function".equals(toolCall.type()) || toolCall.function() == null
					|| !"get_authorized_order_facts".equals(toolCall.function().name())) {
				throw new GroqAiException("Model requested an unauthorized or malformed tool");
			}
			if (toolCall.id() == null || toolCall.id().isBlank()) {
				throw new GroqAiException("Model returned a tool call without an ID");
			}
			SupportOrderFacts facts = getAuthorizedOrderFacts.get();
			Map<String, Object> assistantMessage = new LinkedHashMap<>();
			assistantMessage.put("role", "assistant");
			assistantMessage.put("content", first.content());
			assistantMessage.put("tool_calls", List.of(toolCall));
			Map<String, Object> toolMessage = Map.of("role", "tool", "tool_call_id", toolCall.id(),
					"content", SupportAssistant.factsMessage(intent, facts));
			ApiMessage second = request(Map.of("model", model,
					"messages", List.of(system, user, assistantMessage, toolMessage),
					"tools", List.of(SupportAssistant.orderFactsTool()), "tool_choice", "none"), "answer request");
			if (second.content() == null || second.content().isBlank()) {
				throw new GroqAiException("Model returned an empty support answer");
			}
			return Optional.of(new Answer(second.content().trim(), facts));
		}
		catch (GroqAiException ex) {
			log.warn("Groq AI failed; using rule-based support answer ({})", ex.getMessage());
			return Optional.empty();
		}
		catch (RestClientException ex) {
			log.warn("Groq AI failed; using rule-based support answer ({})", ex.getClass().getSimpleName());
			return Optional.empty();
		}
	}

	private ApiMessage request(Map<String, Object> body, String phase) {
		ApiResponse response;
		try {
			response = client.post().uri(ENDPOINT)
					.header("Authorization", "Bearer " + apiToken)
					.contentType(MediaType.APPLICATION_JSON)
					.body(body)
					.retrieve()
					.body(ApiResponse.class);
		}
		catch (RestClientResponseException ex) {
			throw new GroqAiException(phase + " returned HTTP " + ex.getStatusCode().value());
		}
		if (response == null || response.choices() == null || response.choices().size() != 1
				|| response.choices().get(0) == null || response.choices().get(0).message() == null) {
			throw new GroqAiException("Model returned an invalid response");
		}
		return response.choices().get(0).message();
	}

	private record ApiResponse(List<ApiChoice> choices) {
	}

	private record ApiChoice(ApiMessage message) {
	}

	private record ApiMessage(String content, List<ApiToolCall> tool_calls) {
	}

	private record ApiToolCall(String id, String type, ApiToolFunction function) {
	}

	private record ApiToolFunction(String name, JsonNode arguments) {
	}

	private static final class GroqAiException extends RuntimeException {

		private GroqAiException(String message) {
			super(message);
		}
	}
}
