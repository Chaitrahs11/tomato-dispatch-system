package com.tomato.dispatch.controller;

import com.tomato.dispatch.dto.EvalActorsRequest;
import com.tomato.dispatch.dto.EvalActorsResponse;
import com.tomato.dispatch.service.EvalActorsService;
import jakarta.validation.Valid;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

@RestController
@RequestMapping("/api/eval")
@ConditionalOnProperty(name = "tomato.eval.enabled", havingValue = "true")
public class EvalActorsController {

	private final EvalActorsService service;

	public EvalActorsController(EvalActorsService service) {
		this.service = service;
	}

	@PostMapping("/actors")
	public EvalActorsResponse create(@Valid @RequestBody EvalActorsRequest request) {
		return service.create(request);
	}
}
