package com.tomato.dispatch.service;

import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.HexFormat;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import com.tomato.dispatch.dto.PaymentWebhookRequest;
import com.tomato.dispatch.entity.PaymentEvent;
import com.tomato.dispatch.model.OrderStatus;
import com.tomato.dispatch.model.PaymentStatus;
import com.tomato.dispatch.repository.OrderRepository;
import com.tomato.dispatch.repository.PaymentEventRepository;
import jakarta.validation.Validator;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import tools.jackson.databind.ObjectMapper;

@Service
public class PaymentService {

	private final ObjectMapper mapper;
	private final OrderRepository orders;
	private final PaymentEventRepository events;
	private final JdbcTemplate jdbc;
	private final TrackingService tracking;
	private final Validator validator;
	private final String secret;

	public PaymentService(ObjectMapper mapper, OrderRepository orders, PaymentEventRepository events,
			JdbcTemplate jdbc, TrackingService tracking, Validator validator,
			@Value("${TOMATO_PAYMENT_WEBHOOK_SECRET:whsec_aiopen_r2_test}") String secret) {
		this.mapper = mapper;
		this.orders = orders;
		this.events = events;
		this.jdbc = jdbc;
		this.tracking = tracking;
		this.validator = validator;
		this.secret = secret;
	}

	@Transactional
	public void process(String signatureHeader, byte[] rawBody) {
		Signature signature = parseSignature(signatureHeader);
		verifyTimestamp(signature.timestamp());
		verifySignature(signature, rawBody);

		PaymentWebhookRequest request;
		try {
			request = mapper.readValue(rawBody, PaymentWebhookRequest.class);
		}
		catch (Exception ex) {
			throw new ApiConflictException("INVALID_REQUEST", "Webhook body is invalid");
		}
		if (request == null || !validator.validate(request).isEmpty()) {
			throw new ApiConflictException("INVALID_REQUEST", "Webhook body is invalid");
		}

		String payloadHash = sha256(rawBody);
		var existing = events.findById(request.id());
		if (existing.isPresent()) {
			rejectDuplicate(existing.get(), request, payloadHash);
		}

		if (!"payment.succeeded".equals(request.type())) {
			return;
		}

		var order = orders.findByIdForUpdate(request.data().orderId())
				.orElseThrow(() -> new ApiConflictException("ORDER_NOT_FOUND", "Order was not found"));
		if (order.getTotal().compareTo(request.data().amount()) != 0) {
			throw new ApiConflictException("PAYMENT_AMOUNT_MISMATCH",
					"Payment amount does not match the order total");
		}

		int inserted = jdbc.update("""
				INSERT INTO payment_events (event_id, order_id, amount, payload_hash, processed_at)
				VALUES (?, ?, ?, ?, CURRENT_TIMESTAMP)
				ON CONFLICT (event_id) DO NOTHING
				""", request.id(), order.getId(), request.data().amount(), payloadHash);
		if (inserted == 0) {
			PaymentEvent event = events.findById(request.id())
					.orElseThrow(() -> new IllegalStateException("Conflicting payment event was not found"));
			rejectDuplicate(event, request, payloadHash);
		}

		if (order.getPaymentStatus() == PaymentStatus.PENDING) {
			order.markPaymentSucceeded();
			if (order.getStatus() == OrderStatus.PLACED) {
				order.acceptAfterPayment();
			}
			orders.save(order);
			orders.flush();
			tracking.publishAfterCommit(order.getId(), "status");
		}
	}

	private void rejectDuplicate(PaymentEvent event, PaymentWebhookRequest request, String payloadHash) {
		if (!event.getPayloadHash().equals(payloadHash)
				|| !event.getOrderId().equals(request.data().orderId())
				|| event.getAmount().compareTo(request.data().amount()) != 0) {
			throw new ApiConflictException("WEBHOOK_CONFLICT", "Webhook event conflicts with prior processing");
		}
		throw new ApiConflictException("REPLAYED_WEBHOOK", "Webhook event has already been processed");
	}

	private Signature parseSignature(String header) {
		if (header == null) {
			throw new ApiConflictException("INVALID_SIGNATURE", "Missing X-Signature header");
		}
		long timestamp = 0;
		String value = null;
		for (String part : header.split(",")) {
			String[] pair = part.trim().split("=", 2);
			if (pair.length != 2) {
				throw new ApiConflictException("INVALID_SIGNATURE", "Invalid signature format");
			}
			if ("t".equals(pair[0])) {
				try {
					timestamp = Long.parseLong(pair[1]);
				}
				catch (NumberFormatException ex) {
					throw new ApiConflictException("INVALID_SIGNATURE", "Invalid signature timestamp");
				}
			}
			else if ("v1".equals(pair[0])) {
				value = pair[1].toLowerCase();
			}
		}
		if (timestamp == 0 || value == null) {
			throw new ApiConflictException("INVALID_SIGNATURE", "Invalid signature format");
		}
		return new Signature(timestamp, value);
	}

	private void verifyTimestamp(long timestamp) {
		long now = Instant.now().getEpochSecond();
		long skew = Math.abs(now - timestamp);
		if (skew > 300) {
			throw new ApiConflictException("REPLAYED_WEBHOOK", "Webhook timestamp is outside the allowed window");
		}
	}

	private void verifySignature(Signature signature, byte[] rawBody) {
		try {
			Mac mac = Mac.getInstance("HmacSHA256");
			mac.init(new SecretKeySpec(secret.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
			byte[] digest = mac.doFinal((signature.timestamp() + "." + new String(rawBody, StandardCharsets.UTF_8))
					.getBytes(StandardCharsets.UTF_8));
			String expected = HexFormat.of().formatHex(digest);
			if (!MessageDigest.isEqual(expected.getBytes(StandardCharsets.UTF_8),
					signature.value().getBytes(StandardCharsets.UTF_8))) {
				throw new ApiConflictException("INVALID_SIGNATURE", "Webhook signature does not match");
			}
		}
		catch (ApiConflictException ex) {
			throw ex;
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("HMAC-SHA256 is unavailable", ex);
		}
	}

	private static String sha256(byte[] body) {
		try {
			return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(body));
		}
		catch (GeneralSecurityException ex) {
			throw new IllegalStateException("SHA-256 is unavailable", ex);
		}
	}

	private record Signature(long timestamp, String value) {
	}
}
