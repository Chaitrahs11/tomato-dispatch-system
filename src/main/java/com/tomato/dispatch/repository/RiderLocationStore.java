package com.tomato.dispatch.repository;

import java.util.List;
import java.util.UUID;

import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Repository;

@Repository
public class RiderLocationStore {

	private static final String GEO_KEY = "tomato:riders:geo";
	private static final String LAST_SEEN_KEY = "tomato:riders:last_seen";
	private static final DefaultRedisScript<Long> SAVE_LOCATION = new DefaultRedisScript<>("""
			local time = redis.call('TIME')
			local now = time[1] * 1000 + math.floor(time[2] / 1000)
			redis.call('GEOADD', KEYS[1], ARGV[1], ARGV[2], ARGV[3])
			redis.call('ZADD', KEYS[2], now, ARGV[3])
			return now
			""", Long.class);

	private final StringRedisTemplate redis;
	private static final DefaultRedisScript<List> NEARBY_SCRIPT = new DefaultRedisScript<>("""
			return redis.call('GEOSEARCH', KEYS[1], 'FROMLONLAT', ARGV[1], ARGV[2],
				'BYRADIUS', ARGV[3], 'km', 'ASC', 'WITHDIST')
			""", List.class);

	public RiderLocationStore(StringRedisTemplate redis) {
		this.redis = redis;
	}

	public void save(UUID riderId, double latitude, double longitude) {
		redis.execute(SAVE_LOCATION, List.of(GEO_KEY, LAST_SEEN_KEY),
				Double.toString(longitude), Double.toString(latitude), riderId.toString());
	}

	public void remove(List<UUID> riderIds) {
		if (!riderIds.isEmpty()) {
			String[] members = riderIds.stream().map(UUID::toString).toArray(String[]::new);
			redis.opsForZSet().remove(GEO_KEY, (Object[]) members);
			redis.opsForZSet().remove(LAST_SEEN_KEY, (Object[]) members);
		}
	}

	public List<UUID> nearby(double latitude, double longitude, double radiusKm) {
		@SuppressWarnings("unchecked")
		List<Object> result = redis.execute(NEARBY_SCRIPT, List.of(GEO_KEY),
				Double.toString(longitude), Double.toString(latitude), Double.toString(radiusKm));
		if (result == null) {
			return List.of();
		}
		java.util.LinkedHashMap<UUID, Double> ordered = new java.util.LinkedHashMap<>();
		for (int i = 0; i + 1 < result.size(); i += 2) {
			Object member = result.get(i);
			Object distance = result.get(i + 1);
			if (member == null) {
				continue;
			}
			try {
				UUID riderId = UUID.fromString(member.toString());
				double km = Double.parseDouble(distance.toString());
				ordered.put(riderId, km);
			}
			catch (RuntimeException ignored) {
			}
		}
		long cutoff = System.currentTimeMillis() - 60_000;
		return ordered.keySet().stream().filter(riderId -> {
			Double lastSeen = redis.opsForZSet().score(LAST_SEEN_KEY, riderId.toString());
			return lastSeen != null && lastSeen >= cutoff;
		}).toList();
	}
}
