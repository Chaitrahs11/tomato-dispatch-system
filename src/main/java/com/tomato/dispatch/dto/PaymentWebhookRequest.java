package com.tomato.dispatch.dto;

import java.math.BigDecimal;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public record PaymentWebhookRequest(
		@NotBlank String id,
		@NotBlank String type,
		@NotNull @Valid PaymentData data) {

	public record PaymentData(
			@JsonProperty("order_id") @NotNull UUID orderId,
			@NotNull @PositiveOrZero BigDecimal amount) {
	}
}
