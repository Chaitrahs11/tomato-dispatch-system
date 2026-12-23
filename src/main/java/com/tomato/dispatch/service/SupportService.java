package com.tomato.dispatch.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.tomato.dispatch.dto.SupportAskRequest;
import com.tomato.dispatch.dto.SupportAskResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class SupportService {

	private final JdbcTemplate jdbc;
	private final SupportAssistant assistant;

	public SupportService(JdbcTemplate jdbc, CloudflareSupportAssistant cloudflare, GroqSupportAssistant groq,
			@Value("${tomato.ai.provider:cloudflare}") String provider) {
		this.jdbc = jdbc;
		this.assistant = switch (provider.toLowerCase(Locale.ROOT)) {
			case "cloudflare" -> cloudflare;
			case "groq" -> groq;
			default -> throw new IllegalArgumentException("Unsupported support AI provider");
		};
	}

	public SupportAskResponse ask(Jwt jwt, SupportAskRequest request) {
		UUID actorId = UUID.fromString(jwt.getSubject());
		Map<String, Object> authorization = jdbc.queryForMap("""
				SELECT customer_id, rider_id FROM orders WHERE id = ?
				""", request.orderId());
		UUID customerId = (UUID) authorization.get("customer_id");
		UUID riderId = (UUID) authorization.get("rider_id");
		var roles = jwt.getClaimAsStringList("roles");
		boolean admin = roles != null && roles.contains("ADMIN");
		if (!admin && !actorId.equals(customerId) && !actorId.equals(riderId)) {
			throw new ApiConflictException("FORBIDDEN", "Order is not accessible");
		}

		String intent = classifyIntent(request.question());
		Optional<SupportAssistant.Answer> aiAnswer =
				assistant.answer(intent, () -> orderFacts(request.orderId()));
		SupportOrderFacts facts = aiAnswer.map(SupportAssistant.Answer::facts)
				.orElseGet(() -> orderFacts(request.orderId()));
		String answerSource = aiAnswer.isPresent() ? "AI"
				: assistant.isConfigured() ? "RULE_BASED_FALLBACK" : "RULE_BASED";
		String answer = aiAnswer.map(SupportAssistant.Answer::text)
				.orElseGet(() -> ruleBasedAnswer(intent, facts));

		return new SupportAskResponse(request.orderId(), answer, facts.delayReason(),
				Map.of("status", facts.status(), "payment_status", facts.paymentStatus(),
						"rider_assigned", facts.riderAssigned()), answerSource);
	}

	private SupportOrderFacts orderFacts(UUID orderId) {
		Map<String, Object> order = jdbc.queryForMap("""
				SELECT status, payment_status, rider_id, updated_at
				FROM orders WHERE id = ?
				""", orderId);
		String status = order.get("status").toString();
		String paymentStatus = order.get("payment_status").toString();
		UUID riderId = (UUID) order.get("rider_id");
		Timestamp updatedAt = (Timestamp) order.get("updated_at");
		return new SupportOrderFacts(status, paymentStatus, riderId != null,
				classifyDelay(status, riderId != null, updatedAt.toInstant()));
	}

	private static String classifyIntent(String question) {
		String normalized = question.trim().toLowerCase(Locale.ROOT);
		if (normalized.contains("where") || normalized.contains("status")) {
			return "ORDER_STATUS";
		}
		if (normalized.contains("late") || normalized.contains("delay") || normalized.contains("why")) {
			return "DELAY_REASON";
		}
		return "GENERAL";
	}

	private static String ruleBasedAnswer(String intent, SupportOrderFacts facts) {
		if ("ORDER_STATUS".equals(intent)) {
			return switch (facts.status()) {
				case "PLACED" -> "Your order is placed and awaiting payment confirmation.";
				case "ACCEPTED" -> "Your order is accepted and a rider may be assigned.";
				case "READY" -> facts.riderAssigned()
						? "Your order is ready and a rider has been assigned."
						: "Your order is ready and is awaiting rider dispatch.";
				case "PICKED_UP" -> "Your order has been picked up and is on the way.";
				case "DELIVERED" -> "Your order has been delivered.";
				case "CANCELLED" -> "Your order was cancelled.";
				default -> "The current order status is " + facts.status() + ".";
			};
		}
		if ("DELAY_REASON".equals(intent)) {
			return switch (facts.delayReason()) {
				case "AWAITING_PAYMENT" -> "It may be delayed because payment has not succeeded.";
				case "AWAITING_RIDER" -> "It may be delayed because no rider is assigned yet.";
				case "RIDER_UNAVAILABLE" -> "It may be delayed because the nearest rider is unavailable or at capacity.";
				case "LONG_PICKUP" -> "It may be delayed because pickup is taking longer than expected.";
				case "DELIVERY_IN_PROGRESS" -> "The rider is in transit; ETA updates will appear in live tracking.";
				default -> "No confirmed delay reason is available from the current order data.";
			};
		}
		return "I can answer where the order is or why it may be late.";
	}

	private static String classifyDelay(String status, boolean riderAssigned, Instant updatedAt) {
		if ("PLACED".equals(status)) {
			return "AWAITING_PAYMENT";
		}
		if ("READY".equals(status)) {
			return riderAssigned ? "AWAITING_PICKUP" : "AWAITING_RIDER";
		}
		if ("PICKED_UP".equals(status)) {
			return "DELIVERY_IN_PROGRESS";
		}
		if ("ACCEPTED".equals(status)
				&& updatedAt.isBefore(Instant.now().minusSeconds(15 * 60))) {
			return "LONG_PICKUP";
		}
		if ("ACCEPTED".equals(status)) {
			return "AWAITING_PICKUP";
		}
		return "NONE";
	}
}
