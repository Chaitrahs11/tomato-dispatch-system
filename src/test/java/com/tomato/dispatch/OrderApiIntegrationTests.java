package com.tomato.dispatch;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.service.JwtTokenService;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@AutoConfigureMockMvc
@Transactional
class OrderApiIntegrationTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private JwtTokenService tokens;

	private UUID customerId;
	private UUID restaurantId;

	@BeforeEach
	void createActors() {
		customerId = UUID.randomUUID();
		restaurantId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RESTAURANT')", restaurantId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 12.97, 77.59)", restaurantId);
	}

	@Test
	void rejectsMalformedOrderIdWithConsistentError() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(get("/api/orders/not-a-uuid").header("Authorization", "Bearer " + token))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}

	@Test
	void createsOneOrderAndReturnsTheSameOrderForMatchingIdempotencyKey() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		String body = """
				{"restaurantId":"%s","destination":{"lat":12.98,"lng":77.60},"total":49.50}
				""".formatted(restaurantId);

		String first = mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + token)
						.header("Idempotency-Key", "order-key-1")
						.contentType("application/json")
						.content(body))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("PLACED"))
				.andExpect(jsonPath("$.paymentStatus").value("PENDING"))
				.andReturn().getResponse().getContentAsString();

		mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + token)
						.header("Idempotency-Key", "order-key-1")
						.contentType("application/json")
						.content(body))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.id").value((String) JsonPath.read(first, "$.id")));
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM orders WHERE customer_id = ?", Integer.class, customerId));
	}

	@Test
	void rejectsAReusedIdempotencyKeyWithDifferentPayload() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + token)
						.header("Idempotency-Key", "order-key-2")
						.contentType("application/json")
						.content("""
								{"restaurantId":"%s","destination":{"lat":12.98,"lng":77.60},"total":49.50}
								""".formatted(restaurantId)))
				.andExpect(status().isOk());

		mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + token)
						.header("Idempotency-Key", "order-key-2")
						.contentType("application/json")
						.content("""
								{"restaurantId":"%s","destination":{"lat":12.98,"lng":77.60},"total":99.00}
								""".formatted(restaurantId)))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("IDEMPOTENCY_CONFLICT"));
	}

	@Test
	void rejectsRestaurantAcceptanceBeforePayment() throws Exception {
		String customer = tokens.issue(customerId, UserRole.CUSTOMER);
		String restaurant = tokens.issue(restaurantId, UserRole.RESTAURANT);
		String response = mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + customer)
						.header("Idempotency-Key", "unpaid-order")
						.contentType("application/json")
						.content("""
								{"restaurantId":"%s","destination":{"lat":12.98,"lng":77.60},"total":49.50}
								""".formatted(restaurantId)))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		String orderId = JsonPath.read(response, "$.id");
		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + restaurant)
						.contentType("application/json").content("{\"status\":\"ACCEPTED\"}"))
				.andExpect(status().isConflict())
				.andExpect(jsonPath("$.error.code").value("ILLEGAL_TRANSITION"));
	}

	@Test
	void deniesAnotherCustomerAccessToOrder() throws Exception {
		String customer = tokens.issue(customerId, UserRole.CUSTOMER);
		String response = mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + customer)
						.header("Idempotency-Key", "private-order")
						.contentType("application/json")
						.content("""
								{"restaurantId":"%s","destination":{"lat":12.98,"lng":77.60},"total":49.50}
								""".formatted(restaurantId)))
				.andExpect(status().isOk()).andReturn().getResponse().getContentAsString();
		String orderId = JsonPath.read(response, "$.id");
		String otherCustomer = tokens.issue(UUID.randomUUID(), UserRole.CUSTOMER);
		mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + otherCustomer))
				.andExpect(status().isForbidden());
	}
}
