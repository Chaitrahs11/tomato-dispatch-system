package com.tomato.dispatch.dto;

import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;

public record RiderLocationRequest(
		@NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
		@NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
}
