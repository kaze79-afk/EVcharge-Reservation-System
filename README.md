# EVCharge

EVCharge is a Spring Boot backend for reserving EV charging slots. Drivers can find a charger with a continuous run of available half-hour slots, hold those slots at the quoted price, and pay through a local mock gateway. Station owners can manage chargers and hours, preview the impact of closures, and track payments and refunds.

[Quick start](#quick-start) · [Run the API](#run-the-api) · [API overview](#api-overview) · [Architecture](#architecture) · [Testing](#testing)

**Stack:** Java 25 · Spring Boot 4.2 · PostgreSQL · Flyway · Maven Wrapper · Testcontainers

## Quick start

Install JDK 25 and start Docker Desktop with Linux containers. Point `JAVA_HOME` at your JDK, then run from the repository root.

```powershell
.\mvnw.cmd -B -ntp clean verify
```

The wrapper supplies Maven. Testcontainers starts disposable PostgreSQL databases on random ports. First use downloads Maven dependencies and the container image. The suite exercises HTTP requests, committed database state, and the mock provider ledger.

To see a complete booking and refund without manually creating accounts, run this journey on its own.

```powershell
.\mvnw.cmd -B -ntp '-Dtest=JourneyTests#partialOutageLostAcknowledgementAndTwoRestarts' test
```

The test registers and verifies an owner and two drivers, activates a charger, and books three half-hour slots for ₹150. An outage cancels the middle slot. After a lost acknowledgement and two restarts, the system records one ₹50 refund. The driver cancels the remaining slots and receives ₹100 more. The test checks both ledgers and the owner’s final net balance of zero. [JourneyTests.java](src/test/java/evcharging/EV_CHARGING/JourneyTests.java)

## Run the API

### Start a local database

The following PowerShell commands start a disposable PostgreSQL container with a generated password and a random loopback port. Keep the same shell for starting the app.

```powershell
$image = 'postgres@sha256:4ea94de574c17f0372722806c949757050fbb1cd7648410fe45d6bba275cc00e'
$env:POSTGRES_PASSWORD = [guid]::NewGuid().ToString('N')
$db = docker run -d --rm -p 127.0.0.1::5432 -e POSTGRES_PASSWORD -e POSTGRES_DB=evcharge $image
if ($LASTEXITCODE -ne 0) { throw 'Could not start PostgreSQL' }

$binding = docker port $db 5432/tcp
$port = $binding.Split(':')[-1]
$env:SPRING_DATASOURCE_URL = "jdbc:postgresql://127.0.0.1:$port/evcharge"
$env:SPRING_DATASOURCE_USERNAME = 'postgres'
$env:SPRING_DATASOURCE_PASSWORD = $env:POSTGRES_PASSWORD
$env:SPRING_PROFILES_ACTIVE = 'local'
$env:SERVER_ADDRESS = '127.0.0.1'
```

Use `docker exec $db pg_isready -h 127.0.0.1 -U postgres -d evcharge` to check that PostgreSQL is accepting connections. You can also supply the same datasource variables for an existing dedicated, empty PostgreSQL database.

### Build and start

```powershell
.\mvnw.cmd -B -ntp -DskipTests package
if ($LASTEXITCODE -ne 0) { throw 'Build failed' }
& "$env:JAVA_HOME\bin\java.exe" -jar target/EV-CHARGING-0.0.1-SNAPSHOT.jar
```

In a second shell, confirm the server responds. A fresh database returns an empty `matches` list until a station and charger are active.

```powershell
Invoke-RestMethod 'http://127.0.0.1:8080/api/stations'
```

The `local` profile enables the file mailbox and mock payments. It generates temporary signing keys when none are configured. Set separate private Base64 values encoding at least 32 random bytes in `EVCHARGE_JWT_KEY` and `EVCHARGE_MOCK_KEY` if you need to reuse keys across restarts. The default profile requires a JWT key. Purchase routes are enabled in the `local` and `test` profiles.

When finished, stop the app with Ctrl+C, then run `docker stop $db` in the first shell to remove the disposable database container.

## API overview

| Who | Operations | Routes |
| --- | --- | --- |
| Visitor | Search stations and inspect a charger’s availability | `GET /api/stations`, `GET /api/stations/{station}/chargers/{charger}/intervals` |
| Account holder | Register, verify, sign in, refresh, and sign out | `/api/auth/*`, `GET /api/me` |
| Driver | Hold a consecutive group and withdraw an unpaid checkout | `POST /api/checkouts`, `GET /api/checkouts/{reservation}`, `POST /api/checkouts/{reservation}/withdraw` |
| Driver | Pay, view order history, and cancel remaining eligible slots | `POST /api/checkouts/{reservation}/pay`, `GET /api/orders`, `GET /api/orders/{order}`, `POST /api/orders/{order}/cancel-remaining` |
| Station owner | Configure stations and chargers, activate them, and manage hours | `/api/owner/stations` and its charger and activation routes |
| Station owner | Preview and apply service changes, lift restrictions, and report receipts | `/api/owner/stations/{station}/changes/preview`, `/changes`, `/restrictions/{restriction}/lift`, `GET /api/owner/stations/{station}/report` |

Start account registration with `GET /api/auth/csrf`. Send the returned token in `X-XSRF-TOKEN` with the accompanying cookie on auth POST requests. Register at `/api/auth/register/owner` or `/api/auth/register/driver` with `email`, `password`, and `displayName`. The local mailbox writes the proof to `.dev-mail/`. Submit it as `token` to `/api/auth/verify`, then log in at `/api/auth/login`. Browser clients need transport that supports the Secure cookies. [Executable HTTP setup](src/test/java/evcharging/EV_CHARGING/FlowFixture.java)

- Send `Authorization: Bearer <access-token>` on protected requests. For mutations that require `Idempotency-Key`, generate a UUID and keep it with the same request on retry.
- Send `Content-Type: application/json` for JSON bodies. Pay and cancel-remaining take an empty body. Unsupported body formats return `415 UNSUPPORTED_MEDIA_TYPE`; API errors include a correlation ID for troubleshooting.
- Search for a continuous range with `GET /api/stations?mode=FULL&from=<YYYY-MM-DD>T12:00&durationMinutes=90`. Use an available date from the seven-day public window. Calendar times use Asia/Kolkata.
- To create a hold, send `chargerId`, the exact `intervalIds`, and `acceptedChargerVersion` to `POST /api/checkouts`. Preserve IDs returned as strings and read reservation fees as integer INR paise. The station bills electricity separately.

## Architecture

```mermaid
flowchart LR
    Client["HTTP client"] --> API["Spring MVC and Security"]
    API --> Services["Application services"]
    Services --> Booking[("PostgreSQL ev_mvp")]
    Services --> Gateway["Local mock gateway"]
    Gateway --> Ledger[("PostgreSQL ev_mock")]
    Gateway --> Evidence["Payment and refund evidence"]
    Evidence --> Booking
    Workers["Recovery workers"] --> Booking
    Workers --> Gateway
```

- **Slot claims.** A checkout holds consecutive intervals on one charger as a group. PostgreSQL coordinates competing requests, enforces one live claim per interval, and preserves the accepted prices on the reservation.
- **Payment deadline.** A hold starts with five minutes. First Pay may extend it to two minutes after Pay if that is later than the original deadline, capped at service start. Retries preserve the stored deadline. If matching payment is first confirmed at or after expiry, the system records the payment and owes a full refund. A replacement booking keeps its slots.
- **Recovery.** The mock commits money movements independently. A transactional outbox records refund work with the cancellation. Workers look up stable references before dispatch and reclaim expired leases so a lost acknowledgement can be resolved without sending money twice.
- **Data ownership.** Flyway applies application migrations to `ev_mvp` and records their history in `public`. The mock keeps its own history in `ev_mock`. Hibernate validates mapped objects. The reference SQL is a test fixture. [Application migrations](src/main/resources/db/migration)

## Testing

| Check | What it exercises |
| --- | --- |
| `./mvnw verify` or `mvnw.cmd verify` | 193 tests covering migrations, authentication, holds, owner changes, payment evidence, refunds, and reporting |
| `-Dtest=JourneyTests test` | Normal purchase, partial outage, late success, and recovery through the running API |
| `-Dtest=WorkloadIT test` | Optional local workload with 1,000 additional charger calendars, searches, competing holds, and a station closure |

Pass the last two commands as arguments to the Maven wrapper. Surefire writes test reports to `target/surefire-reports/`. The optional workload writes measurements to `target/workload.txt`.

For local fault testing, pass `--evcharge.mock.mode=LOSE_REPLY`, `DECLINE`, or `UNAVAILABLE` on startup. Use `CAPTURE` for the normal mock flow. Payment lookup runs every ten seconds and refund work every five seconds by default. Operators can inspect pending work with the read-only SQL query. [job-status.sql](docs/engineering/job-status.sql)

This repository delivers the backend and a local mock payment flow. The browser UI, live payment and email providers, deployment, and physical charging verification are outside its scope.
