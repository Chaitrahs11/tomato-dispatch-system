package com.tomato.dispatch.service;

import java.sql.Timestamp;
import java.time.Instant;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

import com.tomato.dispatch.dto.SupportAskRequest;
import com.tomato.dispatch.dto.SupportAskResponse;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;

@Service
public class SupportService {

	private final JdbcTemplate jdbc;

	public SupportService(JdbcTemplate jdbc) {
		this.jdbc = jdbc;
	}

	public SupportAskResponse ask(Jwt jwt, SupportAskRequest request) {
		UUID actorId = UUID.fromString(jwt.getSubject());
		Map<String, Object> order = jdbc.queryForMap("""
				SELECT id, customer_id, rider_id, status, payment_status, created_at, updated_at
				FROM orders WHERE id = ?
				""", request.orderId());
		UUID customerId = (UUID) order.get("customer_id");
		UUID riderId = (UUID) order.get("rider_id");
		var roles = jwt.getClaimAsStringList("roles");
		boolean admin = roles != null && roles.contains("ADMIN");
		if (!admin && !actorId.equals(customerId) && !actorId.equals(riderId)) {
			throw new ApiConflictException("FORBIDDEN", "Order is not accessible");
		}

		String question = request.question().trim().toLowerCase(Locale.ROOT);
		String status = order.get("status").toString();
		Timestamp updated = (Timestamp) order.get("updated_at");
		String ageReason = classifyDelay(status, updated.toInstant());
		String answer;
		if (question.contains("where") || question.contains("where is") || question.contains("status")) {
			answer = switch (status) {
				case "PLACED" -> "Your order is placed and awaiting payment confirmation.";
				case "ACCEPTED" -> "Your order is accepted and a rider may be assigned.";
				case "READY" -> "Your order is ready and is awaiting rider dispatch.";
				case "PICKED_UP" -> "Your order has been picked up and is on the way.";
				case "DELIVERED" -> "Your order has been delivered.";
				case "CANCELLED" -> "Your order was cancelled.";
				default -> "The current order status is " + status + ".";
			};
		}
		else if (question.contains("late") || question.contains("delay") || question.contains("why")) {
			answer = switch (ageReason) {
				case "AWAITING_PAYMENT" -> "It may be delayed because payment has not succeeded.";
				case "AWAITING_RIDER" -> "It may be delayed because no rider is assigned yet.";
				case "RIDER_UNAVAILABLE" -> "It may be delayed because the nearest rider is unavailable or at capacity.";
				case "LONG_PICKUP" -> "It may be delayed because pickup is taking longer than expected.";
				case "DELIVERY_IN_PROGRESS" -> "The rider is in transit; ETA updates will appear in live tracking.";
				default -> "No confirmed delay reason is available from the current order data.";
			};
		}
		else {
			answer = "I can answer where the order is or why it may be late.";
		}
		return new SupportAskResponse(request.orderId(), answer, ageReason,
				Map.of("status", status, "payment_status", order.get("payment_status").toString(),
						"rider_assigned", riderId != null));
	}

	private static String classifyDelay(String status, Instant updatedAt) {
		if ("PENDING".equals(status)) {
			return "AWAITING_PAYMENT";
		}
		if ("PLACED".equals(status)) {
			return "AWAITING_PAYMENT";
		}
		if ("READY".equals(status)) {
			return "AWAITING_RIDER";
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
