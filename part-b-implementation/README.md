# Part B – Implementation

AI Agent for Clinic Operational Management. The engineering plan is in [PLAN.md](PLAN.md).

## Layout

| Path | What it is |
|---|---|
| `pom.xml` | Maven parent (Spring Boot 3.5, Java 21) |
| `clinic-app/` | The backend. Owns PostgreSQL. Domain, history, simulation engine, AI agent, tools + validation. Port 8080 |
| `frontend/` | React + Vite + TypeScript dashboard. Dev server on 5173; in the Docker image it is built in and served by `clinic-app` on 8080 |
| `docker-compose.yml` | PostgreSQL + the backend as one unit. `clinic-app/Dockerfile` builds the backend image |
| `.env.example` | Environment variables. Copy to `.env` |

## Prerequisites

- JDK 21
- Docker Desktop
- Node 20 or newer
- IntelliJ IDEA (Community is enough). See "Running from IntelliJ" below.

No Maven install is needed; `./mvnw` downloads it.

## Running from IntelliJ

One-time setup after cloning:

1. Open the **repository root** folder in IntelliJ (not `part-b-implementation`).
2. In the Project tree, right-click `part-b-implementation/pom.xml` and choose **Add as Maven Project**. IntelliJ imports the `clinic-app` module and downloads dependencies (a minute or two the first time).
3. If asked for a JDK, pick any Java 21 (File > Project Structure > SDK).

After that, the run configurations committed in `.run/` appear in the toolbar drop-down:

| Run configuration | What it starts | Logs |
|---|---|---|
| `clinic-app` | clinic-app on 8080 | Run tool window |
| `frontend (npm run dev)` | Vite dev server on 5173 | Run tool window |

Start the database first (`docker compose up -d postgres`; a plain `docker compose up` would also
start the backend in Docker on the same port 8080), then `clinic-app`.
Each one opens its own tab in the Run tool window at the bottom of IntelliJ; that tab is the
live log. The green bug icon runs the same configuration under the debugger.

No environment variables are needed locally: the defaults in each `application.yml` match
`docker-compose.yml`. To override something (for example `JWT_SECRET`), edit the run
configuration and add it under Environment variables.

## Run as one unit (Docker)

```bash
cd part-b-implementation
cp .env.example .env
docker compose up -d --build     # postgres + clinic-app
```

One image holds both the backend and the dashboard: the Dockerfile builds the React app with
Node, then packages it into `clinic-app`, which serves it at http://localhost:8080 next to the
API. Same origin, so no CORS. Render deploys the same image.

The first build takes a few minutes (npm and Maven downloads); later builds reuse the cached
dependencies. The backend waits for PostgreSQL to be healthy, applies Flyway migrations and
listens on http://localhost:8080. `docker compose logs -f clinic-app` follows its log.
After a code change, `docker compose up -d --build clinic-app` rebuilds and restarts just the
backend.

## Run locally for development

Use this when you want to debug or hot-restart the backend from the IDE.

```bash
cd part-b-implementation
cp .env.example .env

# 1. database only
docker compose up -d postgres

# 2. backend (a terminal, or the IntelliJ run configuration)
./mvnw -pl clinic-app spring-boot:run

# 3. frontend
cd frontend && npm install && npm run dev
```

| URL | What you get |
|---|---|
| http://localhost:5173 | Dashboard from the Vite dev server (hot reload while you edit it) |
| http://localhost:8080 | The same dashboard as built into the Docker image (`docker compose up`), and on Render |
| http://localhost:8080/actuator/health | clinic-app health, including PostgreSQL (staff bearer token required) |
| http://localhost:8080/swagger-ui.html | clinic-app API docs (staff bearer token required) |
| `localhost:5432` | PostgreSQL. Database, user and password `clinic`. Connect with any client (IntelliJ Database tool, `psql`, DBeaver) |

Stop everything with `docker compose down`. Add `-v` to also delete the database data.

## Run against Supabase (shared, $0)

The shared database is a Supabase **free** project (no payment method on the account, so it
cannot be billed). The app stays under the 500 MB cap by itself; see PLAN.md §3.6.

1. In Supabase: **Project Settings → Data API → disable it.** Only `clinic-app` should reach
   the tables; Supabase's automatic REST API would otherwise expose them through the public
   anon key.
