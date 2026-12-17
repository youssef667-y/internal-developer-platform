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

Request a new deployment. This only records desired state and creates a `PENDING` deployment; it does not call AWS yet:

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

Mark a service for deletion. The row remains in PostgreSQL for the future reconciler:

```powershell
Invoke-RestMethod `
  -Method Delete `
  -Uri "http://localhost:8080/services/$($service.id)"
```

## Module boundaries

- `api`: REST controllers, DTOs, validation, and application services
- `domain`: JPA entities and repository ports
- `reconciler`: desired-state reconciliation, added in a later Phase 1 day
- `provider`: compute provider abstractions and AWS implementations, added in later Phase 1 days

The API does not call AWS directly. It records desired state in PostgreSQL for the reconciler.
