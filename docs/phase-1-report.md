# Tomato Live Phase 1 report

## Executive summary

Phase 1 delivers a Java 21 Spring Boot application with an executable JAR and a Linux container image. PostgreSQL and Flyway provide the durable schema foundation. Spring Data JPA validates mappings against the migrated schema, Spring Data Redis provides connectivity, and Actuator and Swagger UI expose the first HTTP endpoints. Business modules will be added in their respective phases.

## Environment and technology choices

The workspace was empty at inspection and had no Git metadata. The host ran Windows 11 on amd64 with PowerShell and Git 2.55.0. The default Java and installed Maven initially resolved to Oracle JDK 26.0.2 and Maven 3.9.16. Temurin 21.0.12.1 was already installed and was selected through `JAVA_HOME` for host builds. A Gradle distribution was cached, but there was no project build configuration to preserve. No standalone `psql` or `redis-server` command was available on PATH.

Docker CLI 29.6.2 and Compose 5.3.1 were installed. Docker Desktop's Linux engine was initially stopped. After starting it, the working engine used the `desktop-linux` context and reported Linux/amd64. The host's existing `DOCKER_HOST` pointed to the default Windows pipe, so verification selected the Linux context explicitly for Compose and set its pipe for Maven in the test shell.

| Component | Selected version | Reason |
| --- | --- | --- |
| Java | 21 LTS | The installed Temurin JDK and the matching container runtime let development and deployment target the same Java release. |
| Build | Maven 3.9.16, Wrapper 3.3.4 | The wrapper pins the installed Maven version and offers Windows and POSIX entry points. |
| Spring Boot | 4.2.1 | The stable 4.2 maintenance release supports Java 21 and manages the framework and data dependency versions. [Spring Boot requirements](https://docs.spring.io/spring-boot/system-requirements.html) |
| Database and persistence | PostgreSQL 17, PgJDBC 42.7.15, Flyway 12.11.0, Hibernate 7.4.18.Final | Flyway applies versioned PostgreSQL SQL. Boot manages the compatible JDBC and Hibernate dependencies. |
| Operational data | Redis 7.4, Spring Data 2026.1.1 BOM, Lettuce 7.8.0.RELEASE | The Redis starter provides the connection and templates that later phases can use for GEO and Streams. |
| Documentation | springdoc-openapi 3.3.0 | The Spring MVC UI starter supports the Spring Boot 4.2 line. [springdoc compatibility matrix](https://springdoc.org/faq.html#what-is-the-compatibility-matrix-of-springdoc-openapi-with-spring-boot) |
| Integration | Failsafe and Testcontainers 2.0.5 | Maven's verify lifecycle starts disposable, real PostgreSQL and Redis instances and runs the HTTP and infrastructure checks. |

## Project files

| Path | Purpose |
| --- | --- |
| `pom.xml` | Boot parent and starters, Java 21 target, executable JAR packaging, and Failsafe integration test binding |
| `mvnw`, `mvnw.cmd`, `.mvn/wrapper/maven-wrapper.properties` | Generated Maven Wrapper scripts and distribution pin |
| `src/main/java/com/tomato/live/TomatoLiveApplication.java` | Application entry point, root package, and OpenAPI metadata |
| `src/main/resources/application.yml` | Runtime configuration and defaults for persistence, Redis, probes, and Swagger UI |
| `src/main/resources/db/migration/V1__initialize_tomato_schema.sql` | Initial versioned migration and schema comment |
| `src/test/java/com/tomato/live/InfrastructureIT.java` | Integration tests using real infrastructure and a random HTTP port |
| `compose.yaml`, `.env.example` | Local app, PostgreSQL, Redis, database volume, and sample environment |
| `Dockerfile`, `.dockerignore` | Java 21 multi-stage image and a restricted build context |
| `.gitignore`, `.gitattributes` | Ignores for local secrets and generated files, plus wrapper line-ending rules |
| `README.md`, `docs/phase-1-report.md` | Reproduction steps, configuration reference, and verification record |

## Architecture and startup

The root package `com.tomato.live` is the component scan boundary. Future domain modules can live in subpackages as they gain real code. The application uses Spring MVC with a single deployment artifact. Future background workers can execute independently within that application using the Redis connection. PostgreSQL remains the authority for durable orders, payments, assignments, and rider capacity.

At startup, Boot configures its JDBC connection pool and runs Flyway before constructing the JPA entity manager factory. Flyway creates the configured `tomato` schema when needed, runs the first migration, and records it in `tomato.flyway_schema_history`. The migration comments the schema so its effect can be checked in PostgreSQL without introducing domain tables. Hibernate uses the same default schema and `ddl-auto=validate`. Open Session in View and generic SQL initialization are disabled.

Compose keeps both dependency ports internal to the project network. The app reaches them over service DNS names. Its HTTP port is published on host loopback. PostgreSQL data persists in a named volume. The image runs the JAR as UID 10001 and the app uses graceful shutdown. Local development credentials come from Compose's environment. A host JVM or an ECS task supplies the same Spring Boot connection properties through environment variables.

For local startup, copy `.env.example` to `.env`, run `docker compose up --build --detach --wait`, and check `/actuator/health/readiness` once the app starts. For a JAR build, run `.\mvnw.cmd -B -ntp package` on Windows or `sh ./mvnw -B -ntp package` on POSIX. [Setup and environment reference](../README.md)

## Verification

Verification ran on 21 December 2026. The first image build succeeded, then Docker Desktop restarted while Compose and Testcontainers were launching containers. The engine reported 29.10.2 after the restart. The interrupted checks were rerun.

| Acceptance criterion | Observed result |
| --- | --- |
| Build | Maven Wrapper `verify` finished with `BUILD SUCCESS` and generated `target/tomato-live-0.1.0-SNAPSHOT.jar`. The Dockerfile also built the JAR in Linux using Java 21. |
| Startup | Compose started the app on port 8080 with Temurin 21.0.13.1. The app ran as UID and GID 10001. |
| PostgreSQL and Flyway | Connected to PostgreSQL 17.12. Flyway applied V1 to a fresh schema. A direct SQL query returned `1\|V1__initialize_tomato_schema.sql\|t`. After an app restart, Flyway reported the schema up to date and the successful V1 row count was still one. |
| Hibernate | The app initialized its entity manager factory after Flyway. The test suite checked `validate` and the default schema and executed `SELECT current_database()` through JPA. |
| Redis | Redis 7.4.12 returned `PONG`. The suite wrote and read a TTL-bound key through `StringRedisTemplate`. |
| Health | Aggregate health, liveness, and readiness all returned HTTP 200 with `UP` in the suite. Stopping Compose Redis made readiness return HTTP 503 while liveness stayed at HTTP 200. Readiness returned to HTTP 200 after Redis restarted. |
| OpenAPI | `/docs` returned HTTP 302 to `/swagger-ui/index.html`, which returned HTTP 200. `/v3/api-docs` served OpenAPI 3.1.0 with title `Tomato Live API`. |
| Automated tests | Failsafe reported 5 tests, 0 failures, 0 errors, and 0 skipped. [Failsafe text report](../target/failsafe-reports/com.tomato.live.InfrastructureIT.txt) |
| Local reproduction | Compose accepted the checked-in configuration and started the three services using the sample environment file. The final `up --wait` returned with all three services healthy, and the first readiness and Swagger UI requests immediately returned HTTP 200. |
| Secret handling | The source contains local example values only. A disposable Git check confirmed that `.env`, `.env.production`, local application overrides, and `target/` are ignored, with `.env.example` eligible to track. |

Main verification commands on this host:

```powershell
$env:JAVA_HOME = 'C:\Users\Oggy\.jdks\temurin-21.0.12.1'
$env:DOCKER_HOST = 'npipe:////./pipe/dockerDesktopLinuxEngine'
.\mvnw.cmd -B -ntp verify

$composeArgs = @('--context','desktop-linux','compose','--project-name','tomato-phase1','--env-file','.env.example')
docker @composeArgs config --quiet
docker @composeArgs up --build --detach --wait --wait-timeout 90
docker @composeArgs exec -T postgres psql -X -U tomato -d tomato -Atc "SELECT version, script, success FROM tomato.flyway_schema_history WHERE version = '1'"
docker @composeArgs exec -T redis redis-cli ping
curl.exe -fsS http://127.0.0.1:8080/actuator/health/readiness
curl.exe -fLsS -o NUL -w '%{http_code}' http://127.0.0.1:8080/docs
Invoke-RestMethod http://127.0.0.1:8080/v3/api-docs
```

The outage and restart checks used `docker @composeArgs stop redis`, `docker @composeArgs start redis`, and `docker @composeArgs restart app`. After verification, `docker @composeArgs down --volumes` removed the isolated test stack and its database volume. The built image and Maven reports remain available for inspection.

## Walkthrough

1. Start with `compose.yaml`. Explain how the app resolves PostgreSQL and Redis by service name, and why a database volume matters.
2. Show `application.yml`, the V1 migration, and the successful row in `tomato.flyway_schema_history`. Explain why schema changes go into Flyway, and how Hibernate can catch drift once entity mappings exist.
3. Open `/docs` and `/v3/api-docs`. Swagger UI already has its required entry point. The OpenAPI business paths will populate when controllers arrive.
4. Compare the three health endpoints. The readiness group depends on both stores. The liveness group tracks application state so an external service outage can take a task out of rotation without triggering a restart on that signal. Health output omits implementation details. [Actuator health groups](https://docs.spring.io/spring-boot/reference/actuator/endpoints.html)
5. Show `InfrastructureIT`. The test class runs the actual Boot application, applies migrations to an isolated database, and uses a real Redis connection.

## Limits and deployment prerequisites

Phase 1 provides the development and packaging foundation. The PostgreSQL 17 and Redis 7.4 image tags allow patch updates. Pin image digests for any release that needs an identical rebuild. There are no domain entities yet, so Hibernate verification covers configuration and a real database query. Redis connectivity was exercised through the Spring Data client. GEO indexing, Streams consumption, and any durability or replay strategy for dispatch are later work.

The AWS path requires a registry, network and IAM configuration, private PostgreSQL and Redis-compatible services, TLS trust, deployment secrets, and an HTTPS listener. Confirm the database schema owner and whether its migration permissions belong in the app startup role or a dedicated deployment step before rollout. Managed services, a public endpoint, and production scaling remain unverified. No AWS resources were provisioned. The project root has no Git repository and no project commit or push was made. Phase 2 awaits review.
