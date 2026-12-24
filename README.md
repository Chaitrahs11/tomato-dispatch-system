# Tomato Dispatch System

A Java and Spring Boot backend for managing orders, payments, rider dispatch,
live tracking, and customer support.

The application uses PostgreSQL for order data and Redis for rider locations.
Flyway creates or updates the database tables when the application starts.

## What the application does

- Creates orders and handles mock payment webhooks.
- Sends offers to eligible riders and manages order status changes.
- Streams order and rider-location updates using server-sent events (SSE).
- Answers support questions using authorized order data.
- Provides API documentation at `/docs`.

The payment webhook is for the competition's mock payment flow, not a real
payment gateway. The tracking ETA is a straight-line estimate, not a guarantee.
Support can use rule-based answers when an AI provider is unavailable.
Repeated payment events are rejected without applying the payment again.

## Run locally

### Prerequisites

- Java 17 and Maven
- Docker Desktop with Docker Compose

### 1. Start PostgreSQL and Redis

If you don't already have a `.env` file in the project root, create one:

```properties
POSTGRES_DB=tomato_dispatch_db
POSTGRES_USER=<local_username>
POSTGRES_PASSWORD=<local_password>
```

Replace the placeholders with local development values. The `.env` file is
Git-ignored; never commit it or use real credentials in documentation.

```powershell
docker compose up -d
docker compose ps
```

PostgreSQL runs locally on port `5433`, and Redis on port `6379`. Docker
volumes retain their data after `docker compose down`. Changing the PostgreSQL
settings later does not change an already initialized database volume.

### 2. Configure a JWT secret

The app requires `TOMATO_JWT_SECRET`, a base64-encoded random key of at least
32 decoded bytes. For a temporary local key, run this in PowerShell:

```powershell
$bytes = New-Object byte[] 32
$rng = [System.Security.Cryptography.RandomNumberGenerator]::Create()
try { $rng.GetBytes($bytes) } finally { $rng.Dispose() }
$env:TOMATO_JWT_SECRET = [Convert]::ToBase64String($bytes)
```

The key lasts for the current terminal session. Changing it invalidates tokens
issued with the previous key. A stable local key can be stored in `.env`.

### 3. Start the app

```powershell
mvn spring-boot:run
```

