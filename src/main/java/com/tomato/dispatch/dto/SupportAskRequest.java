package com.tomato.dispatch.dto;

import java.util.UUID;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;

public record SupportAskRequest(
		@NotNull UUID orderId,
		@NotBlank String question) {
}
