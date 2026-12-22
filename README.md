# tomato-dispatch-system

## Local databases

Docker Desktop and Docker Compose are required. In the project root, create a
local `.env` file containing `POSTGRES_DB`, `POSTGRES_USER`, and
`POSTGRES_PASSWORD`. Use a password for local development only. This file is
ignored by Git; do not commit it or reuse the password for deployment.

Start the databases:

```powershell
docker compose up -d
docker compose ps
```

PostgreSQL is available on `localhost:5433` and Redis on `localhost:6379`.
Both services are bound to your computer only. Docker volumes retain their data
when the containers are stopped. To stop the services without deleting data:

```powershell
docker compose down
```

PostgreSQL applies the database name, user and password only when its data
volume is first initialized. Changing `.env` later does not change an existing
database's credentials.

## Run and test the application

The application also requires `TOMATO_JWT_SECRET`: a base64-encoded random key
of at least 32 bytes. Generate a development key in your current PowerShell
session without printing it:

```powershell
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
$env:TOMATO_JWT_SECRET = [Convert]::ToBase64String($bytes)
```

This key lasts only for the current terminal session; restarting the terminal
and generating a new key invalidates previously issued tokens. For a stable
local key, store a securely generated value in the ignored `.env` file.

With both databases healthy and the key configured, run:

```powershell
mvn test
mvn spring-boot:run
```

Spring Boot reads the local `.env` file for the PostgreSQL settings. The tests
check connections to both services, so they require the containers to be running.
Flyway applies versioned database migrations when the application starts.
The application and tests use UTC as their JVM timezone for consistent database
connections and timestamps. JWT verification and role-based authorization,
JPA mappings, the evaluation actor endpoint, order APIs, payment webhook, rider
offers and the PostgreSQL dispatch worker are implemented. The worker retries timed-out
offers after other nearby eligible riders have been tried; explicitly declined
riders are excluded. Dispatch concurrency and recovery still need broader
integration testing.

The normal test suite includes an order journey, simultaneous order creation
and offer acceptance, rider capacity, expired offers, payment and tracking
checks. A separate opt-in local load test creates 100 test riders and 300
ready orders, runs the scheduled worker, and simulates immediate rider
acceptance and delivery using up to eight concurrent rider requests:

```powershell
mvn "-Dtest=DispatchLoadIntegrationTests" "-Dtomato.stress=true" test
```

Run the load test only against dedicated test PostgreSQL and Redis instances.
It seeds ready, paid orders directly and does not replace a concurrent
end-to-end live deployment test or the competition simulator.

## Evaluation actors

The test hook `POST /api/eval/actors` is disabled by default. Set
`TOMATO_EVAL_ENABLED=true` in the environment to enable it for evaluation.
When enabled, it is publicly accessible and creates accounts and bearer tokens;
do not enable it outside a controlled evaluation environment.

Its request is:

```json
{"riders": 1, "restaurants": 1, "customers": 1,
 "near": {"lat": 12.9716, "lng": 77.5946}, "rider_capacity": 2}
```

Each actor count must be between 0 and 1,000 per request, and capacity must be
positive. The response has `riders`, `restaurants`, and `customers` arrays,
with an `id` and `token` for each actor and `capacity` for riders. Initial
rider locations are stored in Redis near the specified coordinates.
Redis GEO supports latitudes from -85.05112878 to 85.05112878.

For deployment, configure `SPRING_DATASOURCE_URL`, `SPRING_DATASOURCE_USERNAME`,
`SPRING_DATASOURCE_PASSWORD`, `SPRING_DATA_REDIS_HOST`, and
`SPRING_DATA_REDIS_PORT`, and `TOMATO_JWT_SECRET` using the hosting provider's
environment settings. If Redis requires them, also configure
`SPRING_DATA_REDIS_USERNAME`, `SPRING_DATA_REDIS_PASSWORD`, and
`SPRING_DATA_REDIS_SSL_ENABLED=true`. Set `TOMATO_PAYMENT_WEBHOOK_SECRET` to
the provider's webhook secret; the competition test secret is
`whsec_aiopen_r2_test`. `PORT` is used as the HTTP port when supplied by the
host. Enable `TOMATO_EVAL_ENABLED=true` only in a controlled evaluation
environment. Use a securely generated deployment key and deployment
credentials rather than the local `.env` file.

