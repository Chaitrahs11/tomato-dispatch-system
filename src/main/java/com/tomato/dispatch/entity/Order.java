package com.tomato.dispatch.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import com.tomato.dispatch.model.OrderStatus;
import com.tomato.dispatch.model.PaymentStatus;
import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.EnumType;
import jakarta.persistence.Enumerated;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "orders")
public class Order {

	@Id
	private UUID id;

	@Column(name = "customer_id", nullable = false)
	private UUID customerId;

	@Column(name = "restaurant_id", nullable = false)
	private UUID restaurantId;

	@Column(name = "rider_id")
	private UUID riderId;

	@Enumerated(EnumType.STRING)
	@Column(nullable = false)
	private OrderStatus status;

	@Enumerated(EnumType.STRING)
	@Column(name = "payment_status", nullable = false)
	private PaymentStatus paymentStatus;

	@Column(nullable = false, precision = 12, scale = 2)
	private BigDecimal total;

	@Column(name = "destination_latitude", nullable = false)
	private double destinationLatitude;

	@Column(name = "destination_longitude", nullable = false)
	private double destinationLongitude;

	@Column(name = "created_at", nullable = false, updatable = false)
	private Instant createdAt;

	@Column(name = "updated_at", nullable = false)
	private Instant updatedAt;

	protected Order() {
	}

	public Order(UUID customerId, UUID restaurantId, BigDecimal total,
			double destinationLatitude, double destinationLongitude) {
		this.id = UUID.randomUUID();
		this.customerId = customerId;
		this.restaurantId = restaurantId;
		this.status = OrderStatus.PLACED;
		this.paymentStatus = PaymentStatus.PENDING;
		this.total = total;
		this.destinationLatitude = destinationLatitude;
		this.destinationLongitude = destinationLongitude;
		this.createdAt = Instant.now();
		this.updatedAt = this.createdAt;
	}

	public UUID getId() { return id; }
	public UUID getCustomerId() { return customerId; }
	public UUID getRestaurantId() { return restaurantId; }
	public UUID getRiderId() { return riderId; }
	public OrderStatus getStatus() { return status; }
	public PaymentStatus getPaymentStatus() { return paymentStatus; }
	public BigDecimal getTotal() { return total; }
	public double getDestinationLatitude() { return destinationLatitude; }
	public double getDestinationLongitude() { return destinationLongitude; }

	public boolean transitionTo(OrderStatus next) {
		Instant now = Instant.now();
		boolean legal = switch (status) {
			case PLACED -> next == OrderStatus.CANCELLED
					|| next == OrderStatus.ACCEPTED && paymentStatus == PaymentStatus.SUCCEEDED;
			case ACCEPTED -> next == OrderStatus.READY || next == OrderStatus.CANCELLED;
			case READY -> next == OrderStatus.PICKED_UP || next == OrderStatus.CANCELLED;
			case PICKED_UP -> next == OrderStatus.DELIVERED;
			case DELIVERED, CANCELLED -> false;
		};
		if (!legal) {
			return false;
		}
		status = next;
		updatedAt = now;
		return true;
	}

	public void markPaymentSucceeded() {
		if (paymentStatus == PaymentStatus.PENDING) {
			paymentStatus = PaymentStatus.SUCCEEDED;
			updatedAt = Instant.now();
		}
	}

	public void acceptAfterPayment() {
		if (paymentStatus != PaymentStatus.SUCCEEDED || status != OrderStatus.PLACED) {
			throw new IllegalStateException("Order cannot be accepted");
		}
		status = OrderStatus.ACCEPTED;
		updatedAt = Instant.now();
	}

	public void assignRider(UUID riderId) {
		if (status != OrderStatus.ACCEPTED || this.riderId != null) {
			throw new IllegalStateException("Rider cannot be assigned");
		}
		this.riderId = riderId;
		updatedAt = Instant.now();
	}
}
