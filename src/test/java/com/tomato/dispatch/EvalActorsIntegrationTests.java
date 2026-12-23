package com.tomato.dispatch;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

import java.util.UUID;

import com.jayway.jsonpath.JsonPath;
import jakarta.persistence.EntityManager;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.transaction.TestTransaction;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.transaction.annotation.Transactional;

@SpringBootTest(properties = {
		"TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=",
		"tomato.eval.enabled=true"
})
@AutoConfigureMockMvc
class EvalActorsIntegrationTests {

	@Autowired
	private MockMvc mvc;

	@Autowired
	private JdbcTemplate jdbc;

	@Autowired
	private StringRedisTemplate redis;

	@Autowired
	private JwtDecoder decoder;

	@Autowired
	private EntityManager entityManager;

	@Test
	@Transactional
	void createsActorsAndInitialRiderLocation() throws Exception {
		String body = mvc.perform(post("/api/eval/actors")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"riders":1,"restaurants":1,"customers":1,
								 "near":{"lat":12.9716,"lng":77.5946},"rider_capacity":2}
								"""))
				.andExpect(status().isOk())
				.andExpect(jsonPath("$.riders.length()").value(1))
				.andExpect(jsonPath("$.riders[0].capacity").value(2))
				.andExpect(jsonPath("$.restaurants.length()").value(1))
				.andExpect(jsonPath("$.customers.length()").value(1))
				.andReturn().getResponse().getContentAsString();

		String riderId = JsonPath.read(body, "$.riders[0].id");
		String riderToken = JsonPath.read(body, "$.riders[0].token");
		String restaurantId = JsonPath.read(body, "$.restaurants[0].id");
		String restaurantToken = JsonPath.read(body, "$.restaurants[0].token");
		String customerId = JsonPath.read(body, "$.customers[0].id");
		String customerToken = JsonPath.read(body, "$.customers[0].token");
		entityManager.flush();
		assertEquals(riderId, decoder.decode(riderToken).getSubject());
		assertEquals("RIDER", decoder.decode(riderToken).getClaimAsStringList("roles").get(0));
		assertEquals(restaurantId, decoder.decode(restaurantToken).getSubject());
		assertEquals("RESTAURANT", decoder.decode(restaurantToken).getClaimAsStringList("roles").get(0));
		assertEquals(customerId, decoder.decode(customerToken).getSubject());
		assertEquals("CUSTOMER", decoder.decode(customerToken).getClaimAsStringList("roles").get(0));
		assertEquals("RIDER", jdbc.queryForObject("SELECT role FROM app_users WHERE id = ?",
				String.class, UUID.fromString(riderId)));
		assertEquals("RESTAURANT", jdbc.queryForObject("SELECT role FROM app_users WHERE id = ?",
				String.class, UUID.fromString(restaurantId)));
		assertEquals("CUSTOMER", jdbc.queryForObject("SELECT role FROM app_users WHERE id = ?",
				String.class, UUID.fromString(customerId)));
		assertNotNull(redis.opsForGeo().position("tomato:riders:geo", riderId).get(0));
		assertNotNull(redis.opsForZSet().score("tomato:riders:last_seen", riderId));

		TestTransaction.flagForRollback();
		TestTransaction.end();
		assertNull(redis.opsForZSet().score("tomato:riders:geo", riderId));
		assertNull(redis.opsForZSet().score("tomato:riders:last_seen", riderId));
	}

	@Test
	void rejectsMissingOrExcessiveActorCounts() throws Exception {
		mvc.perform(post("/api/eval/actors")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"riders":1001,"restaurants":0,"customers":0,
								 "near":{"lat":12.9,"lng":77.5},"rider_capacity":2}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
		mvc.perform(post("/api/eval/actors")
						.contentType(MediaType.APPLICATION_JSON)
						.content("""
								{"restaurants":0,"customers":0,
								 "near":{"lat":12.9,"lng":77.5},"rider_capacity":2}
								"""))
				.andExpect(status().isBadRequest())
				.andExpect(jsonPath("$.error.code").value("INVALID_REQUEST"));
	}
}
