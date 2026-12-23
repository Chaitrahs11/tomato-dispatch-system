package com.tomato.dispatch.dto;

import com.fasterxml.jackson.annotation.JsonProperty;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;

public record EvalActorsRequest(
		@NotNull @Min(0) @Max(1000) Integer riders,
		@NotNull @Min(0) @Max(1000) Integer restaurants,
		@NotNull @Min(0) @Max(1000) Integer customers,
		@NotNull @Valid Coordinates near,
		@JsonProperty("rider_capacity") @NotNull @Min(1) Integer riderCapacity) {

	public record Coordinates(
			@NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
			@NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
	}
}
