package com.tomato.dispatch.controller;

import com.tomato.dispatch.service.PaymentService;

import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/payments")
public class PaymentController {

	private final PaymentService payments;

	public PaymentController(PaymentService payments) {
		this.payments = payments;
	}

	@PostMapping("/webhook")
	public ResponseEntity<Void> webhook(@RequestHeader("X-Signature") String signature,
			@RequestBody byte[] rawBody) {
		payments.process(signature, rawBody);
		return ResponseEntity.ok().build();
	}
}
