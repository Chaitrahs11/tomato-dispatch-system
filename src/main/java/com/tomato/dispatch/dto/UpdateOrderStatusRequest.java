package com.tomato.dispatch.dto;

import com.tomato.dispatch.model.OrderStatus;
import jakarta.validation.constraints.NotNull;

public record UpdateOrderStatusRequest(@NotNull OrderStatus status) {
}
