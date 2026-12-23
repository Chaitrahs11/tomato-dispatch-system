package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;

import java.util.List;
import java.util.UUID;

import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.service.DispatchWorker;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@Transactional
class DispatchWorkerIntegrationTests {

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private DispatchWorker worker;

	@Autowired
	private RiderLocationStore locations;

	@Autowired
	private StringRedisTemplate redis;

	private UUID customerId;
	private UUID restaurantId;
	private UUID orderId;
	private UUID firstRiderId;
	private UUID secondRiderId;

	@BeforeEach
	void createDispatchableOrderAndRiders() {
		customerId = UUID.randomUUID();
		restaurantId = UUID.randomUUID();
		orderId = UUID.randomUUID();
		firstRiderId = UUID.randomUUID();
		secondRiderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER')", customerId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RESTAURANT')", restaurantId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0.0, 0.0)",
				restaurantId);
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'RIDER'), (?, 'RIDER')",
				firstRiderId, secondRiderId);
		jdbc.update("INSERT INTO riders (id, capacity) VALUES (?, 2), (?, 2)",
				firstRiderId, secondRiderId);
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 49.50, 0.0, 0.0)
				""", orderId, customerId, restaurantId);
		jdbc.update("""
				INSERT INTO dispatch_jobs (id, order_id, status, run_at)
				VALUES (?, ?, 'PENDING', CURRENT_TIMESTAMP)
				""", UUID.randomUUID(), orderId);
		locations.save(firstRiderId, 0.0, 0.0);
		locations.save(secondRiderId, 0.0001, 0.0001);
	}

	@AfterEach
	void removeRiderLocations() {
		locations.remove(List.of(firstRiderId, secondRiderId));
	}

	@Test
	void nearbyReturnsFreshRidersInDistanceOrderAndExcludesMissingOrStaleLocations() {
		UUID missing = UUID.randomUUID();
		UUID outsideRadius = UUID.randomUUID();
		try {
			locations.save(missing, 0.00005, 0.00005);
			locations.save(outsideRadius, 1, 1);
			redis.opsForZSet().remove("tomato:riders:last_seen", missing.toString());
			redis.opsForZSet().add("tomato:riders:last_seen", firstRiderId.toString(),
					System.currentTimeMillis() - 61_000);

			assertEquals(List.of(secondRiderId),
					locations.nearby(0.0, 0.0, 10).stream()
							.filter(List.of(firstRiderId, secondRiderId, missing, outsideRadius)::contains).toList());
		}
		finally {
			locations.remove(List.of(missing, outsideRadius));
		}
	}

	@Test
	void triesUnseenRiderBeforeRetryingTimeoutAndNeverRetriesDeclinedRider() {
		assertEquals(List.of(firstRiderId, secondRiderId),
				locations.nearby(0.0, 0.0, 10).stream()
						.filter(List.of(firstRiderId, secondRiderId)::contains).toList());
		worker.poll();
		UUID firstOfferedRider = jdbc.queryForObject("""
				SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'
				""", UUID.class, orderId);
		jdbc.update("UPDATE dispatch_offers SET status = 'REJECTED' WHERE order_id = ?", orderId);
		jdbc.update("UPDATE dispatch_jobs SET status = 'PENDING', run_at = CURRENT_TIMESTAMP "
				+ "WHERE order_id = ?", orderId);

		worker.poll();
		UUID secondOfferedRider = jdbc.queryForObject("""
				SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'
				""", UUID.class, orderId);
		assertNotEquals(firstOfferedRider, secondOfferedRider);

		jdbc.update("UPDATE dispatch_offers SET status = 'EXPIRED', "
				+ "created_at = CURRENT_TIMESTAMP - INTERVAL '32 seconds', "
				+ "expires_at = CURRENT_TIMESTAMP - INTERVAL '31 seconds' "
				+ "WHERE order_id = ? AND status = 'PENDING'", orderId);
		jdbc.update("UPDATE dispatch_jobs SET status = 'PENDING', run_at = CURRENT_TIMESTAMP "
				+ "WHERE order_id = ?", orderId);
		worker.poll();
		worker.poll();

		assertEquals(0, jdbc.queryForObject("""
				SELECT COUNT(*) FROM dispatch_offers
				WHERE order_id = ? AND rider_id = ? AND status = 'PENDING'
				""", Integer.class, orderId, firstOfferedRider));
		assertEquals(2, jdbc.queryForObject("""
				SELECT MAX(dispatch_round) FROM dispatch_offers
				WHERE order_id = ? AND rider_id = ?
				""", Integer.class, orderId, secondOfferedRider));
	}

	@Test
	void expiresTimedOutOfferAndOffersNextRider() {
		worker.poll();
		UUID first = jdbc.queryForObject(
				"SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
				UUID.class, orderId);
		jdbc.update("""
				UPDATE dispatch_offers SET created_at = CURRENT_TIMESTAMP - INTERVAL '31 seconds',
					expires_at = CURRENT_TIMESTAMP - INTERVAL '1 second'
				WHERE order_id = ? AND status = 'PENDING'
				""", orderId);
		jdbc.update("UPDATE dispatch_jobs SET run_at = CURRENT_TIMESTAMP WHERE order_id = ?", orderId);
		worker.poll();
		assertEquals(1, jdbc.queryForObject(
				"SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ? AND status = 'EXPIRED'",
				Integer.class, orderId));
		UUID second = jdbc.queryForObject(
				"SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
				UUID.class, orderId);
		assertNotEquals(first, second);
	}

	@Test
	void recoversExpiredWorkerLeaseAndSkipsOfflineRider() {
		jdbc.update("""
				UPDATE dispatch_jobs SET status = 'PROCESSING',
					lease_until = CURRENT_TIMESTAMP - INTERVAL '1 second', lease_token = ?
				WHERE order_id = ?
				""", UUID.randomUUID(), orderId);
		redis.opsForZSet().add("tomato:riders:last_seen", firstRiderId.toString(),
				System.currentTimeMillis() - 61_000);
		worker.poll();
		assertEquals(secondRiderId, jdbc.queryForObject(
				"SELECT rider_id FROM dispatch_offers WHERE order_id = ? AND status = 'PENDING'",
				UUID.class, orderId));
		assertEquals(1, jdbc.queryForObject(
				"SELECT attempts FROM dispatch_jobs WHERE order_id = ?", Integer.class, orderId));
	}

	@Test
	void completesOutdatedJobWithoutOfferingAnAssignedOrder() {
		jdbc.update("UPDATE orders SET rider_id = ? WHERE id = ?", firstRiderId, orderId);
		worker.poll();
		assertEquals("COMPLETED", jdbc.queryForObject(
				"SELECT status FROM dispatch_jobs WHERE order_id = ?", String.class, orderId));
		assertEquals(0, jdbc.queryForObject(
				"SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, orderId));
	}
}
