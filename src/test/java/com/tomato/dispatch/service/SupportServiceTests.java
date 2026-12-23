package com.tomato.dispatch.service;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import java.util.HashMap;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;

import com.tomato.dispatch.dto.SupportAskRequest;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.Jwt;

class SupportServiceTests {

	@Test
	void usesGroqAfterAuthorizingOrder() {
		var jdbc = mock(JdbcTemplate.class);
		var groq = mock(GroqSupportAssistant.class);
		var customerId = UUID.randomUUID();
		var orderId = UUID.randomUUID();
		Map<String, Object> authorization = new HashMap<>();
		authorization.put("customer_id", customerId);
		authorization.put("rider_id", null);
		when(jdbc.queryForMap(anyString(), eq(orderId))).thenReturn(authorization);
		var facts = new SupportOrderFacts("READY", "SUCCEEDED", false, "AWAITING_RIDER");
		when(groq.answer(eq("ORDER_STATUS"), any())).thenReturn(
				Optional.of(new SupportAssistant.Answer("Order is ready.", facts)));
		var service = new SupportService(jdbc, groq);
		var jwt = Jwt.withTokenValue("test").header("alg", "none").subject(customerId.toString()).build();

		var response = service.ask(jwt, new SupportAskRequest(orderId, "where is my order?"));
		assertEquals("AI", response.answerSource());
		assertEquals("Order is ready.", response.answer());
		verify(groq).answer(eq("ORDER_STATUS"), any());
	}

	@Test
	void rejectsOtherCustomersBeforeCallingGroq() {
		var jdbc = mock(JdbcTemplate.class);
		var groq = mock(GroqSupportAssistant.class);
		var orderId = UUID.randomUUID();
		Map<String, Object> authorization = new HashMap<>();
		authorization.put("customer_id", UUID.randomUUID());
		authorization.put("rider_id", null);
		when(jdbc.queryForMap(anyString(), eq(orderId))).thenReturn(authorization);
		var service = new SupportService(jdbc, groq);
		var jwt = Jwt.withTokenValue("test").header("alg", "none").subject(UUID.randomUUID().toString()).build();

		assertThrows(ApiConflictException.class,
				() -> service.ask(jwt, new SupportAskRequest(orderId, "where is my order?")));
		verifyNoInteractions(groq);
	}
}
