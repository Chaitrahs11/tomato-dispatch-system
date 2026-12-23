package com.tomato.dispatch.dto;

import java.math.BigDecimal;
import java.util.UUID;

import com.fasterxml.jackson.annotation.JsonAlias;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.PositiveOrZero;

public record CreateOrderRequest(
		@JsonAlias({"restaurant_id", "restaurantId"}) @NotNull UUID restaurantId,
		@JsonAlias({"destination_latitude", "destinationLatitude"}) Double destinationLatitude,
		@JsonAlias({"destination_longitude", "destinationLongitude"}) Double destinationLongitude,
		@Valid Destination destination,
		@NotNull @PositiveOrZero BigDecimal total) {

	public record Destination(
			@NotNull @DecimalMin("-85.05112878") @DecimalMax("85.05112878") Double lat,
			@NotNull @DecimalMin("-180") @DecimalMax("180") Double lng) {
	}

	public double resolvedLatitude() {
		if (destinationLatitude != null) {
			return destinationLatitude;
		}
		return destination == null ? Double.NaN : destination.lat();
	}

	public double resolvedLongitude() {
		if (destinationLongitude != null) {
			return destinationLongitude;
		}
		return destination == null ? Double.NaN : destination.lng();
	}
}
