package com.tomato.dispatch.security;

import static org.junit.jupiter.api.Assertions.assertThrows;

import org.junit.jupiter.api.Test;

class SecurityConfigurationTests {

	private final SecurityConfiguration configuration = new SecurityConfiguration();

	@Test
	void rejectsInvalidOrShortSecrets() {
		assertThrows(IllegalStateException.class, () -> configuration.jwtSecret("not-base64!"));
		assertThrows(IllegalStateException.class, () -> configuration.jwtSecret("c2hvcnQ="));
	}
}
