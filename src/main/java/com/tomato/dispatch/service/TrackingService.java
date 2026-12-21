package com.tomato.dispatch.service;

import java.io.IOException;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ConcurrentHashMap;

import com.tomato.dispatch.repository.RiderLocationStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@Service
public class TrackingService {

	private final ConcurrentHashMap<UUID, CopyOnWriteArrayList<SseEmitter>> subscribers =
			new ConcurrentHashMap<>();
	private final JdbcTemplate jdbc;
	private final RiderLocationStore locations;

	public TrackingService(JdbcTemplate jdbc, RiderLocationStore locations) {
		this.jdbc = jdbc;
		this.locations = locations;
	}

	public SseEmitter subscribe(UUID orderId, UUID currentActorId) {
		var order = jdbc.queryForMap("""
				SELECT customer_id, rider_id, status FROM orders WHERE id = ?
				""", orderId);
		if (!currentActorId.equals(order.get("customer_id")) && order.get("rider_id") != null
				&& !currentActorId.equals(order.get("rider_id"))) {
			throw new ApiConflictException("FORBIDDEN", "Order is not accessible");
		}
		SseEmitter emitter = new SseEmitter(0L);
		subscribers.computeIfAbsent(orderId, key -> new CopyOnWriteArrayList<>()).add(emitter);
		emitter.onCompletion(() -> remove(orderId, emitter));
		emitter.onTimeout(() -> remove(orderId, emitter));
		emitter.onError(error -> remove(orderId, emitter));
		send(orderId, emitter);
		return emitter;
	}

	public void publish(UUID orderId, String eventName) {
		List<SseEmitter> emitters = subscribers.getOrDefault(orderId, new CopyOnWriteArrayList<>());
		for (SseEmitter emitter : emitters) {
			send(orderId, emitter, eventName);
		}
	}

	private void send(UUID orderId, SseEmitter emitter) {
		send(orderId, emitter, "status");
	}

	private void send(UUID orderId, SseEmitter emitter, String eventName) {
		try {
			var order = jdbc.queryForMap("""
					SELECT status, rider_id, destination_latitude, destination_longitude
					FROM orders WHERE id = ?
					""", orderId);
			Object riderId = order.get("rider_id");
			emitter.send(SseEmitter.event()
					.name(eventName)
					.data(java.util.Map.of(
							"order_id", orderId,
							"status", order.get("status").toString(),
							"rider_id", riderId == null ? "" : riderId,
							"eta_minutes", estimateEta())));
		}
		catch (IOException | IllegalStateException ex) {
			remove(orderId, emitter);
		}
		catch (org.springframework.dao.EmptyResultDataAccessException ex) {
			remove(orderId, emitter);
		}
	}

	private static int estimateEta() {
		return 8;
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
