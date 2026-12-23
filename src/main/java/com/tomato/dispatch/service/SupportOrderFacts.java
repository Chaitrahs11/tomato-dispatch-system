package com.tomato.dispatch.service;

record SupportOrderFacts(String status, String paymentStatus, boolean riderAssigned, String delayReason) {
}
