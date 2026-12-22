package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

import java.sql.PreparedStatement;
import java.sql.SQLException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CompletionService;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import com.jayway.jsonpath.JsonPath;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.jdbc.core.BatchPreparedStatementSetter;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.transaction.support.TransactionTemplate;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@AutoConfigureMockMvc
@EnabledIfSystemProperty(named = "tomato.stress", matches = "true")
class DispatchLoadIntegrationTests {

	private static final Logger log = LoggerFactory.getLogger(DispatchLoadIntegrationTests.class);
	private static final int RIDERS = 100;
	private static final int ORDERS = 300;
	private static final int PARALLEL_RIDER_REQUESTS = 8;
	private static final Duration LIMIT = Duration.ofMinutes(2);

	@Autowired private JdbcTemplate jdbc;
	@Autowired private RiderLocationStore locations;
	@Autowired private JwtTokenService tokens;
	@Autowired private MockMvc mvc;
	@Autowired private TransactionTemplate transactions;

	private final UUID customerId = UUID.randomUUID();
	private final List<UUID> riderIds = new ArrayList<>();
	private final List<UUID> restaurantIds = new ArrayList<>();

	@AfterEach
	void cleanup() {
		locations.remove(riderIds);
		transactions.executeWithoutResult(status -> {
			jdbc.update("DELETE FROM dispatch_jobs WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)",
					customerId);
			jdbc.update("DELETE FROM dispatch_offers WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?)",
					customerId);
			jdbc.update("DELETE FROM orders WHERE customer_id = ?", customerId);
			for (UUID riderId : riderIds) {
				jdbc.update("DELETE FROM riders WHERE id = ?", riderId);
				jdbc.update("DELETE FROM app_users WHERE id = ?", riderId);
			}
			for (UUID restaurantId : restaurantIds) {
				jdbc.update("DELETE FROM restaurants WHERE id = ?", restaurantId);
				jdbc.update("DELETE FROM app_users WHERE id = ?", restaurantId);
			}
			jdbc.update("DELETE FROM app_users WHERE id = ?", customerId);
		});
	}

