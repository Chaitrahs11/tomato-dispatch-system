package com.tomato.dispatch.service;

import java.time.Duration;
import java.util.List;
import java.util.Optional;
import java.util.function.Supplier;

import com.openai.errors.OpenAIException;
import com.openai.errors.OpenAIServiceException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingManager;
import org.springframework.ai.openai.OpenAiChatModel;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.ai.support.ToolCallbacks;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.execution.ToolExecutionException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;
import tools.jackson.core.JacksonException;
import tools.jackson.databind.JsonNode;
import tools.jackson.databind.ObjectMapper;

@Service
public class GroqSupportAssistant implements SupportAssistant {

	private static final Logger log = LoggerFactory.getLogger(GroqSupportAssistant.class);
	private static final ObjectMapper MAPPER = new ObjectMapper();
	private static final String BASE_URL = "https://api.groq.com/openai/v1";
	private static final String TOOL_NAME = "get_authorized_order_facts";

	private final OpenAiChatModel chatModel;
	private final OpenAiChatOptions options;
	private final ToolCallingManager toolCallingManager = ToolCallingManager.builder()
			.resolutionFallbackEnabled(false).build();

	@Autowired
	public GroqSupportAssistant(@Value("${tomato.ai.groq.api-token:}") String apiToken,
			@Value("${tomato.ai.groq.model:openai/gpt-oss-120b}") String model) {
		this(BASE_URL, apiToken, model);
	}

	GroqSupportAssistant(String baseUrl, String apiToken, String model) {
		if (apiToken.isBlank()) {
			this.options = null;
			this.chatModel = null;
		}
		else {
			this.options = OpenAiChatOptions.builder().baseUrl(baseUrl).apiKey(apiToken).model(model)
					.timeout(Duration.ofSeconds(30)).maxRetries(0).replayReasoningContent(false).build();
			this.chatModel = OpenAiChatModel.builder().options(options).build();
		}
	}

	@Override
	public boolean isConfigured() {
		return chatModel != null;
	}

	@Override
	public Optional<Answer> answer(String intent, Supplier<SupportOrderFacts> getAuthorizedOrderFacts) {
		if (!isConfigured()) {
			return Optional.empty();
		}
		var tool = new AuthorizedFactsTool(intent);
		var requestOptions = options.mutate()
				.toolCallbacks(ToolCallbacks.from(tool)).build();
		var prompt = new Prompt(List.of(new SystemMessage(SYSTEM_PROMPT),
				new UserMessage("Request category: " + intent
						+ ". Call get_authorized_order_facts before answering.")), requestOptions);
		try {
			ChatResponse first = request(prompt);
			AssistantMessage message = singleMessage(first);
			validateToolCall(message);

			SupportOrderFacts facts = getAuthorizedOrderFacts.get();
			tool.setFacts(facts);
			var execution = toolCallingManager.executeToolCalls(prompt, first);
			ChatResponse second = request(new Prompt(execution.conversationHistory(), requestOptions));
			AssistantMessage answer = singleMessage(second);
			if (answer.hasToolCalls() || answer.getText() == null || answer.getText().isBlank()) {
				throw new InvalidProviderResponse("Model returned no final answer");
			}
			return Optional.of(new Answer(answer.getText().trim(), facts));
		}
		catch (OpenAIServiceException ex) {
			log.warn("Groq AI failed; using rule-based support answer (HTTP {})", ex.statusCode());
		}
		catch (OpenAIException | ToolExecutionException ex) {
			log.warn("Groq AI failed; using rule-based support answer ({})", ex.getClass().getSimpleName());
		}
		catch (InvalidProviderResponse ex) {
			log.warn("Groq AI failed; using rule-based support answer ({})", ex.getMessage());
		}
		return Optional.empty();
	}

	private ChatResponse request(Prompt prompt) {
		try {
			return chatModel.call(prompt);
		}
		catch (IllegalArgumentException ex) {
			throw new InvalidProviderResponse("Provider request could not be constructed");
		}
	}

	private static AssistantMessage singleMessage(ChatResponse response) {
		if (response == null || response.getResults().size() != 1
				|| response.getResult() == null || response.getResult().getOutput() == null) {
			throw new InvalidProviderResponse("Model returned an invalid response");
		}
		return response.getResult().getOutput();
	}

	private static void validateToolCall(AssistantMessage message) {
		var calls = message.getToolCalls();
		if (calls.size() != 1) {
			throw new InvalidProviderResponse("Model did not request exactly one tool");
		}
		var call = calls.get(0);
		if (!"function".equals(call.type()) || !TOOL_NAME.equals(call.name())
				|| call.id() == null || call.id().isBlank() || call.arguments() == null) {
			throw new InvalidProviderResponse("Model requested an unauthorized or malformed tool");
		}
		try {
			JsonNode arguments = MAPPER.readTree(call.arguments());
			if (arguments == null || !arguments.isObject() || !arguments.isEmpty()) {
				throw new InvalidProviderResponse("Model requested the tool with invalid arguments");
			}
		}
		catch (JacksonException ex) {
			throw new InvalidProviderResponse("Model requested the tool with invalid arguments");
		}
	}

	public static final class AuthorizedFactsTool {

		private final String intent;
		private SupportOrderFacts facts;

		AuthorizedFactsTool(String intent) {
			this.intent = intent;
		}

		void setFacts(SupportOrderFacts facts) {
			this.facts = facts;
		}

		@Tool(name = TOOL_NAME, description = "Retrieve status, payment status, rider assignment and delay reason "
				+ "for the order already authorized by the application.")
		public String getAuthorizedOrderFacts() {
			return SupportAssistant.factsMessage(intent, facts);
		}
	}

	private static final class InvalidProviderResponse extends RuntimeException {

		InvalidProviderResponse(String message) {
			super(message);
		}
	}
}