2. **Connect → Session pooler** (port 5432; not the transaction pooler on 6543). Put the values in
   a separate `.env.supabase` file next to `.env` (git-ignored, like every `.env.*` except
   `.env.example`), so your local Docker setup in `.env` stays untouched:
   ```
   SPRING_PROFILES_ACTIVE=supabase
   CLINIC_DB_URL=jdbc:postgresql://<pooler-host>:5432/postgres?sslmode=require
   CLINIC_DB_USER=postgres.<project-ref>
   CLINIC_DB_PASSWORD=<database password>
   ```
   To run the backend in Docker against Supabase, also set
   `CLINIC_DB_URL_DOCKER` to the same URL (inside Docker, `CLINIC_DB_URL`'s `localhost` would
   point at the container itself, so Compose uses this separate variable).
3. Start the backend with those variables loaded. Flyway creates the schema and seed data on
   the first start:
   ```bash
   set -a; . ./.env.supabase; set +a
   ./mvnw -pl clinic-app spring-boot:run
   ```
   Expect each request to take about 0.5 s instead of 0.05 s locally: every query crosses the
   network to the Supabase region.

The `supabase` profile keeps snapshots 7 days and AI evidence 30 days, uses a small connection
pool, and the size guard trims at 300 MB and pauses history writes at 400 MB. Check the current
size at `/actuator/health` (`databaseSizeGuard.sizeMb`). A free project pauses after a week
without activity; resume it from the Supabase dashboard.

## Logging in

The app is for **clinic staff only** (managers, reception, doctors and nurses). There is no
sign-up and patients never get accounts. Each staff member logs in with an **email and a
password**. The email is only a login name: it is never verified and the app never sends mail.

Three development accounts are seeded, one per role:

| Email | Password | Role |
|---|---|---|
| `manager@clinic.local` | `manager123` | CLINIC_MANAGER |
| `reception@clinic.local` | `reception123` | RECEPTION |
| `staff@clinic.local` | `staff123` | MEDICAL_STAFF |

```bash
curl -s -X POST localhost:8080/api/auth/login \
  -H 'Content-Type: application/json' \
  -d '{"email":"manager@clinic.local","password":"manager123"}'
# → {"token":"...","expiresAt":"...","email":"manager@clinic.local","displayName":"Clinic Manager","role":"CLINIC_MANAGER"}

curl -s localhost:8080/api/clinic/state -H "Authorization: Bearer <token>"
```

In Swagger UI, call `POST /api/auth/login`, copy the token, click **Authorize** and paste it.
Every endpoint except login, health and the API docs requires a token; anonymous health calls
see only `UP`/`DOWN`.

### Staff accounts

The clinic manager manages accounts (other roles get 403):

| Call | What it does |
|---|---|
| `GET /api/users` | List accounts (never includes password hashes) |
| `POST /api/users` | Create: `{"email","displayName","password","role"}`; password at least 8 characters |
| `PATCH /api/users/{id}` | Change any of `displayName`, `role`, `active`, `password`; fields left out stay as they are |
| `POST /api/auth/password` | Any staff member changes their own password: `{"currentPassword","newPassword"}` |

Accounts are deactivated (`"active": false`), never deleted. A deactivated account is locked out
on its very next request, even with a token that has not expired, and a role change applies to the
next request too: every request re-reads the account. The manager cannot deactivate their own
account or remove their own manager role.

Before any shared deployment, give the seeded accounts real passwords or deactivate them.

## Simulation

The clinic is empty until a simulation runs. In the dashboard's **Simulation** tab the clinic
manager picks a scenario, a speed and a traffic level and clicks **Start simulation**; everyone
sees the simulated clock and the clinic filling up. Starting a run resets the clinic first.

The dashboard has an **Overview** tab (the whole clinic: totals, a card per department, patient
flow, alerts, medications), one tab per department (queue, waits, rooms, doctors, its flow, its
alerts and a live feed), **Medications** (stock shared by all departments), the **Simulation** tab
and, for the manager, **Staff**. While a run goes, the speed and traffic sliders are also on the
Overview.

