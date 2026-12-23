package com.tomato.dispatch.service;

import java.time.Instant;
import java.util.UUID;

import com.tomato.dispatch.repository.RiderLocationStore;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

@Component
public class DispatchWorker {

	private final JdbcTemplate jdbc;
	private final RiderLocationStore locations;
	private final int retryDelaySeconds;
	private final int maxOffersPerOrder;

	public DispatchWorker(JdbcTemplate jdbc, RiderLocationStore locations,
			@Value("${tomato.dispatch.retry-delay-seconds:30}") int retryDelaySeconds,
			@Value("${tomato.dispatch.max-offers-per-order:10}") int maxOffersPerOrder) {
		this.jdbc = jdbc;
		this.locations = locations;
		if (retryDelaySeconds < 0 || maxOffersPerOrder < 1) {
			throw new IllegalArgumentException("Dispatch retry delay must be non-negative and offer limit positive");
		}
		this.retryDelaySeconds = retryDelaySeconds;
		this.maxOffersPerOrder = maxOffersPerOrder;
	}

	@Transactional
	public boolean poll() {
		var job = jdbc.query("""
				SELECT id, order_id
				FROM dispatch_jobs
				WHERE (status = 'PENDING' AND run_at <= CURRENT_TIMESTAMP)
				   OR (status = 'PROCESSING' AND lease_until <= CURRENT_TIMESTAMP)
				ORDER BY run_at
				FOR UPDATE SKIP LOCKED
				LIMIT 1
				""", rs -> rs.next() ? new JobRow(
						rs.getObject("id", UUID.class),
						rs.getObject("order_id", UUID.class)) : null);
		if (job == null) {
			return false;
		}

		UUID leaseToken = UUID.randomUUID();
		jdbc.update("""
				UPDATE dispatch_jobs
				SET status = 'PROCESSING', lease_until = CURRENT_TIMESTAMP + INTERVAL '60 seconds',
					lease_token = ?, attempts = attempts + 1
				WHERE id = ?
				""", leaseToken, job.id());

		process(job);
		return true;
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
			complete(job.id());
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
						SET status = 'PENDING',
							run_at = CURRENT_TIMESTAMP + (? * INTERVAL '1 second'),
							lease_until = NULL, lease_token = NULL
						WHERE id = ?
						""", retryDelaySeconds, job.id());
			}
			return;
		}

		double latitude = ((Number) order.get("latitude")).doubleValue();
		double longitude = ((Number) order.get("longitude")).doubleValue();
		var nearby = locations.nearby(latitude, longitude, 10);
		Integer offerCount = jdbc.queryForObject(
				"SELECT COUNT(*) FROM dispatch_offers WHERE order_id = ?", Integer.class, job.orderId());
		if (offerCount != null && offerCount >= maxOffersPerOrder) {
			jdbc.update("""
					UPDATE dispatch_jobs
					SET status = 'FAILED', lease_until = NULL, lease_token = NULL
					WHERE id = ?
					""", job.id());
			return;
		}

		for (UUID riderId : nearby) {
			if (!hasOfferHistory(job.orderId(), riderId) && isEligible(riderId)
					&& createOffer(job, riderId, 1)) {
				return;
			}
		}

		for (UUID riderId : nearby) {
			if (hasTimedOutOffer(job.orderId(), riderId) && isEligible(riderId)) {
				Integer nextRound = jdbc.queryForObject("""
						SELECT COALESCE(MAX(dispatch_round), 0) + 1
						FROM dispatch_offers WHERE order_id = ? AND rider_id = ?
						""", Integer.class, job.orderId(), riderId);
				if (createOffer(job, riderId, nextRound)) {
					return;
				}
			}
		}

		jdbc.update("""
				UPDATE dispatch_jobs
				SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '30 seconds',
					lease_until = NULL, lease_token = NULL
				WHERE id = ?
				""", job.id());
	}

	private boolean hasOfferHistory(UUID orderId, UUID riderId) {
		Integer count = jdbc.queryForObject("""
				SELECT COUNT(*) FROM dispatch_offers
				WHERE order_id = ? AND rider_id = ?
				""", Integer.class, orderId, riderId);
		return count != null && count > 0;
	}

	private boolean hasTimedOutOffer(UUID orderId, UUID riderId) {
		Integer declined = jdbc.queryForObject("""
				SELECT COUNT(*) FROM dispatch_offers
				WHERE order_id = ? AND rider_id = ? AND status = 'REJECTED'
				""", Integer.class, orderId, riderId);
		if (declined != null && declined > 0) {
			return false;
		}
		Integer active = jdbc.queryForObject("""
				SELECT COUNT(*) FROM dispatch_offers
				WHERE order_id = ? AND rider_id = ? AND status IN ('PENDING', 'ACCEPTED')
				""", Integer.class, orderId, riderId);
		if (active != null && active > 0) {
			return false;
		}
		Integer expired = jdbc.queryForObject("""
				SELECT COUNT(*) FROM (
					SELECT status, expires_at FROM dispatch_offers
					WHERE order_id = ? AND rider_id = ?
					ORDER BY dispatch_round DESC LIMIT 1
				) latest
				WHERE status = 'EXPIRED'
				  AND expires_at <= CURRENT_TIMESTAMP - (? * INTERVAL '1 second')
				""", Integer.class, orderId, riderId, retryDelaySeconds);
		return expired != null && expired > 0;
	}

	private boolean isEligible(UUID riderId) {
		var rider = jdbc.queryForObject("""
				SELECT capacity, active_assignments FROM riders WHERE id = ?
				""", (rs, row) -> new RiderCapacity(
						rs.getInt("capacity"), rs.getInt("active_assignments")), riderId);
		return rider.activeAssignments() < rider.capacity();
	}

	private boolean createOffer(JobRow job, UUID riderId, Integer round) {
		int inserted = jdbc.update("""
				INSERT INTO dispatch_offers
					(id, order_id, rider_id, status, created_at, expires_at, dispatch_round)
				VALUES (?, ?, ?, 'PENDING', CURRENT_TIMESTAMP,
					CURRENT_TIMESTAMP + INTERVAL '30 seconds', ?)
				ON CONFLICT DO NOTHING
				""", UUID.randomUUID(), job.orderId(), riderId, round);
		if (inserted == 0) {
			return false;
		}
		jdbc.update("""
				UPDATE dispatch_jobs
				SET status = 'PENDING', run_at = CURRENT_TIMESTAMP + INTERVAL '30 seconds',
					lease_until = NULL, lease_token = NULL
				WHERE id = ?
				""", job.id());
		return true;
	}

	private void complete(UUID jobId) {
		jdbc.update("""
				UPDATE dispatch_jobs SET status = 'COMPLETED', lease_until = NULL, lease_token = NULL
				WHERE id = ?
				""", jobId);
	}

	private record JobRow(UUID id, UUID orderId) {
	}

	private record PendingOffer(UUID offerId, Instant expiresAt) {
	}

	private record RiderCapacity(int capacity, int activeAssignments) {
	}
}
