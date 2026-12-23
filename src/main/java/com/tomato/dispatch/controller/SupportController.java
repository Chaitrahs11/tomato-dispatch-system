package com.tomato.dispatch.controller;

import com.tomato.dispatch.dto.SupportAskRequest;
import com.tomato.dispatch.dto.SupportAskResponse;
import com.tomato.dispatch.service.SupportService;
import jakarta.validation.Valid;

import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/support")
public class SupportController {

	private final SupportService support;

	public SupportController(SupportService support) {
		this.support = support;
	}

	@PostMapping("/ask")
	public SupportAskResponse ask(@AuthenticationPrincipal Jwt jwt,
			@Valid @RequestBody SupportAskRequest request) {
		return support.ask(jwt, request);
	}
}
