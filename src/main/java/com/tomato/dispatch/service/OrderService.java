package com.tomato.dispatch.service;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.UUID;

import com.tomato.dispatch.dto.CreateOrderRequest;
import com.tomato.dispatch.dto.OrderResponse;
import com.tomato.dispatch.entity.Order;
import com.tomato.dispatch.entity.OrderIdempotency;
import com.tomato.dispatch.model.OrderStatus;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.OrderIdempotencyRepository;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.RestaurantRepository;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class OrderService {

	private final OrderRepository orders;
	private final OrderIdempotencyRepository idempotency;
	private final RestaurantRepository restaurants;
	private final JdbcTemplate jdbc;
	private final TrackingService tracking;

	public OrderService(OrderRepository orders, OrderIdempotencyRepository idempotency,
			RestaurantRepository restaurants, JdbcTemplate jdbc, TrackingService tracking) {
		this.orders = orders;
		this.idempotency = idempotency;
		this.restaurants = restaurants;
		this.jdbc = jdbc;
		this.tracking = tracking;
	}

	@Transactional
	public OrderResponse create(Jwt jwt, String idempotencyKey, CreateOrderRequest request) {
		UUID customerId = UUID.fromString(jwt.getSubject());
		requireRole(jwt, UserRole.CUSTOMER);
		validateIdempotencyKey(idempotencyKey);
		validateCoordinates(request.resolvedLatitude(), request.resolvedLongitude());
		if (!restaurants.existsById(request.restaurantId())) {
			throw new ApiConflictException("RESTAURANT_NOT_FOUND", "Restaurant was not found");
		}

		String hash = requestHash(request);
		OrderIdempotency.Key key = new OrderIdempotency.Key(customerId, idempotencyKey);
		var existing = idempotency.findById(key);
		if (existing.isPresent()) {
			if (!existing.get().getRequestHash().equals(hash)) {
				throw new ApiConflictException("IDEMPOTENCY_CONFLICT",
						"Idempotency key was already used with a different request");
			}
			return OrderResponse.from(orders.findById(existing.get().getOrderId())
					.orElseThrow(() -> new ApiConflictException("ORDER_NOT_FOUND", "Original order was not found")));
		}

		Order order = new Order(customerId, request.restaurantId(), request.total(),
				request.resolvedLatitude(), request.resolvedLongitude());
		order = orders.saveAndFlush(order);
		int inserted = jdbc.update("""
				INSERT INTO order_idempotency
					(customer_id, idempotency_key, request_hash, order_id, created_at)
				VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
				ON CONFLICT (customer_id, idempotency_key) DO NOTHING
				""", customerId, idempotencyKey, hash, order.getId());
		if (inserted == 0) {
			var winner = idempotency.findById(key)
					.orElseThrow(() -> new IllegalStateException("Conflicting idempotency record was not found"));
			orders.delete(order);
			orders.flush();
			if (!winner.getRequestHash().equals(hash)) {
				throw new ApiConflictException("IDEMPOTENCY_CONFLICT",
						"Idempotency key was already used with a different request");
			}
			return OrderResponse.from(orders.findById(winner.getOrderId())
					.orElseThrow(() -> new ApiConflictException("ORDER_NOT_FOUND", "Original order was not found")));
		}
		return OrderResponse.from(order);
	}

	@Transactional
	public OrderResponse updateStatus(Jwt jwt, UUID orderId, OrderStatus next) {
		Order order = orders.findByIdForUpdate(orderId)
				.orElseThrow(() -> new ApiConflictException("ORDER_NOT_FOUND", "Order was not found"));
		UUID actorId = UUID.fromString(jwt.getSubject());
		UserRole role = role(jwt);

		boolean authorized = switch (role) {
			case ADMIN -> true;
			case CUSTOMER -> next == OrderStatus.CANCELLED && order.getCustomerId().equals(actorId);
			case RESTAURANT -> order.getRestaurantId().equals(actorId)
					&& (next == OrderStatus.ACCEPTED || next == OrderStatus.READY);
			case RIDER -> order.getRiderId() != null && order.getRiderId().equals(actorId)
					&& (next == OrderStatus.PICKED_UP || next == OrderStatus.DELIVERED);
		};
		if (!authorized) {
			throw new ApiConflictException("FORBIDDEN", "Role is not allowed to perform this transition");
		}
		if (!order.transitionTo(next)) {
			throw new ApiConflictException("ILLEGAL_TRANSITION",
					"Transition " + order.getStatus() + " to " + next + " is not allowed");
		}
		if ((next == OrderStatus.DELIVERED || next == OrderStatus.CANCELLED)
				&& order.getRiderId() != null) {
			int released = jdbc.update("""
					UPDATE riders SET active_assignments = active_assignments - 1
					WHERE id = ? AND active_assignments > 0
					""", order.getRiderId());
			if (released != 1) {
				throw new IllegalStateException("Rider assignment count is inconsistent for order " + orderId);
			}
		}
		orders.save(order);
		if (next == OrderStatus.READY) {
			jdbcTemplateUpdateDispatchJob(order.getId());
		}
		else if (next == OrderStatus.CANCELLED) {
			jdbc.update("UPDATE dispatch_offers SET status = 'CANCELLED' "
					+ "WHERE order_id = ? AND status = 'PENDING'", orderId);
			jdbc.update("""
					UPDATE dispatch_jobs SET status = 'COMPLETED', lease_until = NULL, lease_token = NULL
					WHERE order_id = ?
					""", orderId);
		}
		tracking.publishAfterCommit(orderId, "status");
		return OrderResponse.from(order);
	}

	@Transactional(readOnly = true)
	public OrderResponse get(Jwt jwt, UUID orderId) {
		Order order = orders.findById(orderId)
				.orElseThrow(() -> new ApiConflictException("ORDER_NOT_FOUND", "Order was not found"));
		UUID actorId = UUID.fromString(jwt.getSubject());
		UserRole role = role(jwt);
		boolean authorized = role == UserRole.ADMIN
				|| role == UserRole.CUSTOMER && order.getCustomerId().equals(actorId)
				|| role == UserRole.RESTAURANT && order.getRestaurantId().equals(actorId)
				|| role == UserRole.RIDER && order.getRiderId() != null && order.getRiderId().equals(actorId);
		if (!authorized) {
			throw new ApiConflictException("FORBIDDEN", "Order is not accessible");
		}
		return OrderResponse.from(order);
	}

	private void jdbcTemplateUpdateDispatchJob(UUID orderId) {
		jdbc.update("""
				INSERT INTO dispatch_jobs (id, order_id, status, run_at)
				VALUES (?, ?, 'PENDING', CURRENT_TIMESTAMP)
				ON CONFLICT (order_id) DO UPDATE SET
					status = 'PENDING',
					run_at = LEAST(dispatch_jobs.run_at, CURRENT_TIMESTAMP),
					lease_until = NULL,
					lease_token = NULL
				""", UUID.randomUUID(), orderId);
	}

	private static void validateIdempotencyKey(String key) {
		if (key == null || key.isBlank() || key.length() > 255) {
			throw new ApiConflictException("INVALID_REQUEST", "Idempotency-Key must be 1 to 255 characters");
		}
	}

	private static void validateCoordinates(double latitude, double longitude) {
		if (!Double.isFinite(latitude) || latitude < -85.05112878 || latitude > 85.05112878
				|| !Double.isFinite(longitude) || longitude < -180 || longitude > 180) {
			throw new ApiConflictException("INVALID_REQUEST", "Destination coordinates are invalid");
		}
	}

	private static String requestHash(CreateOrderRequest request) {
		String canonical = request.restaurantId() + "|" + request.resolvedLatitude() + "|"
				+ request.resolvedLongitude() + "|" + request.total().toPlainString();
		try {
			byte[] digest = MessageDigest.getInstance("SHA-256")
					.digest(canonical.getBytes(StandardCharsets.UTF_8));
			return HexFormat.of().formatHex(digest);
		}
		catch (NoSuchAlgorithmException ex) {
			throw new IllegalStateException("SHA-256 is unavailable", ex);
		}
	}

	private static void requireRole(Jwt jwt, UserRole role) {
		if (role(jwt) != role) {
			throw new ApiConflictException("FORBIDDEN", "Role is not allowed");
		}
	}

	private static UserRole role(Jwt jwt) {
		var roles = jwt.getClaimAsStringList("roles");
		if (roles == null || roles.isEmpty()) {
			throw new ApiConflictException("FORBIDDEN", "Role is missing");
		}
		return UserRole.valueOf(roles.get(0));
	}
}