| Call | Who | What it does |
|---|---|---|
| `POST /api/simulation/start` | manager | Optional body `{"scenario","seed","speed","trafficMultiplier","startClock","warmUp","minutesPerTick","maxTicks","autoTick"}` |
| `PUT /api/simulation/speed` | manager | `{"speed": 1–60}`: simulated minutes per real minute, from the next tick |
| `PUT /api/simulation/traffic` | manager | `{"multiplier": 1–6}`: change the running run's traffic from the next tick |
| `POST /api/simulation/mass-casualty` | manager | Start a mass-casualty event now, in any scenario |
| `POST /api/simulation/stop` | manager | Stop the running simulation |
| `POST /api/simulation/step?ticks=N` | manager | Run N ticks immediately (for runs started with `"autoTick": false`) |
| `GET /api/simulation/status` | any staff | Running or not, simulated day and clock, scenario, seed, traffic, any mass-casualty event going on |
| `GET /api/history/snapshots?lastMinutes=120` | any staff | Snapshot time series of the latest run |
| `GET /api/history/trends?minutes=15` | any staff | Per-department and per-medication change (the agent's trends) |
| `GET /api/clinic/activity?minutes=60` | any staff | Patient flow: arrivals, treatment starts, treated and walkouts per department, plus the latest events |

**Speed** is how fast the simulated clock runs: 1× is real time (a simulated minute takes a real
minute) and 60× is an hour per real minute (1, 2, 5, 10, 20, 30, 60). The clock starts at the real time of day
in Israel, so a regular day at 1× runs alongside the real one; `startClock` (`"08:00"`) starts it
elsewhere. Speed can be changed while the run goes. A run first plays the two simulated hours
before its start at once (`warmUp`, default on), so it opens on a clinic in mid-day rather than an
empty one. The warm-up is always a regular day; the scenario begins when the run becomes visible
(doctors go off, stock drops, War's first mass-casualty event comes 10–30 minutes later).

**Traffic** is a multiplier from 1× (a regular day) to 6×, set at start and changeable while the
run goes (it replaces the old fixed `RUSH` scenario). **Scenarios** shape the traffic and the
starting conditions:

| Scenario | What changes |
|---|---|
| `NORMAL` | A regular day at Rambam's rates |
| `WAR` | Adults −13.5 %, children −19.5 %, more urgent cases; opens with a mass-casualty event 10–30 minutes in, then 1–2 more a day |
| `COVID` | Adults −18.5 %, Orthopedics −30 %, children −45 %; one doctor per department in isolation, treatments 30 % longer |
| `STAFF_SHORTAGE` | One doctor per department off |
| `MEDICATION_SHORTAGE` | Stock starts just above threshold |
| `DISASTER` | Both shortages, starting at 4× traffic: every department collapses within the morning |

A **mass-casualty event** ramps up over 15 minutes, holds for 60–120 (90 when triggered by hand)
and eases off over 45; at its height Emergency gets 6×, Orthopedics 4×, General Medicine 2× and
Pediatrics 1.5× its regular arrivals, 60 % of them urgent. The traffic bar does not scale it.
A fixed `seed` reproduces a run exactly, War's mass-casualty times included.

**Doctors** treat one patient at a time, so a department treats at most as many patients at once
as it has doctors on duty; opening a closed room helps only when a doctor is free for it.

**Automatic alerts** (created by `SYSTEM`) are raised by the simulation itself, with or without
the agent, and close when the problem is over: a department Overloaded or Critical, a medication
below its threshold or out of stock, a mass-casualty event, a department where 20 % or more of the
last hour's arrivals walked out. One tick is one simulated minute. A simulated day takes 24 hours at 1× and
24 minutes at 60×; the run stops by itself at its end. See PLAN.md §3.7 for the model.

### Simulation data

| Value | Source |
|---|---|
| 1× = 373 arrivals a day: General Medicine 110, Pediatrics 81, Orthopedics 72, Emergency 110 | Rambam Health Care Campus 2022: 106,641 adult emergency patients, 29,550 pediatric emergency visits ([AFORAM](https://aforam.org/rambam-hcc-2022-in-numbers/)). The adult split across departments is ours; Rambam does not publish one |
| War: adults −13.5 %, children −19.5 %, levels 1–3 up, level 5 down | Gaza-border hospital, Oct 2023 – Nov 2024 ([BMC Emergency Medicine, 2026](https://link.springer.com/article/10.1186/s12873-026-01475-1)); Clalit, first month: general ED −12 %, pediatric −30 % ([Walla](https://healthy.walla.co.il/item/3827661)) |
| COVID: −18.5 % overall, children −45 % | Sheba ED, March–October 2020 ([PMC8558758](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC8558758/)); Shaare Zedek pediatric ED, March–April 2020 ([PMC8117792](https://www.ncbi.nlm.nih.gov/pmc/articles/PMC8117792/)) |
| Mass-casualty size and timing, COVID isolation and longer treatments, the wartime and COVID urgency mix | Assumptions, not measured |

No source has a daily open dataset of Israeli emergency-department visits; the Ministry of Health
and the State Comptroller publish yearly reports. In wartime total visits went down, not up; the
pressure comes from mass-casualty spikes and a heavier case mix, which is what `WAR` models.

On Render's free plan the service sleeps after 15 minutes without visits, which also pauses a
running simulation; keep the dashboard open while a run is going.

## Agent tools (MCP)

The AI agent never touches the database. It acts only through six tools that clinic-app
exposes as an **MCP server** at `POST /mcp` (Streamable HTTP). Every call is validated against the
live state, executed in one transaction if allowed, and logged with its reason in `ai_actions`.

| MCP tool | What it does | Refused when |
|---|---|---|
| `get_clinic_state` | Departments, rooms, doctors, walkouts in the last 15 min, stock, alerts | never |
| `open_room` | Opens one inactive room | department NORMAL, or no inactive room |
| `create_alert` | Raises an alert for staff; closes itself when the department is NORMAL again | unknown department, short message, same type already open |
| `escalate_department_status` | Raises a status for 1–120 simulated minutes | not upward, or more than one level at a time |
| `request_medication_restock` | Orders stock, delivered 30 simulated minutes later | stock not below threshold, bad quantity, order already on its way |
| `write_summary` | Saves the run's operational summary | shorter than 20 characters |

Every action also needs a `reason` (10+ characters) and a running simulation.

**Access:** `/mcp` and `/api/agent/service/**` accept only `Authorization: Bearer $AGENT_SERVICE_TOKEN`.
Staff logins don't open them, and with no token configured they stay closed. Set the same random
token in clinic-app and in the agent service (`openssl rand -base64 48`).

**Agent runs:** the agent service opens a run with `POST /api/agent/service/runs {"skill", "trigger"}`
and closes it with `POST /api/agent/service/runs/{id}/finish` (model, tokens, cost); tool calls in
between are logged under it. Staff read the decisions at `GET /api/agent/runs`.

To try the tools by hand, point any MCP client at `http://localhost:8080/mcp` with the header
`Authorization: Bearer <token>`.

## Emergency-department workflow (synthetic)

A separate, selectable ED simulation sits next to the clinic demo: the **ED workflow** tab and
`/api/ed/**`. It covers synthetic patients through registration, triage, vitals, first clinician, optional
lab and imaging, and discharge or inpatient transfer, with a per-patient journey, a live flow view and paired
policy comparisons. Eight more MCP tools come with it. Live: `get_ed_state`, `open_ed_station` and `suggest_ed_action`. History (read-only):
`list_ed_runs`, `get_ed_run_metrics`, `get_ed_patient_journey` and `get_ed_comparison`. Conclusions: `write_ed_finding`.
The data is synthetic only. See [docs/ed-workflow.md](docs/ed-workflow.md) for the design, how to run it, the
measured results, traceability, assumptions and open questions, and
[docs/requirements-refinement-draft.md](docs/requirements-refinement-draft.md) for the project-book draft.

## Tests

```bash
./mvnw verify
```

Tests start a real PostgreSQL container through Testcontainers, so Docker
must be running. CI (`.github/workflows/ci.yml`) runs the same command on every pull
request, plus the frontend build. No API keys are needed for tests.

## Phase status

| Phase | Status |
|---|---|
| 0 Skeleton | done – backend boots, Flyway V1 applied, CI green |
| 1 Core domain | done – JPA entities for all tables, seed clinic (V2), read API, JWT login with roles |
| Single backend | done – Elasticsearch and `history-service` removed; history tables in PostgreSQL (V3) |
| Docker image | done – `clinic-app/Dockerfile`; `docker compose up` runs PostgreSQL + backend together |
| Walkouts + retention | done – patient patience and walkouts (V4, `WalkoutService`), daily history retention job and `POST /api/history/retention/run` |
| Staff accounts | done – email + password login (V5), manager-only account management, deactivation and role changes apply immediately |
| 2 Simulation engine | done – tick-based simulated clock, arrivals, treatment, walkouts, status rules, medication use, snapshots, scenarios, start/stop/step API, history snapshots and trends, dashboard controls |
| 3 Tools + validation | done – six validated tools (V7) exposed as an MCP server at `/mcp`, service-token access, every call logged under an agent run |
| Storage budget | done – `supabase` profile and `DatabaseSizeGuard` keep the database under Supabase Free's 500 MB |
| ED workflow | done – synthetic ED simulation (V9), patient journeys, flow view, paired comparisons, 3 ED agent tools |
| 4 AI agent | |
| 5 Dashboard | in progress – login, live clinic view, staff accounts and simulation controls done; AI recommendations and history, summary view to come |
| 6 Evaluation harness | |
| 7 Hardening | |
| 8 Optional extractions | |
