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
connections and timestamps. JWT verification and role-based authorization are
in place, as are JPA mappings for users, restaurants and riders and the
evaluation actor endpoint described below. General account creation and the
order and dispatch APIs are not implemented yet.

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
environment settings. Use a securely generated deployment key and deployment
credentials rather than the local `.env` file.

See [ARCHITECTURE.md](ARCHITECTURE.md) for the proposed design and current status.

## API status

| Area | Status |
| --- | --- |
| JWT authentication and roles | Implemented |
| User, restaurant and rider persistence | Implemented |
| Evaluation actor hook | Implemented, disabled by default |
| Order creation and idempotency | Implemented |
| Order state transitions | Implemented |
| Signed payment webhook | Implemented |
| Rider location ingestion | Implemented |
| Rider offer listing and acceptance | Implemented |
| PostgreSQL dispatch worker | Implemented |
| SSE live tracking | Implemented |
| Grounded support answers | Implemented |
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