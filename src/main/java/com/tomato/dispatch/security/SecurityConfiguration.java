package com.tomato.dispatch.security;

import java.io.IOException;
import java.util.Base64;

import javax.crypto.SecretKey;
import javax.crypto.spec.SecretKeySpec;

import com.nimbusds.jose.jwk.source.ImmutableSecret;
import jakarta.servlet.http.HttpServletResponse;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.security.config.annotation.method.configuration.EnableMethodSecurity;
import org.springframework.security.config.annotation.web.builders.HttpSecurity;
import org.springframework.security.config.http.SessionCreationPolicy;
import org.springframework.security.oauth2.core.DelegatingOAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2Error;
import org.springframework.security.oauth2.core.OAuth2TokenValidator;
import org.springframework.security.oauth2.core.OAuth2TokenValidatorResult;
import org.springframework.security.oauth2.jose.jws.MacAlgorithm;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.security.oauth2.jwt.JwtEncoder;
import org.springframework.security.oauth2.jwt.JwtValidators;
import org.springframework.security.oauth2.jwt.NimbusJwtDecoder;
import org.springframework.security.oauth2.jwt.NimbusJwtEncoder;
import org.springframework.security.oauth2.server.resource.authentication.JwtAuthenticationConverter;
import org.springframework.security.oauth2.server.resource.authentication.JwtGrantedAuthoritiesConverter;
import org.springframework.security.web.AuthenticationEntryPoint;
import org.springframework.security.web.SecurityFilterChain;
import org.springframework.security.web.access.AccessDeniedHandler;

@Configuration
@EnableMethodSecurity
public class SecurityConfiguration {

	@Bean
	SecretKey jwtSecret(@Value("${TOMATO_JWT_SECRET}") String encodedSecret) {
		byte[] secret;
		try {
			secret = Base64.getDecoder().decode(encodedSecret);
		}
		catch (IllegalArgumentException ex) {
			throw new IllegalStateException("TOMATO_JWT_SECRET must be base64 encoded", ex);
		}
		if (secret.length < 32) {
			throw new IllegalStateException("TOMATO_JWT_SECRET must contain at least 32 bytes");
		}
		return new SecretKeySpec(secret, "HmacSHA256");
	}

	@Bean
	JwtEncoder jwtEncoder(SecretKey secret) {
		return new NimbusJwtEncoder(new ImmutableSecret<>(secret));
	}

	@Bean
	JwtDecoder jwtDecoder(SecretKey secret) {
		NimbusJwtDecoder decoder = NimbusJwtDecoder.withSecretKey(secret)
				.macAlgorithm(MacAlgorithm.HS256)
				.build();
		OAuth2TokenValidator<Jwt> requiredClaims = jwt -> {
			if (jwt.getExpiresAt() == null || jwt.getSubject() == null || jwt.getSubject().isBlank()) {
				return OAuth2TokenValidatorResult.failure(
						new OAuth2Error("invalid_token", "Token subject and expiry are required", null));
			}
			return OAuth2TokenValidatorResult.success();
		};
		decoder.setJwtValidator(new DelegatingOAuth2TokenValidator<>(
				JwtValidators.createDefaultWithIssuer("tomato-dispatch"), requiredClaims));
		return decoder;
	}

	@Bean
	SecurityFilterChain securityFilterChain(HttpSecurity http,
			@Value("${tomato.eval.enabled:false}") boolean evalEnabled) throws Exception {
		JwtGrantedAuthoritiesConverter authorities = new JwtGrantedAuthoritiesConverter();
		authorities.setAuthoritiesClaimName("roles");
		authorities.setAuthorityPrefix("ROLE_");
		JwtAuthenticationConverter converter = new JwtAuthenticationConverter();
		converter.setJwtGrantedAuthoritiesConverter(authorities);

		AuthenticationEntryPoint unauthorized = (request, response, exception) -> {
			response.setHeader("WWW-Authenticate", "Bearer");
			writeError(response, 401, "UNAUTHENTICATED", "Authentication required");
		};
		AccessDeniedHandler forbidden = (request, response, exception) ->
				writeError(response, 403, "FORBIDDEN", "Access denied");

		return http
				.csrf(csrf -> csrf.disable())
				.sessionManagement(session -> session.sessionCreationPolicy(SessionCreationPolicy.STATELESS))
				.authorizeHttpRequests(auth -> {
					auth.requestMatchers(HttpMethod.GET, "/docs", "/docs/**", "/swagger-ui/**",
							"/v3/api-docs/**").permitAll();
					if (evalEnabled) {
						auth.requestMatchers(HttpMethod.POST, "/api/eval/actors").permitAll();
					}
					auth.requestMatchers(HttpMethod.POST, "/api/payments/webhook").permitAll();
					auth.anyRequest().authenticated();
				})
				.exceptionHandling(errors -> errors.authenticationEntryPoint(unauthorized).accessDeniedHandler(forbidden))
				.oauth2ResourceServer(resource -> resource
						.authenticationEntryPoint(unauthorized)
						.accessDeniedHandler(forbidden)
						.jwt(jwt -> jwt.jwtAuthenticationConverter(converter)))
				.build();
	}

	private static void writeError(HttpServletResponse response, int status, String code, String message)
			throws IOException {
		response.setStatus(status);
		response.setContentType(MediaType.APPLICATION_JSON_VALUE);
		response.getWriter().write("{\"error\":{\"code\":\"" + code + "\",\"message\":\"" + message + "\"}}");
	}
}
