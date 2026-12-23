#!/usr/bin/env node
"use strict";

const crypto = require("node:crypto");
const { setMaxListeners } = require("node:events");
const { performance } = require("node:perf_hooks");

const delay = (ms, signal) => new Promise((resolve, reject) => {
	if (signal.aborted) {
		reject(signal.reason);
		return;
	}
	const timer = setTimeout(() => {
		signal.removeEventListener("abort", onAbort);
		resolve();
	}, ms);
	function onAbort() {
		clearTimeout(timer);
		reject(signal.reason);
	}
	signal.addEventListener("abort", onAbort, { once: true });
});

async function runSimulation(options) {
	const {
		baseUrl, webhookSecret, groupCount = 20, ridersPerGroup = 5, ordersPerGroup = 10,
		pingIntervalMs = 5000, pollIntervalMs = 3000, timeoutMs = 300000,
		requestTimeoutMs = 30000, reportTarget = false, targetMs = 120000, log = console.log,
	} = options;
	const controller = new AbortController();
	setMaxListeners(0, controller.signal);
	const timeout = setTimeout(() => controller.abort(new Error("Simulation timed out")), timeoutMs);
	const stats = { created: 0, paid: 0, ready: 0, accepted: 0, pickedUp: 0, delivered: 0,
		deliveredWithinTarget: 0, pings: 0, conflicts: 0 };
	const runId = crypto.randomUUID();
	const totalOrders = groupCount * ordersPerGroup;
	const totalRiders = groupCount * ridersPerGroup;
	const knownOrders = new Set();
	const observedOffers = new Set();
	const acceptedOrders = new Set();
	const movedRiders = new Set();
	let fatalError;
	let riderTasks;
	let loadStart;
	let lastDeliveryMs;

	function fail(error) {
		if (!fatalError) fatalError = error;
		if (!controller.signal.aborted) controller.abort(error);
	}

	async function request(method, path, body, token, headers = {}, allowed = [200]) {
		const requestHeaders = { Accept: "application/json", ...headers };
		if (body !== undefined) requestHeaders["Content-Type"] = "application/json";
		if (token) requestHeaders.Authorization = `Bearer ${token}`;
		const requestTimeout = AbortSignal.timeout(requestTimeoutMs);
		let response;
		let text;
		try {
			response = await fetch(new URL(path, baseUrl), {
				method, headers: requestHeaders,
				body: body === undefined ? undefined : JSON.stringify(body),
				signal: AbortSignal.any([controller.signal, requestTimeout]),
			});
			text = await response.text();
		}
		catch (error) {
			if (controller.signal.aborted) throw controller.signal.reason;
			if (requestTimeout.aborted) {
				throw new Error(`${method} ${path} timed out after ${requestTimeoutMs} ms`);
			}
			throw error;
		}
		let data = null;
		if (text) {
			try {
				data = JSON.parse(text);
			}
			catch {
				if (!allowed.includes(response.status)) {
					throw new Error(`${method} ${path} failed (HTTP ${response.status}, non-JSON response)`);
				}
				throw new Error(`${method} ${path} returned invalid JSON (HTTP ${response.status})`);
			}
		}
		if (!allowed.includes(response.status)) {
			const code = typeof data?.error?.code === "string" && /^[A-Z0-9_]+$/.test(data.error.code)
				? `, ${data.error.code}` : "";
			throw new Error(`${method} ${path} failed (HTTP ${response.status}${code})`);
		}
		return { status: response.status, data };
	}

	async function parallel(items, limit, action) {
		let next = 0;
		const workers = Array.from({ length: Math.min(limit, items.length) }, async () => {
			while (next < items.length) {
				const item = items[next++];
				await action(item);
			}
		});
		try {
			await Promise.all(workers);
		}
		catch (error) {
			fail(error);
			await Promise.allSettled(workers);
			throw fatalError;
		}
	}

	async function createGroup(index, customer) {
		const near = { lat: 63.10 + Math.floor(index / 5) * 0.01, lng: -140.10 + (index % 5) * 0.02 };
		const riderResponse = await request("POST", "/api/eval/actors", {
			riders: ridersPerGroup, restaurants: 0, customers: 0,
			near, rider_capacity: 2,
		});
		const restaurantResponse = await request("POST", "/api/eval/actors", {
			riders: 0, restaurants: ridersPerGroup, customers: 0,
			near, rider_capacity: 2,
		});
		const riders = riderResponse.data?.riders;
		const restaurants = restaurantResponse.data?.restaurants;
		if (riders?.length !== ridersPerGroup || restaurants?.length !== ridersPerGroup
			|| [...riders, ...restaurants].some(actor => !actor.id || !actor.token)) {
			throw new Error(`Evaluation actors response is incomplete for group ${index + 1}`);
		}
		return { riders, restaurants, customer, near };
	}

	async function createOrder(group, index) {
		const restaurant = group.restaurants[index % group.restaurants.length];
		const customer = group.customer;
		const { data } = await request("POST", "/api/orders", {
			restaurantId: restaurant.id,
			destination: { lat: group.near.lat + 0.003, lng: group.near.lng + 0.003 },
			total: 49.50,
		}, customer.token, { "Idempotency-Key": crypto.randomUUID() });
		if (!data?.id || data.status !== "PLACED") throw new Error("Order creation returned an invalid response");
		const orderId = data.id;
		knownOrders.add(orderId);
		stats.created++;

		const payment = {
			id: `simulator-${runId}-${crypto.randomUUID()}`, type: "payment.succeeded",
			data: { order_id: orderId, amount: 49.50 },
		};
		const timestamp = Math.floor(Date.now() / 1000).toString();
		const signature = crypto.createHmac("sha256", webhookSecret)
			.update(`${timestamp}.${JSON.stringify(payment)}`).digest("hex");
		await request("POST", "/api/payments/webhook", payment, undefined,
			{ "X-Signature": `t=${timestamp},v1=${signature}` });
		stats.paid++;
		const ready = await request("POST", `/api/orders/${orderId}/status`,
			{ status: "READY" }, restaurant.token);
		if (ready.data?.status !== "READY") throw new Error("Order did not become READY");
		stats.ready++;
	}

	function complete() {
		return stats.delivered === totalOrders && movedRiders.size === totalRiders;
	}

	async function moveRider(rider, near, index) {
		let tick = 0;
		let firstPosition;
		while (!complete()) {
			const angle = index * 0.7 + tick * 0.8;
			const position = {
				lat: near.lat + Math.sin(angle) * 0.0003,
				lng: near.lng + Math.cos(angle) * 0.0003,
			};
			await request("POST", `/api/riders/${rider.id}/location`, position, rider.token);
			stats.pings++;
			if (firstPosition && (firstPosition.lat !== position.lat || firstPosition.lng !== position.lng)) {
				movedRiders.add(rider.id);
			}
			if (!firstPosition) firstPosition = position;
			tick++;
			if (!complete()) await delay(pingIntervalMs, controller.signal);
		}
	}

	async function pollRider(rider, index) {
		await delay((index % 10) * Math.min(300, pollIntervalMs / 10), controller.signal);
		while (!complete()) {
			if (stats.delivered < totalOrders) {
				const offers = await request("GET", `/api/riders/${rider.id}/offers`, undefined, rider.token);
				if (!Array.isArray(offers.data?.offers)) throw new Error("Invalid rider offers response");
				for (const offer of offers.data.offers) {
					if (!knownOrders.has(offer.order_id)) continue;
					observedOffers.add(offer.offer_id);
					const accepted = await request("POST",
						`/api/riders/${rider.id}/offers/${offer.offer_id}/accept`, undefined, rider.token, {}, [200, 409]);
					if (accepted.status === 409) {
						const code = accepted.data?.error?.code;
						if (!["RIDER_AT_CAPACITY", "OFFER_EXPIRED", "OFFER_NOT_ACTIVE"].includes(code)) {
							throw new Error(`Unexpected offer conflict: ${code || "unknown"}`);
						}
						stats.conflicts++;
						continue;
					}
					if (acceptedOrders.has(offer.order_id)) throw new Error("Order was accepted more than once");
					acceptedOrders.add(offer.order_id);
					stats.accepted++;
					for (const status of ["PICKED_UP", "DELIVERED"]) {
						const result = await request("POST", `/api/orders/${offer.order_id}/status`,
							{ status }, rider.token);
						if (result.data?.status !== status) throw new Error(`Order did not become ${status}`);
						if (result.data?.riderId !== rider.id) {
							throw new Error("Order status response has an unexpected assigned rider");
						}
						if (status === "PICKED_UP") stats.pickedUp++;
						else {
							const elapsed = performance.now() - loadStart;
							stats.delivered++;
							if (elapsed <= targetMs) stats.deliveredWithinTarget++;
							if (stats.delivered === totalOrders) lastDeliveryMs = elapsed;
						}
					}
				}
			}
			if (!complete()) await delay(pollIntervalMs, controller.signal);
		}
	}

	const start = performance.now();
	let progress;
	let targetTimer;
	try {
		log(`Creating ${totalRiders} riders and ${totalOrders} orders at ${baseUrl}`);
		log(`RUN_ID: ${runId}`);
		const customerResponse = await request("POST", "/api/eval/actors", {
			riders: 0, restaurants: 0, customers: 1,
			near: { lat: 63.1, lng: -140.1 }, rider_capacity: 2,
		});
		const customers = customerResponse.data?.customers;
		if (customers?.length !== 1 || !customers[0].id || !customers[0].token) {
			throw new Error("Evaluation customer response is incomplete");
		}
		const groups = new Array(groupCount);
		for (let index = 0; index < groupCount; index++) {
			groups[index] = await createGroup(index, customers[0]);
			log(`Actors: ${((index + 1) * ridersPerGroup)}/${totalRiders} riders created.`);
		}
		log(`Created ${totalRiders} riders. Sending changing locations and creating orders...`);
		loadStart = performance.now();
		log(`SETUP_TIME: ${((loadStart - start) / 1000).toFixed(3)} seconds.`);
		if (reportTarget) {
			targetTimer = setTimeout(() => log(`TARGET_CHECK: ${stats.deliveredWithinTarget}/${totalOrders} `
				+ `confirmed delivered within ${(targetMs / 1000).toFixed(3)} seconds.`), targetMs);
		}
		progress = setInterval(() => log(`Progress: created ${stats.created}/${totalOrders}, ready ${stats.ready}, `
			+ `offers seen ${observedOffers.size}, accepted ${stats.accepted}, delivered ${stats.delivered}, `
			+ `offer conflicts ${stats.conflicts}, moving riders ${movedRiders.size}/${totalRiders}, pings ${stats.pings}`), 10000);
		riderTasks = Promise.all(groups.flatMap((group, groupIndex) =>
			group.riders.flatMap((rider, index) => [
				moveRider(rider, group.near, groupIndex * ridersPerGroup + index),
				pollRider(rider, groupIndex * ridersPerGroup + index),
			])));
		riderTasks.catch(fail);
		const orders = groups.flatMap(group => Array.from({ length: ordersPerGroup }, (_, index) => ({ group, index })));
		await parallel(orders, 4, async ({ group, index }) => createOrder(group, index));
		await riderTasks;
		if (stats.delivered !== totalOrders || movedRiders.size !== totalRiders) {
			throw new Error("Simulation finished before all orders were delivered and riders moved");
		}
		log(`COMPLETE: ${stats.delivered}/${totalOrders} orders delivered; `
			+ `${movedRiders.size}/${totalRiders} riders moved; ${stats.pings} location pings; `
			+ `${stats.conflicts} expected offer conflicts; ${((performance.now() - start) / 1000).toFixed(1)} seconds total.`);
		log(`LOAD_TIME: ${(lastDeliveryMs / 1000).toFixed(3)} seconds from starting order creation to last delivery.`);
		const targetMet = lastDeliveryMs <= targetMs;
		if (reportTarget) {
			log(`TWO_MINUTE_TARGET: ${targetMet ? "MET" : "NOT MET"}; `
				+ `${stats.deliveredWithinTarget}/${totalOrders} confirmed within ${(targetMs / 1000).toFixed(3)} seconds.`);
		}
		log(`RUN_ID: ${runId}`);
		return { ...stats, movingRiders: movedRiders.size, runId,
			setupMs: loadStart - start, loadMs: lastDeliveryMs, targetMet };
	}
	catch (error) {
		fail(error);
		if (riderTasks) await Promise.allSettled([riderTasks]);
		log(`Stopped: created ${stats.created}/${totalOrders}, paid ${stats.paid}, ready ${stats.ready}, `
			+ `offers seen ${observedOffers.size}, accepted ${stats.accepted}, picked up ${stats.pickedUp}, `
			+ `delivered ${stats.delivered}, offer conflicts ${stats.conflicts}, `
			+ `moving riders ${movedRiders.size}/${totalRiders}, pings ${stats.pings}.`);
		if (loadStart !== undefined) {
			log(`LOAD_ELAPSED: ${((performance.now() - loadStart) / 1000).toFixed(3)} seconds; `
				+ `${stats.deliveredWithinTarget}/${totalOrders} confirmed within ${(targetMs / 1000).toFixed(3)} seconds.`);
		}
		log(`RUN_ID: ${runId}`);
		throw fatalError;
	}
	finally {
		clearTimeout(timeout);
		clearTimeout(targetTimer);
		clearInterval(progress);
	}
}

