package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.service.DispatchWorker;
import com.tomato.dispatch.service.JwtTokenService;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.AfterEach;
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
		"TOMATO_PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test"
})
@AutoConfigureMockMvc
@Transactional
class OrderJourneyIntegrationTests {

	@Autowired private MockMvc mvc;
	@Autowired private JdbcTemplate jdbc;
	@Autowired private JwtTokenService tokens;
	@Autowired private DispatchWorker worker;
	@Autowired private RiderLocationStore locations;
	@Autowired private EntityManager entityManager;

	private UUID customerId;
	private UUID restaurantId;
	private UUID riderId;

	@BeforeEach
	void createActors() {
		customerId = UUID.randomUUID();
		restaurantId = UUID.randomUUID();
		riderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER'), (?, 'RESTAURANT'), (?, 'RIDER')",
				customerId, restaurantId, riderId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0, 0)", restaurantId);
		jdbc.update("INSERT INTO riders (id, capacity) VALUES (?, 1)", riderId);
	}

	@AfterEach
	void removeLocation() {
		locations.remove(List.of(riderId));
	}

	@Test
	void completesOrderFromCreationThroughDelivery() throws Exception {
		String customer = tokens.issue(customerId, UserRole.CUSTOMER);
		String restaurant = tokens.issue(restaurantId, UserRole.RESTAURANT);
		String rider = tokens.issue(riderId, UserRole.RIDER);
		String response = mvc.perform(post("/api/orders")
						.header("Authorization", "Bearer " + customer)
						.header("Idempotency-Key", UUID.randomUUID().toString())
						.contentType("application/json")
						.content("""
								{"restaurantId":"%s","destination":{"lat":0.01,"lng":0.01},"total":49.50}
								""".formatted(restaurantId)))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("PLACED"))
				.andExpect(jsonPath("$.paymentStatus").value("PENDING"))
				.andReturn().getResponse().getContentAsString();
		UUID orderId = UUID.fromString(JsonPath.read(response, "$.id"));

		String payment = """
				{"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":49.50}}
				""".formatted(UUID.randomUUID(), orderId).trim();
		mvc.perform(post("/api/payments/webhook").header("X-Signature", sign(payment))
						.contentType("application/json").content(payment))
				.andExpect(status().isOk());
		mvc.perform(get("/api/orders/" + orderId).header("Authorization", "Bearer " + customer))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("ACCEPTED"))
				.andExpect(jsonPath("$.paymentStatus").value("SUCCEEDED"));

		mvc.perform(post("/api/riders/" + riderId + "/location")
						.header("Authorization", "Bearer " + rider)
						.contentType("application/json").content("{\"lat\":0,\"lng\":0}"))
				.andExpect(status().isOk());
		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + restaurant)
						.contentType("application/json").content("{\"status\":\"READY\"}"))
				.andExpect(status().isOk());
		entityManager.flush();
		worker.poll();
		UUID offerId = jdbc.queryForObject(
				"SELECT id FROM dispatch_offers WHERE order_id = ? AND rider_id = ? AND status = 'PENDING'",
				UUID.class, orderId, riderId);
		mvc.perform(get("/api/riders/" + riderId + "/offers").header("Authorization", "Bearer " + rider))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.offers[0].offer_id").value(offerId.toString()));
		mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
						.header("Authorization", "Bearer " + rider))
				.andExpect(status().isOk());
		entityManager.clear();

		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + rider)
						.contentType("application/json").content("{\"status\":\"PICKED_UP\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("PICKED_UP"));
		mvc.perform(post("/api/orders/" + orderId + "/status")
						.header("Authorization", "Bearer " + rider)
						.contentType("application/json").content("{\"status\":\"DELIVERED\"}"))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.status").value("DELIVERED"));
		entityManager.flush();
		assertEquals("DELIVERED", jdbc.queryForObject("SELECT status FROM orders WHERE id = ?", String.class, orderId));
		assertEquals(0, jdbc.queryForObject("SELECT active_assignments FROM riders WHERE id = ?", Integer.class, riderId));
	}

	private static String sign(String body) throws Exception {
		long timestamp = Instant.now().getEpochSecond();
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		return "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(
				mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
	}
}
