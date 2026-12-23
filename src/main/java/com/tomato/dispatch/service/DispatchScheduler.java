package com.tomato.dispatch.service;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

@Component
public class DispatchScheduler {

	private final DispatchWorker worker;

	public DispatchScheduler(DispatchWorker worker) {
		this.worker = worker;
	}

	@Scheduled(fixedDelay = 1000)
	public void poll() {
		for (int i = 0; i < 25; i++) {
			if (!worker.poll()) {
				break;
			}
		}
	}
}
