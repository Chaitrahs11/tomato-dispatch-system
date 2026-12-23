package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.service.JwtTokenService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@AutoConfigureMockMvc
@Transactional
class RiderDispatchIntegrationTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private JwtTokenService tokens;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private EntityManager entityManager;

	private UUID riderId;
	private UUID customerId;
	private UUID restaurantId;
	private UUID orderId;

	@BeforeEach
	void createActorsAndOrder() {
		riderId = UUID.randomUUID();
		customerId = UUID.randomUUID();
		restaurantId = UUID.randomUUID();
		orderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RIDER')", riderId);
		jdbc.update("INSERT INTO riders (id, capacity, active_assignments) VALUES (?, 2, 0)", riderId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RESTAURANT')", restaurantId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 12.9716, 77.5946)", restaurantId);
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 49.50, 12.972, 77.595)
				""", orderId, customerId, restaurantId);
	}

	@Test
	void storesLocationAndAcceptsPendingOffer() throws Exception {
		String riderToken = tokens.issue(riderId, UserRole.RIDER);

		mvc.perform(post("/api/riders/" + riderId + "/location")
						.header("Authorization", "Bearer " + riderToken)
						.contentType("application/json")
						.content("{\"lat\":12.9716,\"lng\":77.5946}"))
				.andExpect(status().isOk());
		assertNotNull(redis.opsForZSet().score("tomato:riders:last_seen", riderId.toString()));

		UUID offerId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP + INTERVAL '30 seconds')
				""", offerId, orderId, riderId);

		mvc.perform(get("/api/riders/" + riderId + "/offers")
						.header("Authorization", "Bearer " + riderToken))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()))
				.andExpect(jsonPath("$.offers[0].order_id").value(orderId.toString()));

		mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
						.header("Authorization", "Bearer " + riderToken))
				.andExpect(status().isOk());

		assertEquals(1, jdbc.queryForObject(
				"SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId));
		assertEquals(riderId, jdbc.queryForObject(
				"SELECT rider_id FROM orders WHERE id = ?", UUID.class, orderId));
		assertEquals("READY", jdbc.queryForObject(
				"SELECT status FROM orders WHERE id = ?", String.class, orderId));

		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + riderToken)
						.contentType("application/json")
						.content("{\"status\":\"PICKED_UP\"}"))
				.andExpect(status().isOk());
		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + riderToken)
						.contentType("application/json")
						.content("{\"status\":\"DELIVERED\"}"))
				.andExpect(status().isOk());
		assertEquals(0, jdbc.queryForObject(
				"SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId));
	}

	@Test
	void rejectsOfferAfterCapacityIsFull() throws Exception {
		jdbc.update("UPDATE riders SET active_assignments = capacity WHERE id = ?", riderId);
		UUID offerId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP + INTERVAL '30 seconds')
				""", offerId, orderId, riderId);

		String riderToken = tokens.issue(riderId, UserRole.RIDER);
		mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
						.header("Authorization", "Bearer " + riderToken))
				.andExpect(status().isConflict());
	}

	@Test
	void rejectsExpiredOfferWithoutAssigningRider() throws Exception {
		UUID offerId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO dispatch_offers (id, order_id, rider_id, status, created_at, expires_at)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP - INTERVAL '31 seconds',
					CURRENT_TIMESTAMP - INTERVAL '1 second')
				""", offerId, orderId, riderId);
		String riderToken = tokens.issue(riderId, UserRole.RIDER);
		mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
						.header("Authorization", "Bearer " + riderToken))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("OFFER_EXPIRED"));
		assertEquals(0, jdbc.queryForObject(
				"SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId));
		assertEquals(0, jdbc.queryForObject(
				"SELECT COUNT(*) FROM orders WHERE id = ? AND rider_id IS NOT NULL", Integer.class, orderId));
	}

	@Test
	void releasesRiderCapacityWhenCustomerCancelsAssignedOrder() throws Exception {
		UUID offerId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP + INTERVAL '30 seconds')
				""", offerId, orderId, riderId);
		String riderToken = tokens.issue(riderId, UserRole.RIDER);
		mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
						.header("Authorization", "Bearer " + riderToken))
				.andExpect(status().isOk());

		String customerToken = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + customerToken)
						.contentType("application/json")
						.content("{\"status\":\"CANCELLED\"}"))
				.andExpect(status().isOk());

		entityManager.flush();
		assertEquals(0, jdbc.queryForObject(
				"SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId));
		assertEquals("CANCELLED", jdbc.queryForObject(
				"SELECT status FROM orders WHERE id = ?", String.class, orderId));
	}
}
