"use strict";

const assert = require("node:assert/strict");
const crypto = require("node:crypto");
const http = require("node:http");
const { test } = require("node:test");
const { runSimulation } = require("./simulate.cjs");

async function mockServer({ failLocations = false, noOffers = false, badGateway = false,
	actorDelayMs = 0, deliveryDelayMs = 0 } = {}) {
	const riders = [];
	const positions = new Map();
	const orders = new Map();
	const actorRequests = [];
	const paymentIds = [];
	let nextId = 0;
	const server = http.createServer(async (req, res) => {
		const chunks = [];
		for await (const chunk of req) chunks.push(chunk);
		const raw = Buffer.concat(chunks).toString();
		const body = raw ? JSON.parse(raw) : null;
		const reply = (status, data) => {
			res.writeHead(status, { "Content-Type": "application/json" });
			res.end(JSON.stringify(data));
		};
		if (req.url === "/api/eval/actors") {
			actorRequests.push(body);
			if (actorDelayMs) await new Promise(resolve => setTimeout(resolve, actorDelayMs));
			if (badGateway) {
				res.writeHead(502, { "Content-Type": "text/plain" });
				return res.end("Bad gateway");
			}
			if (body.riders > 5 || body.restaurants > 5 || (body.riders && body.restaurants)) {
				return reply(503, { error: { code: "BATCH_TOO_LARGE" } });
			}
			const actors = count => Array.from({ length: count }, () => {
				const id = String(++nextId);
				return { id, token: `token-${id}` };
			});
			const created = { riders: actors(body.riders), restaurants: actors(body.restaurants),
				customers: actors(body.customers) };
			riders.push(...created.riders);
			reply(200, created);
		}
		else if (req.url === "/api/orders") {
			const id = String(++nextId);
			orders.set(id, { status: "PLACED" });
			reply(200, { id, status: "PLACED" });
		}
		else if (req.url === "/api/payments/webhook") {
			const [, timestamp, signature] = /^t=(\d+),v1=([a-f0-9]+)$/.exec(req.headers["x-signature"]) || [];
			const expected = crypto.createHmac("sha256", "test-secret").update(`${timestamp}.${raw}`).digest("hex");
			if (signature !== expected) return reply(401, { error: { code: "INVALID_SIGNATURE" } });
			paymentIds.push(body.id);
			orders.get(body.data.order_id).paid = true;
			reply(200, {});
		}
		else if (/^\/api\/riders\/[^/]+\/location$/.test(req.url)) {
			if (failLocations) return reply(503, { error: { code: "UNAVAILABLE" } });
			const id = req.url.split("/")[3];
			const points = positions.get(id) || [];
			points.push(body);
			positions.set(id, points);
			reply(200, {});
		}
		else if (/^\/api\/riders\/[^/]+\/offers$/.test(req.url)) {
			const rider = req.url.split("/")[3];
			const offers = [...orders.entries()].filter(([, order]) => !noOffers
				&& order.status === "READY" && order.offeredRider === rider)
				.map(([id]) => ({ offer_id: id, order_id: id }));
			reply(200, { offers });
		}
		else if (/^\/api\/riders\/[^/]+\/offers\/[^/]+\/accept$/.test(req.url)) {
			const order = orders.get(req.url.split("/")[5]);
			if (order.status !== "READY") return reply(409, { error: { code: "OFFER_NOT_ACTIVE" } });
			order.status = "ASSIGNED";
			order.rider = req.url.split("/")[3];
			reply(200, {});
		}
		else if (/^\/api\/orders\/[^/]+\/status$/.test(req.url)) {
			const order = orders.get(req.url.split("/")[3]);
			if (body.status === "READY") {
				if (!order.paid) return reply(409, { error: { code: "UNPAID" } });
				order.offeredRider = riders[[...orders.keys()].indexOf(req.url.split("/")[3]) % riders.length].id;
			}
			if (body.status === "DELIVERED" && deliveryDelayMs) {
				await new Promise(resolve => setTimeout(resolve, deliveryDelayMs));
			}
			order.status = body.status;
			reply(200, { status: body.status, riderId: order.rider || null });
		}
		else reply(404, { error: { code: "NOT_FOUND" } });
	});
	await new Promise(resolve => server.listen(0, "127.0.0.1", resolve));
	return { server, positions, orders, actorRequests, paymentIds,
		url: `http://127.0.0.1:${server.address().port}` };
}

