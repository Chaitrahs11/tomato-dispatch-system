package com.tomato.dispatch.entity;

import java.io.Serializable;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.IdClass;
import jakarta.persistence.Table;

@Entity
@Table(name = "order_idempotency")
@IdClass(OrderIdempotency.Key.class)
public class OrderIdempotency {

	@Id
	@Column(name = "customer_id")
	private UUID customerId;

	@Id
	@Column(name = "idempotency_key")
	private String idempotencyKey;

	@Column(name = "request_hash", nullable = false)
	private String requestHash;

	@Column(name = "order_id", nullable = false)
	private UUID orderId;

	@Column(name = "created_at", nullable = false)
	private Instant createdAt;

	protected OrderIdempotency() {
	}

	public OrderIdempotency(UUID customerId, String idempotencyKey, String requestHash, UUID orderId) {
		this.customerId = customerId;
		this.idempotencyKey = idempotencyKey;
		this.requestHash = requestHash;
		this.orderId = orderId;
		this.createdAt = Instant.now();
	}

	public String getRequestHash() { return requestHash; }
	public UUID getOrderId() { return orderId; }

	public record Key(UUID customerId, String idempotencyKey) implements Serializable {
	}
}
