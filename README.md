# EVCharge

EV charging reservations built with Java 25, Spring Boot 4.2.0 and PostgreSQL. A modular monolith with MVC controllers, application services and database commands for concurrent inventory changes.

## Build and test

Install JDK 25 and start Docker Desktop with Linux containers. Set JAVA_HOME to your JDK installation. From the repository root run the Maven wrapper.

```powershell
.\mvnw.cmd -B -ntp clean verify
```

The wrapper supplies Maven 3.10.2. Tests create disposable PostgreSQL containers with generated credentials and random ports. No existing development database or local configuration is required. First use needs access to Maven and the container registry. The baseline suite has 193 tests. Inspect target/surefire-reports for actual outcomes. UpgradeTests deliberately tests a refused database connection.

## Demonstration

```powershell
.\mvnw.cmd -B -ntp '-Dtest=JourneyTests#partialOutageLostAcknowledgementAndTwoRestarts' test
.\mvnw.cmd -B -ntp '-Dtest=WorkloadIT' test
```

The first command registers and verifies an owner and two drivers through HTTP, creates and activates a charger, searches a complete 90-minute range, holds three intervals and pays INR 150. An outage cancels the middle interval. Recovery after a lost acknowledgement and two restarts returns INR 50. Cancelling the remaining items returns INR 100 more. The test checks both ledgers and the owner's zero final net balance. Fixtures supply disposable data and invoke workers explicitly.

The second command separately measures 1000 additional charger calendars, searches, competing holds and a station closure. Results go to target/workload.txt. These are local measurements without a throughput guarantee.

## Local server

Use an empty, dedicated PostgreSQL database. Set SPRING_DATASOURCE_URL, SPRING_DATASOURCE_USERNAME and SPRING_DATASOURCE_PASSWORD in your shell. Select SPRING_PROFILES_ACTIVE=local to enable the development mailbox and durable mock payment provider. Bind SERVER_ADDRESS=127.0.0.1 for local use.

```powershell
& "$env:JAVA_HOME\bin\java.exe" -jar target/EV-CHARGING-0.0.1-SNAPSHOT.jar
```

Flyway applies V1 and V2 with history in public and application objects in ev_mvp. The mock ledger uses ev_mock and commits independently. Hibernate validates mappings. Never apply the SQL test reference alongside the migrations or enable automatic baselining for an unknown database.

GET /api/stations searches public inventory. Authentication starts at GET /api/auth/csrf. Auth POSTs use the returned token in X-XSRF-TOKEN and the accompanying cookie. POST /api/auth/register/driver or /owner with email, password and displayName. Use the private .dev-mail proof at /api/auth/verify and sign in at /api/auth/login. Local email delivery stays on disk. Secure cookies require suitable transport for a browser.

JSON body routes require Content-Type application/json. Unsupported formats return HTTP 415 with code UNSUPPORTED_MEDIA_TYPE and a correlation ID. Protected business routes use a bearer token. Mutations require an Idempotency-Key UUID. Keep the same key and request for transport retries. See [FlowFixture](src/test/java/evcharging/EV_CHARGING/FlowFixture.java) for executable signup, activation, search and checkout examples and [JourneyTests](src/test/java/evcharging/EV_CHARGING/JourneyTests.java) for purchase and cancellation.

EVCHARGE_JWT_KEY and EVCHARGE_MOCK_KEY accept separate Base64 values encoding at least 32 random bytes. Local/test can generate ephemeral keys when omitted. Configure stable private values for restart continuity. Default startup requires a JWT key and does not expose mock purchase routes. Keep all credentials out of Git.

## Recovery and boundaries

An initial hold lasts five minutes. First Pay can extend it once to two minutes after Pay, capped by service start. Retries never extend the deadline. A first protected success decision at or after expiry owes the full collection back, even if payment happened earlier. A replacement keeps the released inventory.

The transactional outbox records refund work with cancellation. Workers look up stable merchant references before dispatch, reclaim expired leases and retry unresolved outcomes. A lost acknowledgement cannot justify a new charge. Use [job-status.sql](docs/engineering/job-status.sql) read-only to inspect backlogs.

For fault demonstrations start with --evcharge.mock.mode=LOSE_REPLY, DECLINE or UNAVAILABLE. Restore CAPTURE for normal operation. Payment lookup runs every ten seconds and refund work every five seconds by default. The mock callback transport is in process. Manual review remains necessary for contradictory evidence and interrupted physical service.

The backend records reserved access and simulated reservation fees. Electricity is billed separately by the station. Browser UI, real payment and mail providers, deployment, physical charging verification and production capacity are outside this local MVP. No waitlist or automatic rebooking is implemented.
