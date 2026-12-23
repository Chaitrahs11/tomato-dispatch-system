package com.tomato.dispatch.service;

import java.net.URI;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.TreeMap;
import java.util.function.Supplier;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import com.fasterxml.jackson.annotation.JsonAnySetter;
import com.fasterxml.jackson.annotation.JsonProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.stereotype.Service;
import org.springframework.web.client.RestClient;
import org.springframework.web.client.RestClientException;
import org.springframework.web.client.RestClientResponseException;

import tools.jackson.databind.JsonNode;

@Service
public class CloudflareSupportAssistant {

	private static final Logger log = LoggerFactory.getLogger(CloudflareSupportAssistant.class);
	private static final Set<String> ERROR_TERMS = Set.of(
			"argument", "arguments", "array", "assistant", "content", "expected", "function",
			"invalid", "message", "messages", "missing", "model", "must", "null", "object",
			"required", "role", "string", "tool", "tool_call", "tool_calls", "tool_call_id",
			"tool_choice", "tools", "unexpected", "unsupported");
	private static final Pattern ERROR_WORD = Pattern.compile("[a-z_]+");
	private static final String SYSTEM_PROMPT = """
			You are a concise order-support assistant. Use only the supplied status, payment status,
			rider assignment and delay reason. Do not invent a location, ETA, event or cause.
			If the facts do not answer the request, say what is unknown and direct the customer
			to live tracking or support. Never ask for personal or payment details.
			""";

	private final RestClient client;
	private final String accountId;
	private final String apiToken;
	private final String model;

	@Autowired
	public CloudflareSupportAssistant(
			@Value("${tomato.ai.cloudflare.account-id:}") String accountId,
			@Value("${tomato.ai.cloudflare.api-token:}") String apiToken,
			@Value("${tomato.ai.cloudflare.model:@cf/ibm-granite/granite-4.0-h-micro}") String model) {
		this(RestClient.create(), accountId, apiToken, model);
	}

	CloudflareSupportAssistant(RestClient client, String accountId, String apiToken, String model) {
		this.client = client;
		this.accountId = accountId;
		this.apiToken = apiToken;
		this.model = model;
	}

	public boolean isConfigured() {
		return !accountId.isBlank() && !apiToken.isBlank();
	}

	public Optional<Answer> answer(String intent, Supplier<SupportOrderFacts> getAuthorizedOrderFacts) {
		if (!isConfigured()) {
			return Optional.empty();
		}
		try {
			List<Map<String, Object>> messages = List.of(
					Map.of("role", "system", "content", SYSTEM_PROMPT),
					Map.of("role", "user", "content",
							"Request category: " + intent
									+ ". Call get_authorized_order_facts before answering."));
			ApiResponse toolResponse = request(
					Map.of("messages", messages, "tools", List.of(orderFactsTool())), "tool request");
			List<ApiToolCall> toolCalls = toolResponse.result().tool_calls();
			if (toolCalls == null || toolCalls.isEmpty()) {
				throw new CloudflareAiException("Model returned no tool calls; "
						+ toolResponse.result().safeShape());
			}
			if (toolCalls.size() != 1) {
				throw new CloudflareAiException("Model returned an unexpected number of tool calls");
			}
			ApiToolCall toolCall = toolCalls.get(0);
			if (toolCall == null || toolCall.function() == null) {
				throw new CloudflareAiException("Model tool call did not contain a nested function");
			}
			if (!"get_authorized_order_facts".equals(toolCall.function().name())) {
				throw new CloudflareAiException("Model requested an unauthorized tool");
			}
			if (toolCall.id() == null || toolCall.id().isBlank()) {
				throw new CloudflareAiException("Model returned a tool call without an ID");
			}
			SupportOrderFacts facts = getAuthorizedOrderFacts.get();
			String factsMessage = "Request category: " + intent
					+ "\nOrder status: " + facts.status()
					+ "\nPayment status: " + facts.paymentStatus()
					+ "\nRider assigned: " + facts.riderAssigned()
					+ "\nDelay reason: " + facts.delayReason();
			ApiResponse answerResponse = request(Map.of("messages", List.of(
					Map.of("role", "system", "content", SYSTEM_PROMPT),
					Map.of("role", "user", "content",
							"Request category: " + intent + ". Answer using the authorized order facts."),
					Map.of("role", "assistant", "tool_calls", List.of(toolCall)),
					Map.of("role", "tool", "tool_call_id", toolCall.id(), "content", factsMessage)),
					"tools", List.of(orderFactsTool())), "answer request");
			String answer = answerResponse.result() == null ? null : answerResponse.result().response();
			if (answer == null || answer.isBlank()) {
				throw new CloudflareAiException("Model returned an empty support answer");
			}
			return Optional.of(new Answer(answer.trim(), facts));
		}
		catch (CloudflareAiException ex) {
			log.warn("Cloudflare Workers AI failed; using rule-based support answer ({})", ex.getMessage());
			return Optional.empty();
		}
		catch (RestClientException ex) {
			log.warn("Cloudflare Workers AI failed; using rule-based support answer ({})",
					ex.getClass().getSimpleName());
			return Optional.empty();
		}
	}