The root `Dockerfile` builds and runs the Spring Boot application on Java 17.
The host must also provide reachable PostgreSQL and Redis services; the
container does not start either database.
AI support is optional. To enable it, set `CLOUDFLARE_ACCOUNT_ID` and
`CLOUDFLARE_API_TOKEN`; optionally set `CLOUDFLARE_AI_MODEL` to override the
default Workers AI model. If these credentials are absent, support uses its
database-grounded rule-based answers.

## Free-tier deployment option

The current application configuration can use hosted services through the
environment variables above. A reasonable no-paid-plan starting point is:

| Component | Free option | Current published limits and caveats |
| --- | --- | --- |
| Spring Boot container | [Render Free web service](https://render.com/docs/free) | 512 MB RAM, 0.1 CPU, 750 instance hours per workspace/month; spins down after 15 minutes without inbound traffic. Cold starts make dispatch unsuitable for strict response-time guarantees. |
| PostgreSQL | [Neon Free](https://neon.tech/pricing) | Permanent free plan, no credit card; 100 CU-hours/project/month, 1 GB/project and 5 GB egress/project/month. Compute suspends after quota limits. |
| Redis GEO | [Upstash Redis Free](https://upstash.com/pricing/redis) | 250 MB and 500,000 commands/month; one database per free account. Confirm GEO commands are enabled for the selected database before evaluation. |

These are provider-published limits checked on 2026-12-22 and may change.
Do not upgrade plans or add billing details if you need to avoid charges.
Render's free application service can sleep, so this stack is appropriate for a
demo, not a guarantee of always-on dispatch. Render's free PostgreSQL database
expires after 30 days; use Neon instead for a longer-lived free database.

### Free model options

Downloading open-weight models from [Hugging Face](https://huggingface.co/)
does not usually incur an API charge, but the selected model's license still
applies and inference needs compute. The Hugging Face Spaces hardware page
currently says CPU Basic provides 2 vCPU and 16 GB RAM, but creating a new
compute-based Space requires a paid plan. Running a downloaded model locally
with a runtime such as Ollama avoids hosted inference fees, but does not make
the model available to a deployed Render service.

[Cloudflare Workers AI](https://developers.cloudflare.com/workers-ai/platform/pricing/)
publishes a free allocation of 10,000 Neurons per day on its Free plan. Usage
above that requires upgrading to Workers Paid. When configured, support sends
the normalized question category and minimal authorized order facts (status,
payment status, rider-assignment flag and delay reason) to Cloudflare; it does
not send the raw question, order ID, name, address or coordinates. Without
Cloudflare credentials, or if the provider fails, database-grounded rule-based
answers remain available. [Google's Gemini API free tier](https://ai.google.dev/gemini-api/docs/pricing)
is another option, but Google's terms state that content submitted under the
unpaid quota may be used to improve products and reviewed by people; this
project does not use Gemini.

See [ARCHITECTURE.md](ARCHITECTURE.md) for the implementation and remaining gaps.

## API status

| Area | Status |
| --- | --- |
| JWT authentication and roles | Implemented |
| User, restaurant and rider persistence | Implemented |
| Evaluation actor hook | Implemented, disabled by default |
| Order creation and idempotency | Implemented |
| Order state transitions | Implemented; lifecycle tests are limited |
| Signed payment webhook | Implemented |
| Rider location ingestion | Implemented |
| Rider offer listing and acceptance | Implemented |
| PostgreSQL dispatch worker | Implemented; concurrency/recovery testing remains |
| SSE live tracking | Implemented; location/status events, heartbeat, initial reconnect snapshot and estimated ETA |
| Grounded support answers | Implemented; optional Cloudflare Workers AI function calling with rule-based fallback |
| OpenAPI at `/docs` | Implemented |

Required order endpoints:

- `POST /api/orders`
- `POST /api/orders/{id}/status`
- `GET /api/orders/{id}`
- `POST /api/riders/{id}/location`
- `GET /api/riders/{id}/offers`
- `POST /api/riders/{id}/offers/{offerId}/accept`
- `POST /api/riders/{id}/offers/{offerId}/decline`
- `GET /api/orders/{id}/track`
- `POST /api/payments/webhook`
- `POST /api/support/ask`
- `POST /api/eval/actors`

The ETA is a straight-line distance estimate using a configurable average
speed, not a route-aware or guaranteed arrival time. AI answers are optional
and depend on Cloudflare credentials and available quota; the rule-based
database-grounded fallback remains available.