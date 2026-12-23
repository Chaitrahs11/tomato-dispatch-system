package com.tomato.dispatch.controller;

import java.util.UUID;

import com.tomato.dispatch.dto.RiderLocationRequest;
import com.tomato.dispatch.dto.RiderOfferResponse;
import com.tomato.dispatch.service.RiderDispatchService;
import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/riders")
public class RiderController {

	private final RiderDispatchService dispatch;

	public RiderController(RiderDispatchService dispatch) {
		this.dispatch = dispatch;
	}

	@PostMapping("/{id}/location")
	public void location(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
			@Valid @RequestBody RiderLocationRequest request) {
		dispatch.updateLocation(jwt, id, request.lat(), request.lng());
	}

	@GetMapping("/{id}/offers")
	public RiderOfferResponse offers(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id) {
		return dispatch.offers(jwt, id);
	}

	@PostMapping("/{id}/offers/{offerId}/accept")
	public void accept(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
			@PathVariable UUID offerId) {
		dispatch.accept(jwt, id, offerId);
	}

	@PostMapping("/{id}/offers/{offerId}/decline")
	public void decline(@AuthenticationPrincipal Jwt jwt, @PathVariable UUID id,
			@PathVariable UUID offerId) {
		dispatch.decline(jwt, id, offerId);
	}
}