	private ApiResponse request(Map<String, Object> body, String phase) {
		URI endpoint = URI.create("https://api.cloudflare.com/client/v4/accounts/"
				+ accountId + "/ai/run/" + model);
		ApiResponse response;
		try {
			response = client.post()
					.uri(endpoint)
					.header("Authorization", "Bearer " + apiToken)
					.contentType(MediaType.APPLICATION_JSON)
					.body(body)
					.retrieve()
					.body(ApiResponse.class);
		}
		catch (RestClientResponseException ex) {
			throw new CloudflareAiException(phase + " returned HTTP " + ex.getStatusCode().value()
					+ "; " + safeProviderError(ex));
		}
		if (response == null) {
			throw new CloudflareAiException("Cloudflare Workers AI returned an empty response");
		}
		if (!response.success()) {
			throw new CloudflareAiException("Cloudflare Workers AI reported an unsuccessful response");
		}
		if (response.result() == null) {
			throw new CloudflareAiException("Cloudflare Workers AI response lacked a result");
		}
		return response;
	}

	private static String safeProviderError(RestClientResponseException ex) {
		try {
			ProviderErrorResponse response = ex.getResponseBodyAs(ProviderErrorResponse.class);
			if (response == null || response.errors() == null) {
				return "provider error details unavailable";
			}
			List<Integer> codes = new ArrayList<>();
			Set<String> terms = new LinkedHashSet<>();
			for (ProviderError error : response.errors().stream().limit(5).toList()) {
				if (error == null) {
					continue;
				}
				if (error.code() != null && error.code() >= 0 && error.code() <= 999999) {
					codes.add(error.code());
				}
				if (error.message() != null) {
					String message = error.message().substring(0, Math.min(error.message().length(), 4096))
							.toLowerCase(Locale.ROOT);
					Matcher matcher = ERROR_WORD.matcher(message);
					while (matcher.find()) {
						String word = matcher.group();
						if (ERROR_TERMS.contains(word)) {
							terms.add(word);
						}
					}
				}
			}
			return "provider codes=" + codes + ", recognized terms=" + terms;
		}
		catch (RestClientException | IllegalStateException ex2) {
			return "provider error details unavailable";
		}
	}

	private static Map<String, Object> orderFactsTool() {
		return Map.of(
				"type", "function",
				"function", Map.of(
						"name", "get_authorized_order_facts",
						"description", "Retrieve status, payment status, rider assignment and delay reason for the "
								+ "order already authorized by the application.",
						"parameters", Map.of(
								"type", "object",
								"properties", Map.of(),
								"required", List.of())));
	}

	public record Answer(String text, SupportOrderFacts facts) {
	}

	private record ApiResponse(boolean success, ApiResult result) {
	}

	private record ProviderErrorResponse(List<ProviderError> errors) {
	}

	private record ProviderError(Integer code, String message) {
	}

	private static final class ApiResult {

		private static final Set<String> KNOWN_FIELDS = Set.of(
				"choices", "output", "message", "messages", "content", "text", "usage",
				"errors", "finish_reason", "status", "result");

		private String response;
		private List<ApiToolCall> toolCalls;
		private List<ApiChoice> choices;
		private final Map<String, String> knownExtraFields = new TreeMap<>();
		private int unknownExtraFields;

		@JsonProperty("response")
		void setResponse(String response) {
			this.response = response;
		}

		@JsonProperty("tool_calls")
		void setToolCalls(List<ApiToolCall> toolCalls) {
			this.toolCalls = toolCalls;
		}

		@JsonProperty("choices")
		void setChoices(List<ApiChoice> choices) {
			this.choices = choices;
			knownExtraFields.put("choices", choices == null ? "NULL" : "ARRAY");
		}

		@JsonAnySetter
		void recordExtraField(String name, JsonNode value) {
			if (KNOWN_FIELDS.contains(name)) {
				knownExtraFields.put(name, value.getNodeType().name());
			}
			else {
				unknownExtraFields++;
			}
		}

		String response() {
			if (response != null && !response.isBlank()) {
				return response;
			}
			ApiMessage message = singleChoiceMessage();
			return message == null ? response : message.content();
		}

		List<ApiToolCall> tool_calls() {
			if (toolCalls != null && !toolCalls.isEmpty()) {
				return toolCalls;
			}
			ApiMessage message = singleChoiceMessage();
			return message == null ? toolCalls : message.tool_calls();
		}

		private ApiMessage singleChoiceMessage() {
			if (choices == null || choices.size() != 1 || choices.get(0) == null) {
				return null;
			}
			return choices.get(0).message();
		}

		String safeShape() {
			String responseState = response == null ? "missing-or-null" : response.isBlank() ? "blank" : "present";
			String toolCallsState = toolCalls == null ? "missing-or-null" : toolCalls.isEmpty() ? "empty" : "present";
			ApiMessage message = singleChoiceMessage();
			String choiceState = choices == null ? "missing-or-null" : choices.size() != 1 ? "not-single"
					: message == null ? "message-missing-or-null" : "message-present";
			String choiceToolCallsState = message == null || message.tool_calls() == null ? "missing-or-null"
					: message.tool_calls().isEmpty() ? "empty" : "present";
			return "response=" + responseState + ", tool_calls=" + toolCallsState
					+ ", recognized extra fields=" + knownExtraFields + ", other field count=" + unknownExtraFields
					+ ", choice=" + choiceState + ", choice tool_calls=" + choiceToolCallsState;
		}
	}

	private record ApiChoice(ApiMessage message) {
	}

	private record ApiMessage(String content, List<ApiToolCall> tool_calls) {
	}

	private record ApiToolCall(String id, String type, ApiToolFunction function) {
	}

	private record ApiToolFunction(String name, JsonNode arguments) {
	}

	private static final class CloudflareAiException extends RuntimeException {

		private CloudflareAiException(String message) {
			super(message);
		}
	}
}
