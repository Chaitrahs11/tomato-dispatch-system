package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Savepoint;
import java.sql.Statement;
import java.util.UUID;
import javax.sql.DataSource;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.ApplicationContext;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;

@SpringBootTest(properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
class TomatoDispatchSystemApplicationTests {

	@Autowired
	private DataSource dataSource;

	@Autowired
	private RedisConnectionFactory redisConnectionFactory;

	@Autowired
	private ApplicationContext applicationContext;

	@Test
	void contextLoads() {
		assertTrue(applicationContext.getBeansOfType(
				com.tomato.dispatch.controller.EvalActorsController.class).isEmpty());
	}

	@Test
	void connectsToPostgres() throws Exception {
		try (Connection connection = dataSource.getConnection();
				Statement statement = connection.createStatement();
				ResultSet result = statement.executeQuery("SELECT 1")) {
			assertTrue(result.next());
			assertEquals(1, result.getInt(1));
		}
	}

	@Test
	void appliesMigrations() throws Exception {
		try (Connection connection = dataSource.getConnection();
				Statement statement = connection.createStatement();
				ResultSet result = statement.executeQuery(
						"SELECT COUNT(*) FROM flyway_schema_history WHERE version IN ('1', '2') AND success")) {
			assertTrue(result.next());
			assertEquals(2, result.getInt(1));
		}
	}

	@Test
	void rejectsAssignmentsAboveRiderCapacity() throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			try {
				UUID riderId = UUID.randomUUID();
				try (PreparedStatement user = connection.prepareStatement(
						"INSERT INTO app_users (id, role) VALUES (?, 'RIDER')")) {
					user.setObject(1, riderId);
					user.executeUpdate();
				}
				try (PreparedStatement rider = connection.prepareStatement(
						"INSERT INTO riders (id, capacity, active_assignments) VALUES (?, 1, 2)")) {
					rider.setObject(1, riderId);
					SQLException error = assertThrows(SQLException.class, rider::executeUpdate);
					assertEquals("23514", error.getSQLState());
				}
			}
			finally {
				connection.rollback();
			}
		}
	}

	@Test
	void rejectsAcceptedOrderWithPendingPayment() throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			try {
				UUID customerId = UUID.randomUUID();
				UUID restaurantId = UUID.randomUUID();
				try (PreparedStatement user = connection.prepareStatement(
						"INSERT INTO app_users (id, role) VALUES (?, ?)")) {
					user.setObject(1, customerId);
					user.setString(2, "CUSTOMER");
					user.executeUpdate();
					user.setObject(1, restaurantId);
					user.setString(2, "RESTAURANT");
					user.executeUpdate();
				}
				try (PreparedStatement restaurant = connection.prepareStatement(
						"INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0, 0)")) {
					restaurant.setObject(1, restaurantId);
					restaurant.executeUpdate();
				}
				try (PreparedStatement order = connection.prepareStatement(
						"INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total, "
								+ "destination_latitude, destination_longitude) "
								+ "VALUES (?, ?, ?, 'ACCEPTED', 'PENDING', 1, 0, 0)")) {
					order.setObject(1, UUID.randomUUID());
					order.setObject(2, customerId);
					order.setObject(3, restaurantId);
					SQLException error = assertThrows(SQLException.class, order::executeUpdate);
					assertEquals("23514", error.getSQLState());
				}
			}
			finally {
				connection.rollback();
			}
		}
	}

	@Test
	void onlyOffersAnOrderToARiderOncePerRound() throws Exception {
		try (Connection connection = dataSource.getConnection()) {
			connection.setAutoCommit(false);
			try {
				UUID customerId = UUID.randomUUID();
				UUID restaurantId = UUID.randomUUID();
				UUID riderId = UUID.randomUUID();
				UUID orderId = UUID.randomUUID();
				try (PreparedStatement user = connection.prepareStatement(
						"INSERT INTO app_users (id, role) VALUES (?, ?)")) {
					user.setObject(1, customerId);
					user.setString(2, "CUSTOMER");
					user.executeUpdate();
					user.setObject(1, restaurantId);
					user.setString(2, "RESTAURANT");
					user.executeUpdate();
					user.setObject(1, riderId);
					user.setString(2, "RIDER");
					user.executeUpdate();
				}
				try (PreparedStatement restaurant = connection.prepareStatement(
						"INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0, 0)")) {
					restaurant.setObject(1, restaurantId);
					restaurant.executeUpdate();
				}
				try (PreparedStatement rider = connection.prepareStatement(
						"INSERT INTO riders (id, capacity) VALUES (?, 1)")) {
					rider.setObject(1, riderId);
					rider.executeUpdate();
				}
				try (PreparedStatement order = connection.prepareStatement(
						"INSERT INTO orders (id, customer_id, restaurant_id, status, payment_status, total, "
								+ "destination_latitude, destination_longitude) "
								+ "VALUES (?, ?, ?, 'READY', 'SUCCEEDED', 1, 0, 0)")) {
					order.setObject(1, orderId);
					order.setObject(2, customerId);
					order.setObject(3, restaurantId);
					order.executeUpdate();
				}
				try (PreparedStatement offer = connection.prepareStatement(
						"INSERT INTO dispatch_offers (id, order_id, rider_id, status, expires_at, dispatch_round) "
								+ "VALUES (?, ?, ?, 'EXPIRED', CURRENT_TIMESTAMP + INTERVAL '30 seconds', ?)")) {
					offer.setObject(1, UUID.randomUUID());
					offer.setObject(2, orderId);
					offer.setObject(3, riderId);
					offer.setInt(4, 1);
					offer.executeUpdate();

					Savepoint beforeDuplicate = connection.setSavepoint();
					offer.setObject(1, UUID.randomUUID());
					SQLException error = assertThrows(SQLException.class, offer::executeUpdate);
					assertEquals("23505", error.getSQLState());
					connection.rollback(beforeDuplicate);

					offer.setObject(1, UUID.randomUUID());
					offer.setInt(4, 2);
					assertEquals(1, offer.executeUpdate());
				}
			}
			finally {
				connection.rollback();
			}
		}
	}

	@Test
	void connectsToRedis() {
		try (RedisConnection connection = redisConnectionFactory.getConnection()) {
			assertEquals("PONG", connection.ping());
		}
	}

}
