package com.tomato.dispatch.service;

import java.time.Instant;
import java.util.UUID;

import com.tomato.dispatch.repository.RiderLocationStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class DispatchWorker {

	private final JdbcTemplate jdbc;
	private final RiderLocationStore locations;

	public DispatchWorker(JdbcTemplate jdbc, RiderLocationStore locations) {
		this.jdbc = jdbc;
		this.locations = locations;
	}

	@Scheduled(fixedDelay = 1000)
	@Transactional
	public void poll() {
		var job = jdbc.query("""
				SELECT id, order_id, attempts
				FROM dispatch_jobs
				WHERE (status = 'PENDING' AND run_at <= CURRENT_TIMESTAMP)
				   OR (status = 'PROCESSING' AND lease_until <= CURRENT_TIMESTAMP)
				ORDER BY run_at
				FOR UPDATE SKIP LOCKED
				LIMIT 1
				""", rs -> rs.next() ? new JobRow(
						rs.getObject("id", UUID.class),
						rs.getObject("order_id", UUID.class),
						rs.getInt("attempts")) : null);
		if (job == null) {
			return;
		}

		UUID leaseToken = UUID.randomUUID();
		jdbc.update("""
				UPDATE dispatch_jobs
				SET status = 'PROCESSING', lease_until = CURRENT_TIMESTAMP + INTERVAL '60 seconds',
					lease_token = ?, attempts = attempts + 1
				WHERE id = ?
				""", leaseToken, job.id());

		try {
			process(job);
		}
		catch (RuntimeException ex) {
			jdbc.update("""
					UPDATE dispatch_jobs
					SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '5 seconds',
						lease_until = NULL, lease_token = NULL
					WHERE id = ?
					""", job.id());
		}
	}

	private void process(JobRow job) {
		var order = jdbc.queryForMap("""
				SELECT o.id, o.restaurant_id, o.status, o.payment_status, o.rider_id,
				       r.latitude, r.longitude
				FROM orders o
				JOIN restaurants r ON r.id = o.restaurant_id
				WHERE o.id = ?
				FOR UPDATE OF o
				""", job.orderId());
		if (!"READY".equals(order.get("status")) || !"SUCCEEDED".equals(order.get("payment_status"))
				|| order.get("rider_id") != null) {
			jdbc.update("UPDATE dispatch_jobs SET status = 'COMPLETED', lease_until = NULL, "
					+ "lease_token = NULL WHERE id = ?", job.id());
			return;
		}

		var pending = jdbc.query("""
				SELECT id, expires_at FROM dispatch_offers
				WHERE order_id = ? AND status = 'PENDING'
				""", (rs, row) -> new PendingOffer(rs.getObject("id", UUID.class),
						rs.getTimestamp("expires_at").toInstant()), job.orderId());
		if (!pending.isEmpty()) {
			PendingOffer offer = pending.get(0);
			if (offer.expiresAt().isAfter(Instant.now())) {
				jdbc.update("""
						UPDATE dispatch_jobs
						SET status = 'PENDING', run_at = ?, lease_until = NULL, lease_token = NULL
						WHERE id = ?
						""", java.sql.Timestamp.from(offer.expiresAt()), job.id());
			}
			else {
				jdbc.update("UPDATE dispatch_offers SET status = 'EXPIRED' WHERE id = ?", offer.offerId());
				jdbc.update("""
						UPDATE dispatch_jobs
						SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '5 seconds',
							lease_until = NULL, lease_token = NULL
						WHERE id = ?
						""", job.id());
			}
			return;
		}

		double latitude = ((Number) order.get("latitude")).doubleValue();
		double longitude = ((Number) order.get("longitude")).doubleValue();
		var nearby = locations.nearby(latitude, longitude, 10);
		for (UUID riderId : nearby) {
			Integer rejected = jdbc.queryForObject("""
					SELECT COUNT(*) FROM dispatch_offers
					WHERE order_id = ? AND rider_id = ? AND status = 'REJECTED'
					""", Integer.class, job.orderId(), riderId);
			if (rejected != null && rejected > 0) {
				continue;
			}
			Integer alreadyOffered = jdbc.queryForObject("""
					SELECT COUNT(*) FROM dispatch_offers
					WHERE order_id = ? AND rider_id = ? AND status IN ('PENDING', 'ACCEPTED')
					""", Integer.class, job.orderId(), riderId);
			if (alreadyOffered != null && alreadyOffered > 0) {
				continue;
			}
			var rider = jdbc.queryForObject("""
					SELECT capacity, active_assignments FROM riders WHERE id = ?
					""", (rs, row) -> new RiderCapacity(
							rs.getInt("capacity"), rs.getInt("active_assignments")), riderId);
			if (rider.activeAssignments() >= rider.capacity()) {
				continue;
			}

			UUID offerId = UUID.randomUUID();
			try {
				jdbc.update("""
						INSERT INTO dispatch_offers
							(id, order_id, rider_id, status, created_at, expires_at, dispatch_round)
						VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP,
							CURRENT_TIMESTAMP + INTERVAL '30 seconds', 1)
						""", offerId, job.orderId(), riderId);
			}
			catch (RuntimeException ex) {
				continue;
			}
			jdbc.update("""
					UPDATE dispatch_jobs
					SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '30 seconds',
						lease_until = NULL, lease_token = NULL
					WHERE id = ?
					""", job.id());
			return;
		}

		if (job.attempts() >= 10) {
			jdbc.update("""
					UPDATE dispatch_jobs
					SET status = 'FAILED', lease_until = NULL, lease_token = NULL
					WHERE id = ?
					""", job.id());
		}
		else {
			jdbc.update("""
					UPDATE dispatch_jobs
					SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '5 seconds',
						lease_until = NULL, lease_token = NULL
					WHERE id = ?
					""", job.id());
		}
	}

	private record JobRow(UUID id, UUID orderId, int attempts) {
	}

	private record PendingOffer(UUID offerId, Instant expiresAt) {
	}

	private record RiderCapacity(int capacity, int activeAssignments) {
	}
}
