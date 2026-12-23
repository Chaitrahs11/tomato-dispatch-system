package com.tomato.dispatch.security;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;

import com.tomato.dispatch.model.UserRole;
import com.tomato.dispatch.service.JwtTokenService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Import;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.JwsHeader;
import org.springframework.security.oauth2.jwt.JwtClaimsSet;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtEncoderParameters;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
		properties = "TOMATO_JWT_SECRET=MDEyMzQ1Njc4OWFiY2RlZjAxMjM0NTY3ODlhYmNkZWY=")
@Import(SecurityIntegrationTests.TestEndpoints.class)
class SecurityIntegrationTests {

	@LocalServerPort
	private int port;

	@Autowired
	private JwtTokenService tokenService;

	@Autowired
	private JwtEncoder encoder;

	@Test
	void requiresAuthentication() throws Exception {
		HttpResponse<String> response = get("/security-test/user", null);
		assertEquals(401, response.statusCode());
		assertTrue(response.body().contains("\"code\":\"UNAUTHENTICATED\""));
	}

	@Test
	void servesInteractiveDocumentationWithoutAuthentication() throws Exception {
		HttpResponse<String> docs = get("/docs", null);
		assertEquals(302, docs.statusCode());
		assertTrue(docs.headers().firstValue("location").orElse("").contains("/swagger-ui/index.html"));
		HttpResponse<String> ui = get("/swagger-ui/index.html", null);
		assertEquals(200, ui.statusCode());
		assertTrue(ui.body().contains("Swagger UI"));
		assertEquals(200, get("/swagger-ui/swagger-ui-bundle.js", null).statusCode());
		assertEquals(200, get("/v3/api-docs", null).statusCode());
		assertEquals(200, get("/v3/api-docs/swagger-config", null).statusCode());
	}

	@Test
	void evaluationHookIsNotPublicWhenDisabled() throws Exception {
		HttpRequest request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + "/api/eval/actors"))
				.timeout(Duration.ofSeconds(5))
				.header("Content-Type", "application/json")
				.POST(HttpRequest.BodyPublishers.ofString("{}"))
				.build();
		HttpResponse<String> response = HttpClient.newHttpClient()
				.send(request, HttpResponse.BodyHandlers.ofString());
		assertEquals(401, response.statusCode());
	}

	@Test
	void enforcesRoleWithSignedTokens() throws Exception {
		String customer = tokenService.issue(UUID.randomUUID(), UserRole.CUSTOMER);
		String admin = tokenService.issue(UUID.randomUUID(), UserRole.ADMIN);

		assertEquals(200, get("/security-test/user", customer).statusCode());
		HttpResponse<String> forbidden = get("/security-test/admin", customer);
		assertEquals(403, forbidden.statusCode());
		assertTrue(forbidden.body().contains("\"code\":\"FORBIDDEN\""));
		assertEquals(200, get("/security-test/admin", admin).statusCode());
	}

	@Test
	void rejectsAlteredSignatures() throws Exception {
		String token = tokenService.issue(UUID.randomUUID(), UserRole.ADMIN);
		int signatureStart = token.lastIndexOf('.') + 1;
		char replacement = token.charAt(signatureStart) == 'A' ? 'B' : 'A';
		String altered = token.substring(0, signatureStart) + replacement + token.substring(signatureStart + 1);
		assertEquals(401, get("/security-test/admin", altered).statusCode());
	}

	@Test
	void rejectsExpiredAndExpirylessTokens() throws Exception {
		Instant now = Instant.now();
		JwtClaimsSet.Builder claims = JwtClaimsSet.builder()
				.issuer("tomato-dispatch")
				.subject(UUID.randomUUID().toString())
				.issuedAt(now.minus(Duration.ofHours(1)))
				.claim("roles", List.of("ADMIN"));
		String noExpiry = encode(claims.build());
		String expired = encode(claims.expiresAt(now.minus(Duration.ofMinutes(2))).build());
		assertEquals(401, get("/security-test/admin", noExpiry).statusCode());
		assertEquals(401, get("/security-test/admin", expired).statusCode());
	}

	@Test
	void rejectsTokensFromAnotherIssuer() throws Exception {
		Instant now = Instant.now();
		JwtClaimsSet claims = JwtClaimsSet.builder()
				.issuer("another-service")
				.subject(UUID.randomUUID().toString())
				.issuedAt(now)
				.expiresAt(now.plus(Duration.ofMinutes(5)))
				.claim("roles", List.of("ADMIN"))
				.build();
		assertEquals(401, get("/security-test/admin", encode(claims)).statusCode());
	}

	private String encode(JwtClaimsSet claims) {
		JwsHeader header = JwsHeader.with(MacAlgorithm.HS256).build();
		return encoder.encode(JwtEncoderParameters.from(header, claims)).getTokenValue();
	}

	private HttpResponse<String> get(String path, String token) throws Exception {
		HttpRequest.Builder request = HttpRequest.newBuilder()
				.uri(URI.create("http://localhost:" + port + path))
				.timeout(Duration.ofSeconds(5))
				.GET();
		if (token != null) {
			request.header("Authorization", "Bearer " + token);
		}
		return HttpClient.newHttpClient().send(request.build(), HttpResponse.BodyHandlers.ofString());
	}

	@RestController
	static class TestEndpoints {

		@GetMapping("/security-test/user")
		public String user() {
			return "ok";
		}

		@PreAuthorize("hasRole('ADMIN')")
		@GetMapping("/security-test/admin")
		public String admin() {
			return "ok";
		}
	}
}
