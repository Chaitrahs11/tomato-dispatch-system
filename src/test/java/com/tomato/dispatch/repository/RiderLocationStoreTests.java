package com.tomato.dispatch.repository;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoMoreInteractions;
import static org.mockito.Mockito.when;

import java.util.List;
import java.util.UUID;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.RedisScript;

class RiderLocationStoreTests {

	@Test
	void nearbyUsesOneRedisOperationRegardlessOfRiderCount() {
		StringRedisTemplate redis = mock(StringRedisTemplate.class);
		List<UUID> riders = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
		when(redis.execute(org.mockito.ArgumentMatchers.<RedisScript<List>>any(), anyList(), any(Object[].class)))
				.thenReturn(riders.stream().map(id -> List.of(id.toString(), "1.0")).toList());

		assertEquals(riders, new RiderLocationStore(redis).nearby(0, 0, 10));

		verify(redis).execute(org.mockito.ArgumentMatchers.<RedisScript<List>>any(), anyList(), any(Object[].class));
		verifyNoMoreInteractions(redis);
	}
}
