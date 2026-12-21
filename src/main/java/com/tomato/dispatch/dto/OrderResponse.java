package com.tomato.dispatch.dto;

import java.math.BigDecimal;
import java.util.UUID;

import com.tomato.dispatch.entity.Order;
import com.tomato.dispatch.model.OrderStatus;
import com.tomato.dispatch.model.PaymentStatus;

public record OrderResponse(UUID id, UUID customerId, UUID restaurantId, UUID riderId,
		OrderStatus status, PaymentStatus paymentStatus, BigDecimal total,
		double destinationLatitude, double destinationLongitude) {

	public static OrderResponse from(Order order) {
		return new OrderResponse(order.getId(), order.getCustomerId(), order.getRestaurantId(),
				order.getRiderId(), order.getStatus(), order.getPaymentStatus(), order.getTotal(),
				order.getDestinationLatitude(), order.getDestinationLongitude());
	}
}
