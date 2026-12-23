package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;

@SpringBootTest(properties = {
		"TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
		"TOMATO_PAYMENT_WEBHOOK_SECRET=whsec_aiopen_r2_test"
})
@AutoConfigureMockMvc
class DispatchConcurrencyIntegrationTests {

	@Autowired private MockMvc mvc;
	@Autowired private JdbcTemplate jdbc;
	@Autowired private JwtTokenService tokens;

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
	void cleanUp() {
		jdbc.update("DELETE FROM dispatch_offers WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)",
				customerId);
		jdbc.update("DELETE FROM dispatch_jobs WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)",
				customerId);
		jdbc.update("DELETE FROM order_idempotency WHERE customer_id = ?", customerId);
		jdbc.update("DELETE FROM payment_events WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)",
				customerId);
		jdbc.update("DELETE FROM orders WHERE customer_id = ?", customerId);
		jdbc.update("DELETE FROM riders WHERE id = ?", riderId);
		jdbc.update("DELETE FROM restaurants WHERE id = ?", restaurantId);
		jdbc.update("DELETE FROM app_users WHERE id IN (?, ?, ?)", customerId, restaurantId, riderId);
	}

	@Test
	void concurrentRequestsWithSameIdempotencyKeyCreateOnlyOneOrder() throws Exception {
		String token = tokens.issue(customerId, UserRole.CUSTOMER);
		String body = """
				{"restaurantId":"%s","destination":{"lat":0.01,"lng":0.01},"total":49.50}
				""".formatted(restaurantId);
		List<Callable<MvcResult>> requests = new ArrayList<>();
		for (int i = 0; i < 8; i++) {
			requests.add(() -> mvc.perform(post("/api/orders")
					.header("Authorization", "Bearer " + token)
					.header("Idempotency-Key", "concurrent-order")
					.contentType("application/json").content(body)).andReturn());
		}
		List<MvcResult> results = runTogether(requests);
		List<String> ids = new ArrayList<>();
		for (MvcResult result : results) {
			assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
			ids.add(JsonPath.read(result.getResponse().getContentAsString(), "$.id"));
		}
		assertEquals(1, ids.stream().distinct().count());
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM orders WHERE customer_id = ?",
				Integer.class, customerId));
	}

	@Test
	void concurrentAcceptanceOfOneOfferAssignsOnlyOnce() throws Exception {
		UUID orderId = createReadyOrder();
		UUID offerId = createOffer(orderId);
		List<MvcResult> results = runTogether(List.of(acceptOffer(offerId), acceptOffer(offerId)));
		assertEquals(List.of(200, 409), results.stream()
				.map(result -> result.getResponse().getStatus()).sorted().toList());
		assertEquals(riderId, jdbc.queryForObject("SELECT rider_id FROM orders WHERE id = ?",
				UUID.class, orderId));
		assertEquals(1, jdbc.queryForObject("SELECT active_assignments FROM riders WHERE id = ?",
				Integer.class, riderId));
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'ACCEPTED'",
				Integer.class, orderId));
	}

	@Test
	void concurrentAcceptancesCannotExceedRiderCapacity() throws Exception {
		UUID first = createReadyOrder();
		UUID second = createReadyOrder();
		List<MvcResult> results = runTogether(List.of(
				acceptOffer(createOffer(first)), acceptOffer(createOffer(second))));
		assertEquals(List.of(200, 409), results.stream()
				.map(result -> result.getResponse().getStatus()).sorted().toList());
		MvcResult rejected = results.stream()
				.filter(result -> result.getResponse().getStatus() == 409).findFirst().orElseThrow();
		assertTrue(rejected.getResponse().getContentAsString().contains("RIDER_AT_CAPACITY"));
		assertEquals(1, jdbc.queryForObject("SELECT active_assignments FROM riders WHERE id = ?",
				Integer.class, riderId));
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM orders WHERE customer_id = ? AND rider_id = ?",
				Integer.class, customerId, riderId));
	}

	@Test
	void concurrentDuplicatePaymentEventsAreAppliedOnce() throws Exception {
		UUID orderId = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'PLACED', 'PENDING', 49.50, 0, 0)
				""", orderId, customerId, restaurantId);
		String eventId = UUID.randomUUID().toString();
		String body = """
				{"id":"%s","type":"payment.succeeded","data":{"order_id":"%s","amount":49.50}}
				""".formatted(eventId, orderId).trim();
		long timestamp = Instant.now().getEpochSecond();
		Mac mac = Mac.getInstance("HmacSHA256");
		mac.init(new SecretKeySpec("whsec_aiopen_r2_test".getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
		String signature = "t=" + timestamp + ",v1=" + HexFormat.of().formatHex(
				mac.doFinal((timestamp + "." + body).getBytes(StandardCharsets.UTF_8)));
		Callable<MvcResult> send = () -> mvc.perform(post("/api/payments/webhook")
				.header("X-Signature", signature).contentType("application/json").content(body)).andReturn();
		List<MvcResult> results = runTogether(List.of(send, send));
		assertEquals(List.of(200, 401), results.stream()
				.map(result -> result.getResponse().getStatus()).sorted().toList());
		assertTrue(results.stream().filter(result -> result.getResponse().getStatus() == 401)
				.findFirst().orElseThrow().getResponse().getContentAsString().contains("REPLAYED_WEBHOOK"));
		assertEquals(1, jdbc.queryForObject("SELECT COUNT(*) FROM payment_events WHERE event_id = ?",
				Integer.class, eventId));
		assertEquals("SUCCEEDED", jdbc.queryForObject("SELECT payment_status FROM orders WHERE id = ?",
				String.class, orderId));
	}

	private UUID createReadyOrder() {
		UUID id = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 49.50, 0, 0)
				""", id, customerId, restaurantId);
		return id;
	}

	private UUID createOffer(UUID orderId) {
		UUID id = UUID.randomUUID();
		jdbc.update("""
				INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP + INTERVAL '30 seconds')
				""", id, orderId, riderId);
		return id;
	}

	private Callable<MvcResult> acceptOffer(UUID offerId) {
		String token = tokens.issue(riderId, UserRole.RIDER);
		return () -> mvc.perform(post("/api/riders/" + riderId + "/offers/" + offerId + "/accept")
				.header("Authorization", "Bearer " + token)).andReturn();
	}

	private static List<MvcResult> runTogether(List<Callable<MvcResult>> requests) throws Exception {
		ExecutorService executor = Executors.newFixedThreadPool(requests.size());
		CountDownLatch ready = new CountDownLatch(requests.size());
		CountDownLatch start = new CountDownLatch(1);
		try {
			List<Future<MvcResult>> futures = new ArrayList<>();
			for (Callable<MvcResult> request : requests) {
				futures.add(executor.submit(() -> {
					ready.countDown();
					if (!start.await(10, TimeUnit.SECONDS)) {
						throw new IllegalStateException("Concurrent test did not start");
					}
					return request.call();
				}));
			}
			assertTrue(ready.await(10, TimeUnit.SECONDS));
			start.countDown();
			List<MvcResult> results = new ArrayList<>();
			for (Future<MvcResult> future : futures) {
				results.add(future.get(30, TimeUnit.SECONDS));
			}
			return results;
		}
		finally {
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS));
		}
	}
}
