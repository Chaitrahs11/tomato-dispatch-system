package com.tomato.dispatch.service;

import java.util.Optional;
import java.util.function.Supplier;

interface SupportAssistant {

	String SYSTEM_PROMPT = """
			You are a concise order-support assistant. Use only the supplied status, payment status,
			rider assignment and delay reason. Do not invent a location, ETA, event or cause.
			If the facts do not answer the request, say what is unknown and direct the customer
			to live tracking or support. Never ask for personal or payment details.
			""";

	boolean isConfigured();

	Optional<Answer> answer(String intent, Supplier<SupportOrderFacts> getAuthorizedOrderFacts);

	static String factsMessage(String intent, SupportOrderFacts facts) {
		return "Request category: " + intent
				+ "\nOrder status: " + facts.status()
				+ "\nPayment status: " + facts.paymentStatus()
				+ "\nRider assigned: " + facts.riderAssigned()
				+ "\nDelay reason: " + facts.delayReason();
	}

	record Answer(String text, SupportOrderFacts facts) {
	}
}
