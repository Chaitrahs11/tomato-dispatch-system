package com.tomato.dispatch.service;

import java.io.IOException;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;

import com.tomato.dispatch.repository.RiderLocationStore;
import com.tomato.dispatch.repository.RiderLocationStore.RiderPosition;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.EmptyResultDataAccessException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class TrackingService {

	private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> subscribers =
			new ConcurrentHashMap<>();
	private final JdbcTemplate jdbc;
	private final RiderLocationStore locations;
	private final double estimatedSpeedKmh;

	public TrackingService(JdbcTemplate jdbc, RiderLocationStore locations,
			@Value("${tomato.tracking.estimated-speed-kmh:25}") double estimatedSpeedKmh) {
		if (!Double.isFinite(estimatedSpeedKmh) || estimatedSpeedKmh <= 0) {
			throw new IllegalArgumentException("Tracking estimated speed must be positive");
		}
		this.jdbc = jdbc;
		this.locations = locations;
		this.estimatedSpeedKmh = estimatedSpeedKmh;
	}

	public SseEmitter subscribe(UUID orderId, UUID currentActorId) {
		var order = jdbc.queryForMap("""
				SELECT customer_id, rider_id FROM orders WHERE id = ?
				""", orderId);
		Object customerId = order.get("customer_id");
		Object riderId = order.get("rider_id");
		if (!currentActorId.equals(customerId) && !currentActorId.equals(riderId)) {
			throw new ApiConflictException("FORBIDDEN", "Order is not accessible");
		}

		SseEmitter emitter = new SseEmitter(0L);
		subscribers.computeIfAbsent(orderId, key -> new CopyOnWriteArrayList<>()).add(emitter);
		emitter.onCompletion(() -> remove(orderId, emitter));
		emitter.onTimeout(() -> remove(orderId, emitter));
		emitter.onError(error -> remove(orderId, emitter));
		send(orderId, emitter, "status");
		return emitter;
	}

	public void publishAfterCommit(UUID orderId, String eventName) {
		if (TransactionSynchronizationManager.isSynchronizationActive()) {
			TransactionSynchronizationManager.registerSynchronization(new TransactionSynchronization() {
				@Override
				public void afterCommit() {
					publish(orderId, eventName);
				}
			});
		}
		else {
			publish(orderId, eventName);
		}
	}

	@Scheduled(fixedDelay = 15000)
	public void sendHeartbeats() {
		for (Map.Entry<UUID, CopyOnWriteArrayList<SseEmitter>> entry : subscribers.entrySet()) {
			for (SseEmitter emitter : entry.getValue()) {
				try {
					emitter.send(SseEmitter.event().comment("heartbeat"));
				}
				catch (IOException | IllegalStateException ex) {
					remove(entry.getKey(), emitter);
				}
			}
		}
	}

	private void publish(UUID orderId, String eventName) {
		List<SseEmitter> emitters = subscribers.get(orderId);
		if (emitters == null) {
			return;
		}
		for (SseEmitter emitter : emitters) {
			send(orderId, emitter, eventName);
		}
	}

	private void send(UUID orderId, SseEmitter emitter, String eventName) {
		try {
			var order = jdbc.queryForMap("""
					SELECT status, rider_id, destination_latitude, destination_longitude
					FROM orders WHERE id = ?
					""", orderId);
			UUID riderId = (UUID) order.get("rider_id");
			RiderPosition position = riderId == null ? null : locations.freshPosition(riderId).orElse(null);
			String status = order.get("status").toString();

			Map<String, Object> payload = new LinkedHashMap<>();
			payload.put("order_id", orderId);
			payload.put("status", status);
			payload.put("rider_id", riderId);
			payload.put("rider_location", position == null ? null : Map.of(
					"lat", position.latitude(), "lng", position.longitude()));
			payload.put("eta_minutes", estimateEta(status, position, order));
			emitter.send(SseEmitter.event().name(eventName).data(payload));
			if ("DELIVERED".equals(status) || "CANCELLED".equals(status)) {
				remove(orderId, emitter);
				emitter.complete();
			}
		}
		catch (IOException | IllegalStateException ex) {
			remove(orderId, emitter);
		}
		catch (EmptyResultDataAccessException ex) {
			remove(orderId, emitter);
		}
	}

	private Integer estimateEta(String status, RiderPosition position, Map<String, Object> order) {
		if (position == null || !("READY".equals(status) || "PICKED_UP".equals(status))) {
			return null;
		}
		double destinationLatitude = ((Number) order.get("destination_latitude")).doubleValue();
		double destinationLongitude = ((Number) order.get("destination_longitude")).doubleValue();
		double distanceKm = distanceKm(position.latitude(), position.longitude(),
				destinationLatitude, destinationLongitude);
		return (int) Math.ceil(distanceKm / estimatedSpeedKmh * 60);
	}

	private static double distanceKm(double latitude1, double longitude1,
			double latitude2, double longitude2) {
		double latitudeDelta = Math.toRadians(latitude2 - latitude1);
		double longitudeDelta = Math.toRadians(longitude2 - longitude1);
		double a = Math.sin(latitudeDelta / 2) * Math.sin(latitudeDelta / 2)
				+ Math.cos(Math.toRadians(latitude1)) * Math.cos(Math.toRadians(latitude2))
				* Math.sin(longitudeDelta / 2) * Math.sin(longitudeDelta / 2);
		return 6371 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
	}

	private void remove(UUID orderId, SseEmitter emitter) {
		List<SseEmitter> emitters = subscribers.get(orderId);
		if (emitters != null) {
			emitters.remove(emitter);
			if (emitters.isEmpty()) {
				subscribers.remove(orderId, emitters);
			}
		}
	}
}
