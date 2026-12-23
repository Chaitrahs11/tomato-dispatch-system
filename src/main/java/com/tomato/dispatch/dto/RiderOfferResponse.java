package com.tomato.dispatch.dto;

import java.util.List;
import java.util.UUID;

public record RiderOfferResponse(List<RiderOffer> offers) {
	public record RiderOffer(UUID offer_id, UUID order_id) {
	}
}
