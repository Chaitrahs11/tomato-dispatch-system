# Architecture

This document describes the current implementation and its remaining gaps.
JWT verification, role-based authorization, order and payment APIs, rider
location ingestion, offers, the PostgreSQL dispatch worker and SSE live
tracking are implemented. The ETA is a straight-line estimate, not route-aware.
Support can optionally use Groq tool calling; if it is
unconfigured or unavailable, deterministic database-grounded answers are used.

## Code structure

Code is organized by layer: `controller`, `service`, `repository`, `entity`,
`dto`, `model`, and `handler`. Security configuration lives in `security`.

## Overview

```text
 Customers, restaurants, riders       Payment provider (mock webhook)
            |  REST and SSE                  |  signed webhook
            v                                v
 +--------------------------------------------------------------+
 |  Spring Boot HTTP API + JWT                                  |
 |  (same deployable as the async dispatch worker)              |
 +--------------------------------------------------------------+
        |                     |                       |
        | orders, payments,   | rider location pings  | support question
        | webhook events      | and SSE positions     | (order facts only)
        v                     v                       v
 +-----------------+   +-----------------+   +------------------+
 |   PostgreSQL    |   |    Redis GEO    |   | Groq (optional)  |
 | orders, payments|   | locations and   |   | minimal facts,   |
 | offers, riders, |   | freshness       |   | never raw text   |
 | dispatch jobs   |   +-----------------+   +------------------+
 +-----------------+
          ^                    ^
          | jobs and offers    | nearby rider searches
          |                    |
          +--- Async dispatch worker ---+
```

The API and worker can run in one deployable. Dispatch runs from a durable
PostgreSQL-backed job queue, not in the HTTP request. Redis is used for nearby
rider searches and recent locations, not as the source of truth for orders or
assignments.

## Data model

| Data | Purpose |
| --- | --- |
| Users | Identity, role and authentication information. |
| Restaurants | Restaurant identity and pickup coordinates. |
| Riders | Rider identity, capacity and active assignment count. |
| Orders | Customer, restaurant, order and payment statuses, total, destination and assigned rider. |
| Order idempotency records | Customer-scoped key, request fingerprint and created order. |
| Payment events | Provider event ID and processing result to prevent duplicate effects. |
| Dispatch offers | Order, rider, round, status and expiry of each offer. |
| Dispatch jobs | Durable work and scheduling information for dispatch and retries. |

Flyway creates the tables and database constraints at startup. The API and
worker use these tables; the sections below distinguish current behavior from
remaining design and verification work.

## Important design decisions

- **Assignment safety:** acceptance locks the order and rider, checks that
  the offer is current, the order is READY/unassigned, and capacity remains.
  The order stays READY when assigned and advances to PICKED_UP and DELIVERED
  through the rider status endpoint. Capacity is released on delivery or
  cancellation.
- **Job processing:** the worker claims due jobs with transactions and
  `FOR UPDATE SKIP LOCKED`. Offer and job updates commit atomically. An
  unexpected processing error is no longer swallowed; the transaction rolls
  back and the scheduler logs it, allowing the pending job to be retried.
  Each scheduler cycle processes up to 25 jobs, each in its own transaction.
- **Offer expiry and retries:** offers expire after 30 seconds, after which the
  worker immediately tries the next eligible rider.
  A timed-out rider is retried only after all nearby, currently eligible riders
  with no prior offer have been tried. Declined riders are excluded. The retry
  delay defaults to 30 seconds and the maximum is 10 offers per order; both are
  configurable with `TOMATO_DISPATCH_RETRY_DELAY_SECONDS` and
  `TOMATO_DISPATCH_MAX_OFFERS_PER_ORDER`. The unique insert uses
  `ON CONFLICT DO NOTHING` so a concurrent/duplicate offer does not abort the
  PostgreSQL transaction. Exhausted jobs are marked FAILED; an operator-facing
  manual-intervention workflow is still needed.
- **Payments:** verify the signature against the raw request body, check
  timestamp freshness, and record event IDs transactionally. An identical
  replay is rejected without applying payment twice; a reused event ID with a
  different payload is rejected as a conflict. Check the amount against the
  order total. Payment status is
  separate from order status; an order cannot transition to `ACCEPTED` until
  payment succeeds.
- **Record updates:** generate UUIDs in Java and update an order's `updated_at`
  in the application whenever the order changes.
- **Locations:** Redis GEO supports nearby searches; a Lua script filters the
  distance-ordered results against last-seen timestamps in one Redis operation,
  excluding riders silent for 60 seconds without a network call per rider.
  Redis data is not used to enforce capacity.
- **Tracking:** the authorized SSE endpoint sends an initial snapshot, order
  status changes, fresh rider-location updates and 15-second heartbeat
  comments. Browser reconnects receive a new current snapshot; historical
  replay via event IDs is not implemented. ETA is a straight-line distance
  divided by a configurable assumed average speed, not a road-route estimate.
- **Support:** the application authorizes access before answering. Groq
  receives only a normalized question category and
  minimal order facts (status, payment status, rider-assignment flag and delay
  reason), never the raw question, order ID, name, address or coordinates. The
  model is asked to use the allow-listed order-facts tool; provider errors or
  missing credentials fall back to deterministic database-grounded answers.
  Groq uses Spring AI and executes at most one validated, argument-free tool
  call; reasoning replay is disabled for its follow-up request.
  Configure `GROQ_API_TOKEN` to enable Groq.

The design favors transactional correctness and a simple single deployment.
Redis and PostgreSQL add operational dependencies, and SSE event delivery
would need shared messaging if the application is scaled to multiple instances.
Versioned database migrations and an event-history table are included.
Order idempotency and webhook deduplication use conflict-safe database inserts,
but concurrent integration tests are still needed. Consistent API error
handling, writing event history, and concurrent dispatch/capacity integration
tests are still planned.