	@Test
	@Timeout(value = 160, unit = TimeUnit.SECONDS)
	void dispatchesAndDelivers300OrdersWith100RidersWithinTwoMinutes() throws Exception {
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		Map<UUID, String> riderTokens = new HashMap<>();
		for (int i = 0; i < RIDERS; i++) {
			UUID rider = UUID.randomUUID();
			UUID restaurant = UUID.randomUUID();
			double latitude = 0.01 + (i / 10) * 0.0001;
			double longitude = 0.01 + (i % 10) * 0.0001;
			riderIds.add(rider);
			restaurantIds.add(restaurant);
			jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RIDER'), (?, 'RESTAURANT')",
					rider, restaurant);
			jdbc.update("INSERT INTO riders (id, capacity) VALUES (?, 2)", rider);
			jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, ?, ?)",
					restaurant, latitude, longitude);
			locations.save(rider, latitude, longitude);
			riderTokens.put(rider, tokens.issue(rider, UserRole.RIDER));
		}

		long started = System.nanoTime();
		List<UUID> orderIds = new ArrayList<>();
		for (int i = 0; i < ORDERS; i++) {
			orderIds.add(UUID.randomUUID());
		}
		jdbc.batchUpdate("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 49.50, 0, 0)
				""", new BatchPreparedStatementSetter() {
			@Override public void setValues(PreparedStatement statement, int i) throws SQLException {
				statement.setObject(1, orderIds.get(i));
				statement.setObject(2, customerId);
				statement.setObject(3, restaurantIds.get(i % RIDERS));
			}
			@Override public int getBatchSize() { return orderIds.size(); }
		});
		jdbc.batchUpdate("INSERT INTO dispatch_jobs (id, order_id, status) VALUES (?, ?, 'PENDING')",
				new BatchPreparedStatementSetter() {
					@Override public void setValues(PreparedStatement statement, int i) throws SQLException {
						statement.setObject(1, UUID.randomUUID());
						statement.setObject(2, orderIds.get(i));
					}
					@Override public int getBatchSize() { return orderIds.size(); }
				});

		int delivered = 0;
		int retried = 0;
		RequestConcurrency concurrency = new RequestConcurrency();
		Set<UUID> ridersCompleted = new java.util.HashSet<>();
		ExecutorService executor = Executors.newFixedThreadPool(PARALLEL_RIDER_REQUESTS);
		CompletionService<Attempt> completed = new ExecutorCompletionService<>(executor);
		Set<UUID> inFlight = new java.util.HashSet<>();
		Map<UUID, Long> nextAttempt = new HashMap<>();
		try {
			long refreshAt = System.nanoTime() + Duration.ofSeconds(20).toNanos();
			while (delivered < ORDERS && System.nanoTime() - started < LIMIT.toNanos()) {
				if (System.nanoTime() >= refreshAt) {
					for (int i = 0; i < riderIds.size(); i++) {
						locations.save(riderIds.get(i), 0.01 + (i / 10) * 0.0001,
								0.01 + (i % 10) * 0.0001);
					}
					refreshAt = System.nanoTime() + Duration.ofSeconds(20).toNanos();
				}
				Future<Attempt> future;
				while ((future = completed.poll()) != null) {
					Attempt attempt = future.get();
					inFlight.remove(attempt.offerId());
					if (attempt.delivered()) {
						delivered++;
						ridersCompleted.add(attempt.riderId());
						nextAttempt.remove(attempt.offerId());
					}
					else {
						retried++;
						nextAttempt.put(attempt.offerId(), System.nanoTime() + Duration.ofMillis(500).toNanos());
					}
				}
				List<Offer> offers = jdbc.query("""
						SELECT f.id, f.order_id, f.rider_id FROM dispatch_offers f
						JOIN orders o ON o.id = f.order_id
						WHERE o.customer_id = ? AND f.status = 'PENDING' AND f.expires_at > CURRENT_TIMESTAMP
						ORDER BY f.created_at
						""", (rs, row) -> new Offer(rs.getObject("id", UUID.class),
								rs.getObject("order_id", UUID.class), rs.getObject("rider_id", UUID.class)), customerId);
				for (Offer offer : offers) {
					if (inFlight.size() >= PARALLEL_RIDER_REQUESTS) {
						break;
					}
					if (!inFlight.contains(offer.id())
							&& System.nanoTime() >= nextAttempt.getOrDefault(offer.id(), 0L)) {
						inFlight.add(offer.id());
						completed.submit(() -> attemptDelivery(offer, riderTokens.get(offer.riderId()),
								concurrency));
					}
				}
				if (delivered < ORDERS) {
					Thread.sleep(50);
				}
			}
		}
		finally {
			executor.shutdownNow();
			assertTrue(executor.awaitTermination(30, TimeUnit.SECONDS), "Rider requests did not stop");
		}
		long elapsed = System.nanoTime() - started;
		log.info("Local parallel dispatch simulation delivered {} of {} orders in {} ms; "
						+ "riders completing orders: {}; peak simultaneous requests: {}; "
						+ "peak simultaneous riders: {}; retryable conflicts: {}",
				delivered, ORDERS, TimeUnit.NANOSECONDS.toMillis(elapsed), ridersCompleted.size(),
				concurrency.peakRequests(), concurrency.peakRiders(), retried);
		assertEquals(0, jdbc.queryForObject("""
				SELECT COUNT(*) FROM riders WHERE id IN
					(SELECT rider_id FROM orders WHERE customer_id = ?) AND active_assignments > capacity
				""", Integer.class, customerId));
		assertEquals(0, jdbc.queryForObject("""
				SELECT COUNT(*) FROM (SELECT order_id FROM dispatch_offers
					WHERE order_id IN (SELECT id FROM orders WHERE customer_id = ?) AND status = 'ACCEPTED'
					GROUP BY order_id HAVING COUNT(*) > 1) duplicates
				""", Integer.class, customerId));
		assertEquals(ORDERS, delivered, "Orders delivered within two minutes");
		assertEquals(ORDERS, jdbc.queryForObject(
				"SELECT COUNT(*) FROM orders WHERE customer_id = ? AND status = 'DELIVERED'",
				Integer.class, customerId));
		assertTrue(elapsed < LIMIT.toNanos(), "Delivery took longer than two minutes");
		assertTrue(concurrency.peakRiders() > 1, "Requests from different riders did not overlap");
	}

	private Attempt attemptDelivery(Offer offer, String token, RequestConcurrency concurrency)
			throws Exception {
		MvcResult acceptance = performRiderRequest("/api/riders/" + offer.riderId() + "/offers/"
				+ offer.id() + "/accept", token, null, offer.riderId(), concurrency);
		int status = acceptance.getResponse().getStatus();
		if (status == 409) {
			String code = JsonPath.read(acceptance.getResponse().getContentAsString(), "$.error.code");
			assertTrue(List.of("RIDER_AT_CAPACITY", "OFFER_EXPIRED", "OFFER_NOT_ACTIVE").contains(code),
					"Unexpected offer conflict: " + code);
			return new Attempt(offer.id(), offer.riderId(), false);
		}
		assertEquals(200, status, acceptance.getResponse().getContentAsString());
		for (String state : List.of("PICKED_UP", "DELIVERED")) {
			MvcResult result = performRiderRequest("/api/orders/" + offer.orderId() + "/status", token,
					"{\"status\":\"" + state + "\"}", offer.riderId(), concurrency);
			assertEquals(200, result.getResponse().getStatus(), result.getResponse().getContentAsString());
		}
		return new Attempt(offer.id(), offer.riderId(), true);
	}

	private MvcResult performRiderRequest(String path, String token, String body,
			UUID riderId, RequestConcurrency concurrency) throws Exception {
		concurrency.start(riderId);
		try {
			var request = post(path).header("Authorization", "Bearer " + token);
			if (body != null) {
				request.contentType("application/json").content(body);
			}
			return mvc.perform(request).andReturn();
		}
		finally {
			concurrency.finish(riderId);
		}
	}

	private record Offer(UUID id, UUID orderId, UUID riderId) {
	}

	private record Attempt(UUID offerId, UUID riderId, boolean delivered) {
	}

	private static final class RequestConcurrency {
		private final Map<UUID, Integer> riders = new HashMap<>();
		private int activeRequests;
		private int peakRequests;
		private int peakRiders;

		synchronized void start(UUID rider) {
			riders.merge(rider, 1, Integer::sum);
			peakRequests = Math.max(peakRequests, ++activeRequests);
			peakRiders = Math.max(peakRiders, riders.size());
		}

		synchronized void finish(UUID rider) {
			riders.compute(rider, (id, count) -> count == 1 ? null : count - 1);
			activeRequests--;
		}

		synchronized int peakRequests() {
			return peakRequests;
		}

		synchronized int peakRiders() {
			return peakRiders;
		}
	}
}
