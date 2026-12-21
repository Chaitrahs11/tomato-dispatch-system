package com.tomato.dispatch.repository;

import com.tomato.dispatch.entity.OrderIdempotency;
import org.springframework.data.jpa.repository.JpaRepository;

public interface OrderIdempotencyRepository
		extends JpaRepository<OrderIdempotency, OrderIdempotency.Key> {
}
