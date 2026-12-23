package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.math.BigDecimal;
import java.util.UUID;

import com.tomato.dispatch.entity.Order;
import com.tomato.dispatch.model.OrderStatus;
import org.junit.jupiter.api.Test;

class OrderStateTests {

	@Test
	void allowsOnlyTheDefinedForwardTransitions() {
		Order order = new Order(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), 12.97, 77.59);

		assertFalse(order.transitionTo(OrderStatus.READY));
		order.markPaymentSucceeded();
		assertTrue(order.transitionTo(OrderStatus.ACCEPTED));
		assertTrue(order.transitionTo(OrderStatus.READY));
		assertTrue(order.transitionTo(OrderStatus.PICKED_UP));
		assertTrue(order.transitionTo(OrderStatus.DELIVERED));
		assertFalse(order.transitionTo(OrderStatus.CANCELLED));
	}

	@Test
	void preventsAcceptanceBeforePayment() {
		Order order = new Order(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), 12.97, 77.59);
		assertThrows(IllegalStateException.class, order::acceptAfterPayment);
	}

	@Test
	void allowsCancellationBeforePickup() {
		Order placed = new Order(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), 12.97, 77.59);
		assertTrue(placed.transitionTo(OrderStatus.CANCELLED));

		Order ready = new Order(UUID.randomUUID(), UUID.randomUUID(), new BigDecimal("100"), 12.97, 77.59);
		ready.markPaymentSucceeded();
		ready.acceptAfterPayment();
		ready.transitionTo(OrderStatus.READY);
		assertTrue(ready.transitionTo(OrderStatus.CANCELLED));
	}
}
