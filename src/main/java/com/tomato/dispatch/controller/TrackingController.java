package com.tomato.dispatch.controller;

import java.util.UUID;

import com.tomato.dispatch.service.ApiConflictException;
import com.tomato.dispatch.service.TrackingService;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

@RestController
@RequestMapping("/api/orders")
public class TrackingController {

	private final TrackingService tracking;

	public TrackingController(TrackingService tracking) {
		this.tracking = tracking;
	}

	@GetMapping("/{id}/track")
	public SseEmitter track(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
		if (jwt == null) {
			throw new ApiConflictException("FORBIDDEN", "Authentication required");
		}
		return tracking.subscribe(id, UUID.fromString(jwt.getSubject()));
	}
}
