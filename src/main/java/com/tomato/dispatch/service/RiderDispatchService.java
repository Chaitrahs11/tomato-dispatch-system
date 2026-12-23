package com.tomato.dispatch.service;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.tomato.dispatch.dto.RiderOfferResponse;
import com.tomato.dispatch.dto.RiderOfferResponse.RiderOffer;
import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.repository.RiderLocationStore;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

@Service
public class RiderDispatchService {

	private final JdbcTemplate jdbc;
	private final RiderLocationStore locations;
	private final TrackingService tracking;

	public RiderDispatchService(JdbcTemplate jdbc, RiderLocationStore locations, TrackingService tracking) {
		this.jdbc = jdbc;
		this.locations = locations;
		this.tracking = tracking;
	}

	public void updateLocation(Jwt jwt, UUID riderId, double latitude, double longitude) {
		requireRider(jwt, riderId);
		Integer count = jdbc.queryForObject("SELECT COUNT(*) FROM riders WHERE id = ?", Integer.class, riderId);
		if (count == null || count == 0) {
			throw new ApiConflictException("RIDER_NOT_FOUND", "Rider was not found");
		}
		locations.save(riderId, latitude, longitude);
		List<UUID> orderIds = jdbc.query("""
				SELECT id FROM orders WHERE rider_id = ? AND status IN ('READY', 'PICKED_UP')
				""", (rs, row) -> rs.getObject("id", UUID.class), riderId);
		orderIds.forEach(orderId -> tracking.publishAfterCommit(orderId, "location"));
	}

	public RiderOfferResponse offers(Jwt jwt, UUID riderId) {
		requireRider(jwt, riderId);
		List<RiderOffer> offers = jdbc.query("""
				SELECT id, order_id FROM dispatch_offers
				WHERE rider_id = ? AND status = 'PENDING' AND expires_at > CURRENT_TIMESTAMP
				ORDER BY created_at
				""", (rs, row) -> new RiderOffer(rs.getObject("id", UUID.class),
						rs.getObject("order_id", UUID.class)), riderId);
		return new RiderOfferResponse(offers);
	}

	@Transactional
	public void accept(Jwt jwt, UUID riderId, UUID offerId) {
		requireRider(jwt, riderId);
		UUID orderId = jdbc.queryForObject(
				"SELECT order_id FROM dispatch_offers WHERE id = ?", UUID.class, offerId);
		var order = jdbc.queryForMap("""
				SELECT status, payment_status, rider_id FROM orders WHERE id = ? FOR UPDATE
				""", orderId);
		var offer = jdbc.queryForObject("""
				SELECT order_id, rider_id, status, expires_at
				FROM dispatch_offers
				WHERE id = ? FOR UPDATE
				""", (rs, row) -> new OfferRow(
						rs.getObject("order_id", UUID.class),
						rs.getObject("rider_id", UUID.class),
						rs.getString("status"),
						rs.getTimestamp("expires_at").toInstant()), offerId);
		if (!riderId.equals(offer.riderId()) || !"PENDING".equals(offer.status())) {
			throw new ApiConflictException("OFFER_NOT_ACTIVE", "Offer is not active");
		}
		if (offer.expiresAt().isBefore(Instant.now()) || offer.expiresAt().equals(Instant.now())) {
			throw new ApiConflictException("OFFER_EXPIRED", "Offer expired");
		}

		if (!"READY".equals(order.get("status"))) {
			throw new ApiConflictException("ORDER_NOT_DISPATCHABLE", "Order is no longer dispatchable");
		}
		if (!"SUCCEEDED".equals(order.get("payment_status")) || order.get("rider_id") != null) {
			throw new ApiConflictException("OFFER_NOT_ACTIVE", "Order is already assigned or unpaid");
		}

		var rider = jdbc.queryForObject("""
				SELECT capacity, active_assignments FROM riders WHERE id = ? FOR UPDATE
				""", (rs, row) -> new RiderRow(rs.getInt("capacity"),
						rs.getInt("active_assignments")), riderId);
		if (rider.activeAssignments() >= rider.capacity()) {
			throw new ApiConflictException("RIDER_AT_CAPACITY", "Rider has no available capacity");
		}
		jdbc.update("UPDATE dispatch_offers SET status = 'ACCEPTED' WHERE id = ?", offerId);
		jdbc.update("UPDATE riders SET active_assignments = active_assignments + 1 WHERE id = ?", riderId);
		jdbc.update("UPDATE orders SET rider_id = ?, updated_at = CURRENT_TIMESTAMP WHERE id = ?",
				riderId, orderId);
		jdbc.update("UPDATE dispatch_jobs SET status = 'COMPLETED', lease_until = NULL, lease_token = NULL "
				+ "WHERE order_id = ?", offer.orderId());
		tracking.publishAfterCommit(orderId, "status");
	}

	@Transactional
	public void decline(Jwt jwt, UUID riderId, UUID offerId) {
		requireRider(jwt, riderId);
		var offer = jdbc.queryForObject("""
				SELECT order_id, rider_id, status, expires_at
				FROM dispatch_offers
				WHERE id = ? FOR UPDATE
				""", (rs, row) -> new OfferRow(
						rs.getObject("order_id", UUID.class),
						rs.getObject("rider_id", UUID.class),
						rs.getString("status"),
						rs.getTimestamp("expires_at").toInstant()), offerId);
		if (!riderId.equals(offer.riderId()) || !"PENDING".equals(offer.status())) {
			throw new ApiConflictException("OFFER_NOT_ACTIVE", "Offer is not active");
		}
		if (offer.expiresAt().isBefore(Instant.now())) {
			throw new ApiConflictException("OFFER_EXPIRED", "Offer expired");
		}
		jdbc.update("UPDATE dispatch_offers SET status = 'REJECTED' WHERE id = ?", offerId);
		jdbc.update("UPDATE dispatch_jobs SET status = 'PENDING', run_at = CURRENT_TIMESTAMP, "
				+ "lease_until = NULL, lease_token = NULL WHERE order_id = ?", offer.orderId());
	}

	private static void requireRider(Jwt jwt, UUID riderId) {
		var roles = jwt.getClaimAsStringList("roles");
		if (roles == null || roles.isEmpty() || !UserRole.RIDER.name().equals(roles.get(0))
				|| !riderId.toString().equals(jwt.getSubject())) {
			throw new ApiConflictException("FORBIDDEN", "Rider authentication is required");
		}
	}

	private record OfferRow(UUID orderId, UUID riderId, String status, Instant expiresAt) {
	}

	private record RiderRow(int capacity, int activeAssignments) {
	}
}
