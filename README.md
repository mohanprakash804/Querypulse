# QueryPulse — Automated MySQL Query Profiler & Index Advisor

> Phase 1 scaffold. Full resume-ready README + architecture diagram arrive in Phase 4.

## Quick start

```bash
docker compose up --build -d
```

| Service      | URL                                      |
|--------------|------------------------------------------|
| App          | http://localhost:8080                    |
| Swagger UI   | http://localhost:8080/swagger-ui.html    |
| Health       | http://localhost:8080/actuator/health    |
| Sandbox info | http://localhost:8080/api/sandbox/status |
| MySQL (host) | `localhost:3307` (user `qp_user`)        |

## Run the app locally (MySQL in Docker)

```bash
docker compose up -d mysql
mvn spring-boot:run
```

## Reset the sandbox DB

```bash
docker compose down -v && docker compose up -d
```