Open [http://localhost:8080/docs](http://localhost:8080/docs). Flyway applies
the migrations to the configured PostgreSQL database at startup.

## Tests

Run the regular tests using **dedicated test databases**, not shared or
production data:

```powershell
mvn test
```

The integration tests require PostgreSQL and Redis. To avoid real AI calls
during tests, ensure Groq has no token configured. Mocked AI tests do not
prove that a live provider works.

There is also an opt-in load test with 100 riders and 300 seeded ready orders:

```powershell
mvn "-Dtest=DispatchLoadIntegrationTests" "-Dtomato.stress=true" test
```

Use isolated test databases for this test. It is a local simulation, not a
live deployment or competition-simulator test.

### Moving-rider simulator

The simulator uses the HTTP API to create 200 paid orders and 100 riders,
periodically send changing rider locations, accept offers, and deliver orders.
It prints progress and exits unsuccessfully if the run fails or times out after
five minutes. It requires Node.js 20.3 or newer, evaluation actors enabled on the
target (`TOMATO_EVAL_ENABLED=true`), and the target's webhook secret.
It creates actors in small, sequential batches to limit the initial burst.

Use **only a dedicated test deployment and test databases**. This creates
persistent actors, orders, and payment records, sends substantial traffic, and
does not delete the data afterward. It is not a production workload generator
or a guarantee of competition load-test performance.

For the competition's documented mock webhook secret, in PowerShell:

```powershell
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = "whsec_aiopen_r2_test"
node .\scripts\simulate.cjs --url http://localhost:8080
```

Replace the URL with the origin of your dedicated test deployment to run it
there. The secret must match that deployment's configuration; never put a real
secret in a command that might be shared or committed. Run the simulator's
focused mock-server tests with `node --test .\scripts\simulate.test.cjs`.

To run the 300-order variant with 100 moving riders:

```powershell
node .\scripts\simulate.cjs --url http://localhost:8080 --orders 300
```

This prints a run ID, setup time, delivery progress at two minutes, and the
time from starting order creation until the last confirmed delivery. Actor
creation is excluded from that load time; order creation, payments, dispatch
and delivery are included. The run continues after two minutes to measure a
late finish, up to 15 minutes total including setup. It exits unsuccessfully
if it misses the two-minute target or fails.

The simulator checks its own successful acceptances and the assigned rider
returned during pickup and delivery. It is not the evaluator's simulator and
does not independently verify every concurrent assignment or historical
capacity on the server. A passing run alone is not proof of the evaluation
result. Use the printed run ID to identify the synthetic payment events.

#### Live Google Cloud deployment

- Swagger UI: https://tomato-dispatch-454000375857.asia-south1.run.app/swagger-ui/index.html
- Runs on Google Cloud Run (asia-south1), with Cloud SQL for PostgreSQL and
  Memorystore for Redis.
- Evaluation actors (`TOMATO_EVAL_ENABLED`) are enabled only during evaluator
  testing and are turned off otherwise.

To run the simulator against it:

```powershell
$env:TOMATO_PAYMENT_WEBHOOK_SECRET = "<webhook secret from the deployer>"
node .\scripts\simulate.cjs --url https://tomato-dispatch-454000375857.asia-south1.run.app --orders 300
```

#### Recorded Google Cloud run

On 2026-12-24, a 300-order run against a Google Cloud Run deployment
(Cloud SQL and Memorystore) met the two-minute target (run ID
`d0716bca-f4fa-435e-ad3d-f115600a65d5`).

- 300/300 orders were delivered and 100/100 riders moved, with 1,400 location
  pings and zero expected offer conflicts.
- All 300 orders were confirmed delivered within 120 seconds.
- Load time, from the start of order creation to the last delivery, was 69.7
  seconds; the whole run took 78.3 seconds, including actor setup.

Simulator output:

```text
COMPLETE: 300/300 orders delivered; 100/100 riders moved; 1400 location pings; 0 expected offer conflicts; 78.3 seconds total.
LOAD_TIME: 69.699 seconds from starting order creation to last delivery.
TWO_MINUTE_TARGET: MET; 300/300 confirmed within 120.000 seconds.
RUN_ID: d0716bca-f4fa-435e-ad3d-f115600a65d5
```

This was a single run of the simulator. Results depend on hosting and may vary
between runs.

The Groq provider test class also contains an opt-in live test using synthetic
facts. It requires credentials in the test process, consumes provider quota,
and does not load `.env` automatically.

To test the Groq tool-calling flow from PowerShell without displaying the key:

```powershell
$key = Read-Host "Groq API key" -AsSecureString
$env:GROQ_API_TOKEN = [System.Net.NetworkCredential]::new("", $key).Password
$env:TOMATO_GROQ_LIVE_TEST = "true"
.\mvnw.cmd "-Dtest=GroqSupportAssistantTests#callsGroqWithSyntheticFacts" test
Remove-Item Env:\GROQ_API_TOKEN, Env:\TOMATO_GROQ_LIVE_TEST
```

Set `GROQ_AI_MODEL` in the same terminal first if the deployment uses a
non-default model. This test makes real provider calls using synthetic facts;
it does not test the deployed application.

## Deploy the application

The repository includes a [Dockerfile](Dockerfile) for the application. The
container does **not** create PostgreSQL or Redis; both must be available
separately. For example, an existing Neon PostgreSQL database and Upstash
Redis database can be reused from a VM.

1. Prepare a host with Docker, PostgreSQL and Redis access.
2. Configure the environment variables below using your host's secret settings
   or a protected deployment-only `.env` file.
3. Build and start the application container.
4. Configure HTTPS and verify `/docs` and the required API flows.

For a VM using its own protected deployment `.env` file:

```powershell
docker build -t tomato-dispatch .
docker run -d --name tomato-dispatch --restart unless-stopped --env-file .env -p 127.0.0.1:8080:8080 tomato-dispatch
```

These commands assume `PORT` is unset or `8080`. The port is bound to the VM's
loopback interface. Configure an HTTPS reverse proxy or load balancer to expose
the service; do not expose the database or Redis ports publicly. Provider
setup, firewall rules, backups, and monitoring are the deployer's responsibility.

### Deployment environment

| Variable | Purpose |
| --- | --- |
| `SPRING_DATASOURCE_URL` | PostgreSQL JDBC URL, including TLS settings if required |
| `SPRING_DATASOURCE_USERNAME` | PostgreSQL username |
| `SPRING_DATASOURCE_PASSWORD` | PostgreSQL password |
| `SPRING_DATA_REDIS_HOST` | Redis TCP hostname |
| `SPRING_DATA_REDIS_PORT` | Redis TCP port |
| `SPRING_DATA_REDIS_USERNAME` | Redis username, if required |
| `SPRING_DATA_REDIS_PASSWORD` | Redis password, if required |
| `SPRING_DATA_REDIS_SSL_ENABLED` | Set to `true` when Redis requires TLS |
| `TOMATO_JWT_SECRET` | Stable base64-encoded signing key |
| `TOMATO_PAYMENT_WEBHOOK_SECRET` | Webhook signing secret for the intended test environment |
| `TOMATO_EVAL_ENABLED` | Set to `true` only for a controlled evaluation |
| `GROQ_API_TOKEN` | Groq API key; omit to use rule-based support |
| `GROQ_AI_MODEL` | Optional Groq model override |
| `PORT` | HTTP port; defaults to `8080` |

Use the Redis **TCP connection details**, not an HTTP REST endpoint. The app
needs an existing PostgreSQL database and permission to apply migrations.
Flyway creates tables; it does not copy data from another database.

Never put credentials in the repository or share them in chat. Reusing the
same databases means deployments share data; avoid running two dispatch workers
against them concurrently unless that setup has been tested.

The existing Render free deployment can sleep, which also pauses its dispatch
worker. A VM may avoid that sleep but can still incur charges and needs
maintenance. Check the hosting provider's current terms and limits; neither
option guarantees availability or competition performance.

## Support and AI

Support returns one of these `answerSource` values:

- `RULE_BASED`: Groq is not configured.
- `RULE_BASED_FALLBACK`: Groq failed.
- `AI`: Groq returned an answer.

Set `GROQ_API_TOKEN` to enable Groq. `GROQ_AI_MODEL` optionally overrides the
default `openai/gpt-oss-120b` model. Groq uses Spring AI with reasoning replay
disabled; its order-facts tool can only access facts for the order authorized
by the application.

Groq receives a normalized question category and minimal authorized order
facts, not the raw question, order ID, name, address, or coordinates. Both an
isolated Spring AI probe and the application's Groq adapter have completed
live synthetic tool calls. A real-order application request and deployment
still need live verification. AI answers can still be incorrect despite
grounding prompts.

## Evaluation and API

`POST /api/eval/actors` creates test actors and tokens. It is disabled by
default; enabling it makes the endpoint public, so use it only in a controlled
evaluation environment.

The main endpoints are:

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

See [ARCHITECTURE.md](ARCHITECTURE.md) for implementation details and
limitations.