test("creates 200 paid orders, delivers them and moves all 100 riders", async t => {
	const mock = await mockServer();
	t.after(() => mock.server.close());
	const result = await runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		pingIntervalMs: 20, pollIntervalMs: 20, timeoutMs: 30000, log: () => {} });
	assert.equal(result.created, 200);
	assert.equal(result.paid, 200);
	assert.equal(result.delivered, 200);
	assert.equal(result.movingRiders, 100);
	assert.equal(mock.positions.size, 100);
	assert.equal(mock.actorRequests.reduce((sum, request) => sum + request.customers, 0), 1);
	for (const points of mock.positions.values()) {
		assert.ok(points.length >= 2);
		assert.notDeepEqual(points[0], points[1]);
	}
	assert.ok([...mock.orders.values()].every(order => order.status === "DELIVERED"));
});

test("300-order mode reports the run ID and the measured target", async t => {
	const mock = await mockServer();
	t.after(() => mock.server.close());
	const messages = [];
	const result = await runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		ordersPerGroup: 15, pingIntervalMs: 20, pollIntervalMs: 20, timeoutMs: 30000,
		reportTarget: true, log: message => messages.push(message) });
	assert.equal(result.delivered, 300);
	assert.equal(result.movingRiders, 100);
	assert.equal(result.deliveredWithinTarget, 300);
	assert.equal(result.targetMet, true);
	assert.equal(mock.paymentIds.length, 300);
	assert.ok(mock.paymentIds.every(id => id.startsWith(`simulator-${result.runId}-`)));
	assert.ok(messages.some(message => message.startsWith(`RUN_ID: ${result.runId}`)));
	assert.ok(messages.some(message => message.startsWith("TWO_MINUTE_TARGET: MET")));
});

test("measures delivery time after actor setup, not from program start", async t => {
	const mock = await mockServer({ actorDelayMs: 200 });
	t.after(() => mock.server.close());
	const result = await runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, pingIntervalMs: 10, pollIntervalMs: 10,
		timeoutMs: 5000, targetMs: 500, reportTarget: true, log: () => {} });
	assert.ok(result.setupMs >= 500);
	assert.ok(result.loadMs < 500);
	assert.equal(result.targetMet, true);
});

test("reports the two-minute target as missed when delivery is late", async t => {
	const mock = await mockServer({ deliveryDelayMs: 200 });
	t.after(() => mock.server.close());
	const messages = [];
	const result = await runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, pingIntervalMs: 10, pollIntervalMs: 10,
		timeoutMs: 5000, targetMs: 100, reportTarget: true, log: message => messages.push(message) });
	assert.equal(result.delivered, 1);
	assert.equal(result.deliveredWithinTarget, 0);
	assert.equal(result.targetMet, false);
	assert.ok(messages.some(message => message.startsWith("TWO_MINUTE_TARGET: NOT MET")));
});

test("reports a failed location request instead of claiming success", async t => {
	const mock = await mockServer({ failLocations: true });
	t.after(() => mock.server.close());
	await assert.rejects(runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, pingIntervalMs: 10, pollIntervalMs: 10,
		timeoutMs: 5000, log: () => {} }), /HTTP 503, UNAVAILABLE/);
});

test("reports the HTTP status when the server returns a non-JSON error", async t => {
	const mock = await mockServer({ badGateway: true });
	t.after(() => mock.server.close());
	await assert.rejects(runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, timeoutMs: 5000, log: () => {} }),
	/HTTP 502, non-JSON response/);
});

test("reports the endpoint when an individual request times out", async t => {
	const mock = await mockServer({ actorDelayMs: 200 });
	t.after(() => mock.server.close());
	await assert.rejects(runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, requestTimeoutMs: 50,
		timeoutMs: 5000, log: () => {} }), /POST \/api\/eval\/actors timed out after 50 ms/);
});

test("fails when orders are not delivered before the deadline", async t => {
	const mock = await mockServer({ noOffers: true });
	t.after(() => mock.server.close());
	const messages = [];
	await assert.rejects(runSimulation({ baseUrl: mock.url, webhookSecret: "test-secret",
		groupCount: 1, ridersPerGroup: 1, ordersPerGroup: 1, pingIntervalMs: 20, pollIntervalMs: 20,
		timeoutMs: 300, log: message => messages.push(message) }), /Simulation timed out/);
	assert.ok(messages.some(message => /offers seen 0, accepted 0, picked up 0, delivered 0/.test(message)));
});
