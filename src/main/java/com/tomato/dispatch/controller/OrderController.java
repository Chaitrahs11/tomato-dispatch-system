package com.tomato.dispatch.controller;

import java.util.UUID;

import com.tomato.dispatch.dto.CreateOrderRequest;
import com.tomato.dispatch.dto.OrderResponse;
import com.tomato.dispatch.dto.UpdateOrderStatusRequest;
import com.tomato.dispatch.service.OrderService;
import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/orders")
public class OrderController {

	private final OrderService orders;

	public OrderController(OrderService orders) {
		this.orders = orders;
	}

	@PostMapping
	public OrderResponse create(@AuthenticationPrincipal Jwt jwt,
			@RequestHeader(value = "Idempotency-Key", required = false) String idempotencyKey,
			@Valid @RequestBody CreateOrderRequest request) {
		return orders.create(jwt, idempotencyKey, request);
	}

	@PostMapping("/{id}/status")
	public OrderResponse updateStatus(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
			@Valid @RequestBody UpdateOrderStatusRequest request) {
		return orders.updateStatus(jwt, id, request.status());
	}

	@GetMapping("/{id}")
	public OrderResponse get(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
		return orders.get(jwt, id);
	}
}
