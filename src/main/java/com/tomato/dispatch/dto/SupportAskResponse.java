package com.tomato.dispatch.dto;

import java.util.Map;
import java.util.UUID;

public record SupportAskResponse(UUID orderId, String answer, String delayReason,
		Map<String, Object> data, String answerSource) {
}
