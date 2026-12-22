package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.service.JwtTokenService;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
class TrackingIntegrationTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private JwtTokenService tokens;

	@Autowired
	private RiderLocationStore locations;

	private UUID customerId;
	private UUID restaurantId;
	private UUID riderId;
	private UUID orderId;

	@BeforeEach
	void createAssignedOrder() {
		customerId = UUID.randomUUID();
		restaurantId = UUID.randomUUID();
		riderId = UUID.randomUUID();
		orderId = UUID.randomUUID();
		jdbc.update("INSERT INTO app_users (id, role) VALUES (?, 'CUSTOMER'), (?, 'RESTAURANT'), (?, 'RIDER')",
				customerId, restaurantId, riderId);
		jdbc.update("INSERT INTO restaurants (id, latitude, longitude) VALUES (?, 0.1, 0.1)", restaurantId);
		jdbc.update("INSERT INTO riders (id, capacity, active_assignments) VALUES (?, 2, 1)", riderId);
		jdbc.update("""
				INSERT INTO orders (id, customer_id, restaurant_id, rider_id, status, payment_status, total,
					destination_latitude, destination_longitude)
				VALUES (?, ?, ?, ?, 'PICKED_UP', 'SUCCEEDED', 49.50, 0.1, 0.1)
				""", orderId, customerId, restaurantId, riderId);
	}

	@AfterEach
	void cleanUp() {
		locations.remove(List.of(riderId));
		jdbc.update("DELETE FROM orders WHERE id = ?", orderId);
		jdbc.update("DELETE FROM riders WHERE id = ?", riderId);
		jdbc.update("DELETE FROM restaurants WHERE id = ?", restaurantId);
		jdbc.update("DELETE FROM app_users WHERE id IN (?, ?, ?)", customerId, restaurantId, riderId);
	}

	@Test
	@Timeout(value = 20, unit = TimeUnit.SECONDS)
	void streamsInitialSnapshotAndSubsequentRiderLocation() throws Exception {
		HttpClient client = HttpClient.newHttpClient();
		String customerToken = tokens.issue(customerId, UserRole.CUSTOMER);
		HttpRequest streamRequest = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
				.header("Authorization", "Bearer " + customerToken)
				.GET()
				.build();
		HttpResponse<InputStream> response = client.send(streamRequest, HttpResponse.BodyHandlers.ofInputStream());
		try (InputStream stream = response.body();
				BufferedReader reader = new BufferedReader(new InputStreamReader(stream, StandardCharsets.UTF_8))) {
			assertEquals(200, response.statusCode());
			String initialEvent = readData(reader);
			assertTrue(initialEvent.contains("\"status\":\"PICKED_UP\""));
			assertTrue(initialEvent.contains("\"rider_location\":null"));

			String riderToken = tokens.issue(riderId, UserRole.RIDER);
			HttpRequest locationRequest = HttpRequest.newBuilder()
					.uri(URI.create("http://localhost:" + port + "/api/riders/" + riderId + "/location"))
					.header("Authorization", "Bearer " + riderToken)
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("{\"lat\":0.0,\"lng\":0.0}"))
					.build();
			assertEquals(200, client.send(locationRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
			assertTrue(locations.freshPosition(riderId).isPresent());

			String locationEvent = readData(reader);
			assertTrue(locationEvent.contains("\"lat\":"), locationEvent);
			assertTrue(locationEvent.contains("\"lng\":"), locationEvent);
			assertTrue(locationEvent.matches("(?s).*\"eta_minutes\":[1-9][0-9]*.*"), locationEvent);

			HttpRequest deliveredRequest = HttpRequest.newBuilder()
					.uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/status"))
					.header("Authorization", "Bearer " + riderToken)
					.header("Content-Type", "application/json")
					.POST(HttpRequest.BodyPublishers.ofString("{\"status\":\"DELIVERED\"}"))
					.build();
			assertEquals(200, client.send(deliveredRequest, HttpResponse.BodyHandlers.discarding()).statusCode());
			assertTrue(readData(reader).contains("\"status\":\"DELIVERED\""));
		}
	}

	@Test
	@Timeout(value = 10, unit = TimeUnit.SECONDS)
	void preventsAnotherCustomerFromTrackingTheOrder() throws Exception {
		String otherCustomerToken = tokens.issue(UUID.randomUUID(), UserRole.CUSTOMER);
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + "/api/orders/" + orderId + "/track"))
				.header("Authorization", "Bearer " + otherCustomerToken)
				.GET().build();
		HttpResponse<Void> response = HttpClient.newHttpClient()
				.send(request, HttpResponse.BodyHandlers.discarding());
		assertEquals(403, response.statusCode());
	}

	private static String readData(BufferedReader reader) throws Exception {
		String line;
		while ((line = reader.readLine()) != null) {
			if (line.startsWith("data:")) {
				return line.substring("data:".length()).trim();
			}
		}
		throw new IllegalStateException("SSE stream closed before sending data");
	}
}
