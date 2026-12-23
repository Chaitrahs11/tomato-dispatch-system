package com.tomato.dispatch;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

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

@SpringBootTest(properties = {
		"TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
		"tomato.ai.groq.api-token="
})
@AutoConfigureMockMvc
@Transactional
class SupportIntegrationTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private JwtTokenService tokens;

	private UUID customerId;
	private UUID orderId;

	@BeforeEach
	void createOrder() {
		customerId = UUID.randomUUID();
		UUID restaurantId = UUID.randomUUID();
		orderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RESTAURANT')", restaurantId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 12.97, 77.59)", restaurantId);
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 100, 12.97, 77.59)
				""", orderId, customerId, restaurantId);
	}

	@Test
	void answersWhereIsMyOrderFromDatabase() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(post("/api/support/ask")
						.header("Authorization", "Bearer " + token)
						.contentType("application/json")
						.content("{\"orderId\":\"" + orderId + "\",\"question\":\"where is my order?\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.answer").value("Your order is ready and is awaiting rider dispatch."))
				.andExpect(jsonPath("$.answerSource").value("RULE_BASED"));
	}

	@Test
	void answersWhyLateWithoutInventingStatus() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(post("/api/support/ask")
						.header("Authorization", "Bearer " + token)
						.contentType("application/json")
						.content("{\"orderId\":\"" + orderId + "\",\"question\":\"why is it late?\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.delayReason").value("AWAITING_RIDER"))
				.andExpect(jsonPath("$.data.status").value("READY"));
	}

	@Test
	void reportsAssignedRiderInsteadOfClaimingOrderAwaitsDispatch() throws Exception {
		UUID riderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RIDER')", riderId);
		jdbc.update("INSERT INTO riders (id, capacity) VALUES (?, 2)", riderId);
		jdbc.update("UPDATE orders SET rider_id = ? WHERE id = ?", riderId, orderId);
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		mvc.perform(post("/api/support/ask")
						.header("Authorization", "Bearer " + token)
						.contentType("application/json")
						.content("{\"orderId\":\"" + orderId + "\",\"question\":\"where is my order?\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.answer").value("Your order is ready and a rider has been assigned."))
				.andExpect(jsonPath("$.delayReason").value("AWAITING_PICKUP"))
				.andExpect(jsonPath("$.data.rider_assigned").value(true));
	}
}