async function main() {
	const args = process.argv.slice(2);
	if (![2, 4].includes(args.length) || args[0] !== "--url"
		|| (args.length === 4 && (args[2] !== "--orders" || !["200", "300"].includes(args[3])))) {
		throw new Error("Usage: node scripts/simulate.cjs --url <test-server-url> [--orders 200|300]");
	}
	let url;
	try {
		url = new URL(args[1]);
	}
	catch {
		throw new Error("Invalid test-server URL");
	}
	if (!["http:", "https:"].includes(url.protocol) || url.username || url.password
		|| url.pathname !== "/" || url.search || url.hash) {
		throw new Error("URL must be an HTTP(S) server origin without credentials or a path");
	}
	if (url.protocol === "http:" && !["localhost", "127.0.0.1", "[::1]"].includes(url.hostname)) {
		throw new Error("Use HTTPS for non-local test servers");
	}
	const webhookSecret = process.env.TOMATO_PAYMENT_WEBHOOK_SECRET;
	if (!webhookSecret) throw new Error("Set TOMATO_PAYMENT_WEBHOOK_SECRET for the test server");
	const orderCount = args.length === 4 ? Number(args[3]) : 200;
	const result = await runSimulation({ baseUrl: url.origin, webhookSecret,
		ordersPerGroup: orderCount / 20, timeoutMs: orderCount === 300 ? 900000 : 300000,
		reportTarget: orderCount === 300 });
	if (orderCount === 300 && !result.targetMet) process.exitCode = 1;
}

if (require.main === module) {
	main().catch(error => {
		console.error(`SIMULATION FAILED: ${error.message}`);
		process.exitCode = 1;
	});
}

module.exports = { runSimulation };
