# Notes: an example tenant application

A small Spring Boot service that keeps notes in a PostgreSQL database, written for the Phase 3
acceptance test: *deploy an app that persists data across task restarts; deleting the app takes a
final snapshot.* It is not part of the platform; it is what a team would deploy on it.

- It reads the connection string the platform injects, `DATABASE_URL=postgresql://user:password@host:5432/db?sslmode=require`,
  and turns it into a JDBC data source (`DatabaseUrl`).
- It migrates its own schema at startup with Flyway (`src/main/resources/db/migration`), as
  [ADR 0022](../../docs/adr/0022-migrations-at-application-startup.md) asks of tenant applications.
- Every answer names the task that served it (`servedBy`, the container's host name), and every
  note the task that wrote it (`writtenBy`), so a note read by a replacement task shows that the
  data outlived the task.

| Request | Answer |
| --- | --- |
| `GET /` | `{"app": "notes", "notes": <count>, "servedBy": ...}`; also the health check, which fails while the database does |
| `POST /notes` `{"text": "..."}` | the new note, `201` |
| `GET /notes` | every note, oldest first |

## Build and run locally

```powershell
.\gradlew.bat test bootJar
$env:DATABASE_URL = "postgresql://mini_paas:mini_paas_dev@127.0.0.1:5433/notes?sslmode=disable"
$env:SERVER_PORT = "8092"; java -jar build\libs\notes.jar
```

## On the platform

```powershell
docker build -t "<platform ECR repository>:notes-1.0.0" .     # builds the jar inside the image
docker push "<platform ECR repository>:notes-1.0.0"
```

On a slow uplink, build it inside AWS instead (`image_builder_enabled = true`, see
[infra/README.md](../../infra/README.md#building-images-in-aws)):

```bash
scripts/build-in-aws.sh examples/notes "<platform ECR repository>" notes-1.0.0
```

Then, in an application with a PostgreSQL add-on `db`: a service `notes` with that image, port
8080, health check `/`, 0.5 vCPU, needing `db` as `DATABASE_URL`
([runbook](../../docs/runbooks/applications-and-addons.md)).
