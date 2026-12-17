# Mini-PaaS Control Plane

This directory contains the Spring Boot control plane for Mini-PaaS.

## Local development

Requirements:

- Java 21
- Docker Desktop

Start PostgreSQL:

```powershell
docker compose up -d
```

Run tests:

```powershell
.\gradlew.bat test
```

Start the API:

```powershell
.\gradlew.bat :api:bootRun
```

The application uses these local database defaults:

```text
DB_URL=jdbc:postgresql://127.0.0.1:5433/mini_paas
DB_USERNAME=mini_paas
DB_PASSWORD=mini_paas_dev
```

Override them with environment variables when running outside local development.

Health check:

```text
http://localhost:8080/actuator/health
```

Flyway applies migrations from `api/src/main/resources/db/migration`. Hibernate validates the schema but does not create or modify it.

## Service API

Start the application, then create a service:

```powershell
$body = @{
  name = "demo"
  image = "nginx:1.27"
  cpu = 256
  memory = 512
  port = 8080
  healthCheckPath = "/"
  replicas = 1
  env = @{ MODE = "development" }
} | ConvertTo-Json

$service = Invoke-RestMethod `
  -Method Post `
  -Uri http://localhost:8080/services `
  -ContentType "application/json" `
  -Body $body

$service
```

List services:

```powershell
Invoke-RestMethod http://localhost:8080/services
```

Read one service:

```powershell
Invoke-RestMethod "http://localhost:8080/services/$($service.id)"
```

Request a new deployment. This only records desired state and creates a `PENDING` deployment; the reconciler acts on it. Deploying to a service that is being deleted returns `409 SERVICE_DELETING`:

```powershell
$deploymentBody = @{
  image = "nginx:1.28"
  cpu = 256
  memory = 512
  port = 8080
  healthCheckPath = "/"
  replicas = 1
  env = @{ MODE = "updated" }
} | ConvertTo-Json

Invoke-RestMethod `
  -Method Post `
  -Uri "http://localhost:8080/services/$($service.id)/deploy" `
  -ContentType "application/json" `
  -Body $deploymentBody
```

Read deployment history:

```powershell
Invoke-RestMethod "http://localhost:8080/services/$($service.id)/deployments"
```

Mark a service for deletion. The reconciler tears it down and marks it `DELETED`; the row remains in PostgreSQL:

```powershell
Invoke-RestMethod `
  -Method Delete `
  -Uri "http://localhost:8080/services/$($service.id)"
```

## Module boundaries

- `api`: REST controllers, DTOs, validation, and application services
- `domain`: JPA entities and repository ports
- `reconciler`: desired-state reconciliation
- `provider`: the `ComputeProvider` abstraction and the in-memory `FakeComputeProvider`; the AWS implementation comes in later Phase 1 days

The API does not call AWS directly. It records desired state in PostgreSQL for the reconciler.

## Reconciler

Each service is reconciled in three steps, so no database transaction is open while the provider works:

1. **Claim:** a short transaction takes a 30-second lease (`locked_until` plus a random `lease_token`) and commits it.
2. **Work:** idempotent provider calls, outside any transaction.
3. **Record:** a short transaction releases the lease only if the token still matches, then writes the outcome. After a failure the service backs off exponentially (5s doubling to 5 minutes).

A full resync runs on `RECONCILER_SCHEDULE_CRON` (every minute by default) and also corrects drift. See `docs/adr/0014-reconciler-leases-backoff-and-fencing.md`.
