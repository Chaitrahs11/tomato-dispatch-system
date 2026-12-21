# Architecture

This document includes both the current database foundation and the proposed
application design. JWT verification, role-based authorization and JPA
mappings for users, restaurants and riders are in place. The gated evaluation
actor endpoint, orders, payment webhook, rider locations, offers, dispatch
worker, SSE tracking and grounded support endpoints are implemented.

## Code structure

Code is organized by layer: `controller`, `service`, `repository`, `entity`,
`dto`, `model`, and `handler`. Security configuration lives in `security`.

## Overview

```text
 Customers, restaurants and riders
                 |
                 v
       Spring Boot HTTP API + JWT
         |       |       |       |
         |       |       |       +--> SSE tracking and ETA
         |       |       +----------> Grounded support tools
         |       +------------------> Location ingestion
         v                              |
  Orders and payments                   v
         |                         Redis GEO
         v                    locations and freshness
    PostgreSQL                          ^
 orders, payments, offers,              |
 riders and dispatch jobs               |
         |                              |
         v                              |
  Async dispatch worker ----------------+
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

Flyway creates the initial tables and database constraints at startup.
The application logic that uses them is still planned.

## Important design decisions

- **Assignment safety:** an acceptance transaction will lock the order and
  rider records, recheck the offer and its expiry, and assign only if the
  order is unassigned and the rider has capacity. All paths that change
  capacity must follow the same locking rules. Capacity is consumed on
  acceptance, not when an offer is sent, and is released on completion or
  cancellation when an assignment ends.
- **Job processing:** workers will claim due jobs using database transactions
  and `FOR UPDATE SKIP LOCKED`. Claims need a recovery mechanism for worker
  crashes; jobs must remain safe to retry.
- **Offer expiry:** the worker will schedule retries after 30 seconds; the
  acceptance transaction must independently reject an expired offer even if
  the worker has not processed it yet.
- **Dispatch rounds:** offer the nearest eligible rider who has not yet been
  offered the order in the current round. Skip riders who are offline or at
  capacity and recheck eligibility before each offer. A rider who explicitly
  declines must not be offered the same order again. A rider whose offer timed
  out may be retried in a later round, after other eligible riders have been
  tried and a configurable delay has elapsed. Prioritize newly eligible riders
  who have never received the order over retrying timed-out riders. Stop at a
  configured limit and mark the order for manual intervention. This respects
  an explicit refusal while allowing for missed notifications.

  The database enforces one offer per order, rider and round, but does not
  prevent a declined rider from receiving an offer in a later round. The worker
  must enforce that rule across rounds. The worker, decline handling, retry
  limits and manual-intervention workflow are not implemented yet. A decline
  endpoint would be an extension to the brief's required API.
- **Payments:** verify the signature against the raw request body, check
  timestamp freshness, and record event IDs transactionally. A valid duplicate
  must not apply payment twice; reject a reused event ID with a different
  payload, and check its amount against the order total. Payment status is
  separate from order status; an order cannot transition to `ACCEPTED` until
  payment succeeds.
- **Record updates:** generate UUIDs in Java and update an order's `updated_at`
  in the application whenever the order changes.
- **Locations:** Redis GEO supports nearby searches; a separate last-seen time
  is needed to exclude riders silent for 60 seconds. Redis data is not used to
  enforce capacity.
- **Tracking:** SSE will send authorized customers order status, location and
  an estimated arrival time. ETA is an estimate, not a guaranteed arrival.
- **Support:** tool calls must retrieve authorized order data; if information
  is unavailable, the response must say so instead of inventing details.

The design favors transactional correctness and a simple single deployment.
Redis and PostgreSQL add operational dependencies, and SSE event delivery
would need shared messaging if the application is scaled to multiple instances.
Versioned database migrations and an event-history table are included.
Consistent API error handling, writing event history and concurrent dispatch
integration tests are still planned.
