package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.math.BigDecimal;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.HexFormat;
import java.util.UUID;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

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
class PaymentWebhookTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	private UUID orderId;

	@BeforeEach
	void createOrder() {
		UUID customerId = UUID.randomUUID();
		UUID restaurantId = UUID.randomUUID();
		orderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RESTAURANT')", restaurantId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0, 0)", restaurantId);
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'PLACED', 'PENDING', 49.50, 12.97, 77.59)
				""", orderId, customerId, restaurantId);
	}

	@Test
	void acceptsSignedWebhookAndRejectsDuplicateWithoutReprocessing() throws Exception {
		String body = """
				{"id":"pay_test_1","type":"payment.succeeded","data":{"order_id":"%s","amount":49.50}}
				""".formatted(orderId).replace("\n", "").trim();
		String signature = sign(body);

		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", signature)
						.contentType("application/json")
						.content(body))
				.andExpect(status().isOk());
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", signature)
						.contentType("application/json")
						.content(body))
				.andExpect(status().isUnauthorized())
				.andExpect(jsonPath("$.error.code").value("REPLAYED_WEBHOOK"));

		assertEquals("SUCCEEDED", jdbc.queryForObject(
				"SELECT payment_status FROM orders WHERE id = ?", String.class, orderId));
		assertEquals("ACCEPTED", jdbc.queryForObject(
				"SELECT status FROM orders WHERE id = ?", String.class, orderId));
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM payment_events WHERE event_id = 'pay_test_1'", Integer.class));
	}

	@Test
	void rejectsSignedWebhookWithMissingPaymentData() throws Exception {
		String body = """
				{"id":"invalid","type":"payment.succeeded","data":{"order_id":"%s"}}
				""".formatted(orderId).trim();
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", sign(body))
						.contentType("application/json").content(body))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}

	@Test
	void rejectsForgedAndConflictingEvents() throws Exception {
		String body = """
				{"id":"pay_test_2","type":"payment.succeeded","data":{"order_id":"%s","amount":49.50}}
				""".formatted(orderId).replace("\n", "").trim();
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", "t=" + Instant.now().getEpochSecond() + ",v1=forged")
						.contentType("application/json")
						.content(body))
				.andExpect(status().isUnauthorized());

		String conflicting = """
				{"id":"pay_test_2","type":"payment.succeeded","data":{"order_id":"%s","amount":50.00}}
				""".formatted(orderId).replace("\n", "").trim();
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", sign(conflicting))
						.contentType("application/json")
						.content(conflicting))
				.andExpect(status().isBadRequest());
	}

	@Test
	void rejectsStaleSignatureAndChangedPayloadForProcessedEvent() throws Exception {
		String body = """
				{"id":"pay_replay_%s","type":"payment.succeeded","data":{"order_id":"%s","amount":49.50}}
				""".formatted(orderId, orderId).trim();
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", sign(body, Instant.now().minusSeconds(301).getEpochSecond()))
						.contentType("application/json").content(body))
				.andExpect(status().isUnauthorized());
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", sign(body))
						.contentType("application/json").content(body))
				.andExpect(status().isOk());
		String changed = body.replace("49.50", "49.51");
		mvc.perform(post("/api/payments/webhook")
						.header("X-Signature", sign(changed))
						.contentType("application/json").content(changed))
				.andExpect(status().isConflict());
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM payment_events WHERE order_id = ?", Integer.class, orderId));
	}

	private static String sign(String body) throws Exception {
		return sign(body, Instant.now().getEpochSecond());
	}

	private static String sign(String body, long timestamp) throws Exception {
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		String digest = HexFormat.of().formatHex(
				mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
		return "t=" + timestamp + ",v1=" + digest;
	}
}
