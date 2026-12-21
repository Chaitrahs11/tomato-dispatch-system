package com.tomato.dispatch.entity;

import java.math.BigDecimal;
import java.time.Instant;
import java.util.UUID;

import jakarta.persistence.Column;
import jakarta.persistence.Entity;
import jakarta.persistence.Id;
import jakarta.persistence.Table;

@Entity
@Table(name = "payment_events")
public class PaymentEvent {

	@Id
	@Column(name = "event_id")
	private String eventId;

	@Column(name = "order_id", nullable = false)
	private UUID orderId;

	@Column(nullable = false, precision = 12, scale = 2)
	private BigDecimal amount;

	@Column(name = "payload_hash", nullable = false)
	private String payloadHash;

	@Column(name = "processed_at", nullable = false)
	private Instant processedAt;

	protected PaymentEvent() {
	}

	public PaymentEvent(String eventId, UUID orderId, BigDecimal amount, String payloadHash) {
		this.eventId = eventId;
		this.orderId = orderId;
		this.amount = amount;
		this.payloadHash = payloadHash;
		this.processedAt = Instant.now();
	}

	public String getEventId() { return eventId; }
	public UUID getOrderId() { return orderId; }
	public BigDecimal getAmount() { return amount; }
	public String getPayloadHash() { return payloadHash; }
}
