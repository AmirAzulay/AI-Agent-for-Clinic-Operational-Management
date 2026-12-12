# Emergency-department workflow (synthetic simulation)

This is a separate, selectable ED workflow next to the existing clinic demo. It is an **academic simulator
with synthetic data only**. It is not a clinical system and makes no claim about any real emergency department.
Every patient, priority level, route, duration, capacity, schedule and target comes from a generator or
from `clinic-app/src/main/resources/ed/ed-workflow.yml`, version `ed-demo-1`.

The goal is to find and reduce avoidable waiting across a synthetic patient's journey, from arrival to
discharge or inpatient transfer. Priority, workflow gates and resource limits must not be compromised along the way.

## What was built

| Piece | Where |
|---|---|
| Configuration: stages, gates, parallel groups, roles, resources, availability, synthetic targets | `clinic-app/src/main/resources/ed/ed-workflow.yml`, `ed/EdConfig.java` (validated on load) |
| Synthetic inputs from a seed: arrivals, levels, routes, durations, patience | `ed/EdInputs.java` (separate random streams; the policy never draws randomness) |
| Deterministic discrete-event simulator in simulated minutes | `ed/EdSimulator.java` |
| Backend checks for operational actions | `ed/EdActionValidator.java` |
| Metrics: counts and denominators, median, p90 | `ed/EdMetrics.java` |
| Journey, flow and resource views | `ed/EdViews.java` |
| Paired policy comparison | `ed/EdComparison.java`, `ed/EdComparisonService.java` |
| Live runs, persistence, HTTP API (`/api/ed/**`) | `ed/EdService.java`, `ed/EdController.java` |
| Tables: `ed_runs`, `ed_patients`, `ed_stage_records`, `ed_events`, `ed_comparisons` | `db/migration/V9__ed_workflow.sql` |
| Agent tools (MCP): live `get_ed_state`, `open_ed_station`, `suggest_ed_action`; history `list_ed_runs`, `get_ed_run_metrics`, `get_ed_patient_journey`, `get_ed_comparison`; conclusions `write_ed_finding` | `agent/EdToolService.java`, `agent/McpClinicTools.java`, `ed/EdFindings.java`, `db/migration/V10__ed_agent_findings.sql` |
| Mirrored day: run B plays run A's patients under another policy, side by side | `ed/EdService.java`, `ed/EdRunPair.java`, `db/migration/V12__ed_mirror_runs.sql` |
| AI agent loop on run B (Claude API, off unless enabled and paid for) | `agent/EdAgentLoop.java`, `agent/AnthropicEdAgentBrain.java`, `agent/EdAgentBrain.java`, `ed/EdAgentHook.java`, `db/migration/V13__ed_agent_calls.sql` |
| Dashboard tab "ED workflow": Live flow (one run, or A and B side by side), Patient journey, Run summary, Two runs side by side, Policy comparison | `frontend/src/EdView.tsx`, `frontend/src/edApi.ts` |
| Tests | `ed/EdSimulatorTest.java` (13, pure), `ed/EdApiTest.java` (11, PostgreSQL + HTTP), `agent/EdAgentLoopTest.java` (2, fake model) |

The stack, database, migrations tool, auth, roles and UI patterns are the existing ones. No framework,
database provider, hosting service or infrastructure was added. The one new library is the official
Anthropic Java SDK (`com.anthropic:anthropic-java`), used only by the AI agent loop below. Journeys live in PostgreSQL tables rather
than a search index, because the brief rules out new infrastructure.

### The modelled workflow

```
arrival → REGISTRATION → TRIAGE → VITALS → FIRST_ASSESSMENT ─┬─ (no diagnostics) ─────────────────────────────┬→ DISCHARGE
                                                             └─ DIAGNOSTICS group:                           │   or
                                                                 branch 1: LAB_DRAW → LAB_RESULT (delay)     ├→ BED_WAIT (delay) → TRANSFER_TO_WARD
                                                                 branch 2: TRANSFER_TO_IMAGING → IMAGING     │
                                                                           → IMAGING_REPORT (delay)          │
                                                             → REASSESSMENT ─────────────────────────────────┘
```

* Two pathway families: `NO_DIAGNOSTICS` and `WITH_DIAGNOSTICS`. The route is fixed in the inputs but
  **revealed only after the first clinician assessment**, so before that the UI shows the next step as uncertain.
* Each stage has gates (`after`) and a required role and/or station type. A patient is in one service at
  a time. Staff and station are allocated all-or-nothing.
* Priority is strict by the synthetic level 1–5, then by queue time and arrival order. The simulator
  **never assigns or changes a level, orders a test, decides a route or skips a gate**: all of those are inputs.
* Parallel work is allowed only inside a group marked `parallelAllowed` and only under the `PARALLEL`
  policy. Under `SEQUENTIAL` the branches run in order, and the run records a `POLICY_NOTE` when it serialises a group.
* Limited resources: 1 clerk, 3 nurses (2 triage-qualified), 2 physicians, 2 radiographers, 1 porter,
  3 exam bays, 1 X-ray room, plus 1 standby X-ray room that is closed until opened.
* Availability changes: one nurse goes off 12:00–12:30, and the second radiographer ends their shift at 16:00.
  Going off waits until the patient in hand is finished.
* When capacity drops and no eligible alternative exists, the queue is **left intact** and an
  `EXCEPTION` event is raised. It is cleared when the stage can run again.
* Walkouts: levels 3–5 have a synthetic patience window and leave if no clinician has seen them by then.
  They are a separate outcome and are **never counted as completed**.

### What is recorded

For each run: run id, seed, traffic, policy, config version and hash, and simulated start.
For each synthetic patient: id (`ED-0001`…), level, pathway, arrival, triage start, first clinician,
departure and outcome (`DISCHARGED`, `ADMITTED`, `WALKED_OUT`, `IN_PROGRESS`).
For each stage: status, gates, ready, start and end in simulated time, staff, station and the delay reason
captured when it had to wait.
Events: arrivals, route decisions, departures, walkouts, availability, exceptions, suggestions, and
executed and rejected actions with their reason and actor.

### Operational actions and the agent

| Action | Who | Backend checks (in order) |
|---|---|---|
| Open a standby station | manager (`POST /api/ed/actions/open-station`), agent (`open_ed_station`), advisor in AUTO | run going · station exists · is standby · not already open · some stage uses its type · **an eligible, available staff member is free to work it** ("adds no capacity" otherwise) · queue at or above the synthetic trigger |
| Mark staff/station available/unavailable | manager only | run going · resource exists · state actually changes |
| Route a patient: which **ready** station of an any-order group comes first (lasts 30 simulated minutes) | manager (`POST /api/ed/actions/route`), agent (`route_ed_patient`) | reason given · run going · patient exists and is still in the ED · the station is already on the patient's route (adding one would be a clinical decision) · it is a station, not a waiting period · it belongs to a group the workflow marks as any-order and the policy runs it in any order · it is ready (gates met) · another station of the group is ready too |
| Suggest something for staff | agent (`suggest_ed_action`) | run going · text length |
| Write a finding (a conclusion about one run or comparison; changes no simulation) | agent (`write_ed_finding`) | exactly one target · the run or comparison exists · 20–4000 characters |

The agent reads with tools, never from the database directly:
- `get_ed_state` reads the live run from the backend's memory, the same source the dashboard uses.
- `list_ed_runs`, `get_ed_run_metrics`, `get_ed_patient_journey` and `get_ed_comparison` read stored runs and comparisons. Comparison runs are replayed from their seed.

Every read is logged as `ED_READ_HISTORY` in `ai_actions`. Findings are stored in `ed_findings` and shown to staff under the run's metrics and under the comparison.

A rejected action changes nothing. It is logged as `ACTION_REJECTED` plus `REVIEW_REQUESTED`, so it
becomes an auditable request for staff review. Every agent call is also written to `ai_actions` with its
explanation and outcome, as in Part A §4.3.4.

#### Order within an any-order group: the three diagnostics policies

The lab branch (sample → result) and the imaging branch (transfer → X-ray → report) must both finish
before reassessment, in any order. The steps inside each branch stay in order, and the reassessment
gate always waits for both.

| Policy | What a free patient does |
|---|---|
| Sequential | finishes the lab branch, then starts imaging |
| Parallel | waits in every ready branch at once and takes whichever station frees first; if several are free, the first in the route (lab) |
| Smart order | like Parallel, but if several stations are free it takes the one with the lowest score: the patient's own estimated group finish, plus the minutes it would push back someone already waiting for that station. Estimates use the configured mean durations, never the patient's own durations. It never leaves a free station unused to wait for a busy one |

Smart order never holds a patient for a busy station. A hand-worked case showed why: holding C (level 2)
for an X-ray that frees in 3 minutes saved C 7 minutes but cost E (level 3) 20, because the free nurse
sat idle. Only a routing request, from a manager or the agent, can hold a patient for one station, and
it lapses after 30 simulated minutes.

Each Smart order choice is logged as a `ROUTED` event (actor `SMART_ORDER`), with both estimates, in
the patient's journey.

The built-in advisor is deterministic (no LLM). Each congestion episode at X-ray produces either one
suggestion, or one record that opening is blocked and why. It is the "no AI" baseline: a fixed rule the
AI agent has to beat to be worth paying for.

### Mirrored day: "Today's process" (run A) vs "Smarter test order" (run B)

One start can play two runs of the same day. Run B gets the same seed, traffic and configuration as run A,
so it has **exactly the same synthetic patients** (same arrivals, levels, routes, durations and patience).
Both runs advance together, minute by minute, and both are stored when the day ends or is stopped.
`ed_runs.mirror_of` links B to A; deleting A deletes B.

| | Run A, "Today's process" | Run B, "Smarter test order" (+ "AI assistant" if it was on) |
|---|---|---|
| Default settings | Sequential diagnostics, advisor off | Smart order, advisor off |
| Manager and agent actions (open a station, route, suggest) | never: nobody intervenes | yes: every action goes to run B |
| Staff availability changes (scheduled, or a manager marking someone away) | yes | yes, the same change, so the two days stay comparable |
| AI agent | never | only if turned on (below) |

Any difference between A and B therefore comes from B's policy and from the actions taken in B.

The Live flow tab opens with a one-line verdict in plain words (for example "Mixed so far: 2 more patients
completed; but average wait per patient 8 min longer") and four numbers: patients completed, walked out,
average wait per patient, wait to see a doctor. Each shows A → B and "better" or "worse". More numbers
(time in the ED, staff hours on duty, busy share, staff hours per completed patient) are behind "More
numbers". Below it, a switch shows one day at a time or both side by side. Each day's panel shows, in
order: the main problem now in one sentence, only the stages where someone is waiting or being seen,
staff as compact chips (free / busy / off shift), the latest actions, and the five patients in the ED
longest; everything else is behind "Show all" or "details". "Two runs side by side" starts with the
same verdict, and the playing days are already chosen; the rest is folded:
- totals;
- patients completed by 12:00, 16:00, 20:00 and 24:00;
- staff and rooms used per role: hours on duty, hours busy with patients, busy share, hours each room was open;
- per stage and per patient differences;
- every action taken in each run.

Start one from the API with `mirrorDiagnostics` / `mirrorAdvisor` on `POST /api/ed/runs`.

**What happened to each patient.** Every patient gets one plain sentence, built in the backend
(`EdViews.story`) from their synthetic record only. It gives their case (synthetic priority level and route;
there is no diagnosis in this model), when they arrived, how long until a doctor saw them, their longest wait
and its cause in plain words (for example "both doctors were busy"), and how it ended. Example: "Priority 3
(urgent); needed lab tests and an X-ray. Arrived 12:13 and saw a doctor after 37 min. Longest wait: 170 min
for the X-ray (the only radiographer was busy). Still in the ED after 243 min; now: X-ray (waiting)." It is
shown as the "What happened" column of Run summary (and in its CSV), as the first line of Patient journey,
and as the hover text of the live list. A hand-calculated test checks the exact wording.

**Wording on screen.** The pages use plain words instead of engine terms: "day #10" for seed 10,
"normal / busy / very busy day" for traffic 1.0× / 1.4× / 1.8×, "tests one at a time / at the same time /
smarter test order" for the SEQUENTIAL / PARALLEL / SMART policies, "suggestions" for the rule-based
advisor, "today's way / new way" for baseline / candidate, "typical" and "slowest 10%" for median and p90.
Comparison test runs are grouped apart from the days you played in every run picker.

### The AI agent loop (Claude API; off unless you decide to pay for it)

An in-backend agent loop can act on run B while it plays. It uses the official Java SDK with
`claude-haiku-5-5` at low effort. The backend runs every tool call through the same checks as a
manager's action. The agent has three tools: `open_ed_station`, `route_ed_patient` and
`suggest_ed_action`. It cannot assign urgency, order or skip tests, or move a patient past a gate.

**When it wakes.** It wakes only when 3 or more patients wait for one station, or someone has waited 60+
minutes for a first clinician. Even then, at most once every 45 simulated minutes and 20 times a run. Each
wake sends a short text state (about a thousand tokens) and allows at most 4 model turns. The simulated
clock pauses while it decides, so its thinking time costs the day nothing. Each wake appears in run B's
timeline (`AGENT_WAKE`) with its trigger, what it did and what it cost. Its actions are in `ai_actions`, as
for any agent call.

**It runs only when all of these hold:**
1. The server is started with `ED_AGENT_LLM_ENABLED=true` (default `false`).
2. `ANTHROPIC_API_KEY` is set on the server.
3. A run is going, and a manager turns the agent on in run B's panel and confirms the cost dialog
   (`PUT /api/ed/agent` with `on: true, confirmCost: true`; other roles get 403).

It is **off again on every new run and after Restart**. It never runs in comparisons, replays or tests;
the tests use a scripted fake model.

**Spending caps.** Every wake is written to `ed_agent_calls` with its tokens and cost (Haiku 5.5:
$0.10 / $0.50 per million input / output tokens). The agent stops at **$0.05 per run** and
**$0.50 per day**, and the panel shows the spend live. Before each model turn the loop checks that one
more turn fits the budget, and stops early if it does not.

What to expect: a congested day with the agent on costs about 1–3 cents.

To test it fairly, play the same seeds twice: run B with Smart order alone, and run B with Smart order
plus the agent. Repeat on 3–5 seeds. The agent is worth paying for only if it beats the free rules.

## How to run

Use only a local database. `docker compose` starts a local PostgreSQL. Don't point `CLINIC_DB_*` at a shared instance for this.

```bash
cd part-b-implementation
docker compose up -d postgres                       # local PostgreSQL on 5432
./mvnw -pl clinic-app spring-boot:run               # backend on 8080, applies V1–V13 locally
cd frontend && npm install && npm run dev           # dashboard on http://localhost:5173
```

Log in as `manager@clinic.local` / `manager123` and open **ED workflow**:

1. **Live flow**: pick traffic, run A's policy and advisor, and speed. With *Mirror* on (the default)
   also pick run B's policy, then *Start runs A and B*. Step with *+30 min*
   or *+2 h*, or let the clock run. You see stage counts, waits, resource states and utilisation, the
   current bottleneck and why, and every suggestion, action, rejection and exception with its reason.
   *Apply* re-runs the backend checks.
2. **Patient journey**: choose a run and type a synthetic ID (e.g. `ED-0026`). The page shows total
   time in the ED, arrival→triage, arrival→first clinician, time waiting vs. being served vs. waiting for
   results or a bed, a timeline, a per-area table and every stage with queued, started and ended times,
   wait, duration, staff and station, and why it waited. Links look like `#ed-journey/<run>/<patient>`.
3. **Run comparison**: baseline vs. changed policy over N seeds and 1–3 traffic levels. Each run gets a
   header row (seed, traffic, policy, config hash). Its patients, stages and events are not stored. Opening
   one in Patient journey replays it from the seed, which gives exactly the numbers the report was computed
   from. A run whose config hash no longer matches the server's config is refused (409) rather than replayed
   wrongly.

### What is stored, and how much

| Run type | Stored | Size |
|---|---|---|
| Live run | header row at start; patients, stages and events written in one transaction when it stops or reaches 24:00 | about 0.2–0.3 MB per day (~70 patients) |
| Comparison | request + report (JSON) and one header row per run | a few KB per comparison |
| Agent calls | one `ai_actions` row per call, written immediately | small |
| AI agent wakes | one `ed_agent_calls` row per wake (tokens, cost, note) | small |
| Mirrored day | run B is a second live run, stored like run A | twice a live run |

During a live run, the patients, stages and events are held in the backend's memory. The dashboard and
the agent's `get_ed_state` read them from there. If the backend stops mid-run, that run is marked
`INTERRUPTED` and its details are lost.

Staff and reception can view everything but cannot start runs, act or compare. That is enforced in the backend (403).

Tests (Docker must be running for Testcontainers):

```bash
cd part-b-implementation
./mvnw -B -pl clinic-app test                                   # all 113 backend tests
./mvnw -B -pl clinic-app test -Dtest='EdSimulatorTest,EdApiTest,EdAgentLoopTest'   # the 26 ED tests (no Claude calls)
cd frontend && npm run build                                    # type-check + build
```

## Verification

| Requirement from the brief | Test |
|---|---|
| Clinic demo still works | full suite (87 pre-existing tests) passes; `EdApiTest.theClinicDemoKeepsWorkingWhileAnEdRunGoes` |
| Dependencies cannot be bypassed | `EdSimulatorTest.gatesQualificationsAndCapacityHoldInEveryRun`: no stage starts before its gates end, across 15 seeds at 1.6× |
| Capacity and qualification cannot be bypassed | same test: no double booking, only qualified staff, the standby room only after it was opened |
| Availability or credential changes do not allow unauthorised actions | `EdApiTest.theAgentsActionIsCheckedAgainstAvailabilityAndEveryAttemptIsLogged` (radiographer off → refused and logged); `EdApiTest.changedCredentialsNeverKeepTheRightToAct` (same token after role downgrade → 403, after deactivation → 401); `onlyTheManagerControlsEdRunsAndActions` |
| Queue left intact plus exception when no eligible alternative | `EdSimulatorTest.withNoEligibleAlternativeTheQueueStaysIntactAndAnExceptionIsRaised` |
| Walkouts not counted as completed | `EdSimulatorTest.walkoutsAreKeptApartFromCompletedVisits`; API test checks completed + walked out + in progress = arrived |
| Identical input replays identically | `EdSimulatorTest.identicalInputsReplayIdentically`; the API comparison returns an identical report when repeated |
| Hand-calculated fixture | `EdSimulatorTest.waitsAndCompletionTimesMatchAHandCalculation` (`src/test/resources/ed/ed-fixture.yml`) |
| End-to-end through the UI | run locally on 2026-12-12 in headless Chrome against a throwaway PostgreSQL: login → ED tab → start → step → flow; journey of `ED-0026`; comparison #1; clinic overview. No page errors. |

## Measured results (synthetic, executed 2026-12-12)

Config `ed-demo-1` (hash `4e6dbb04b9f5a686`), seeds 1–10, traffic 1.0× ("normal") and 1.4× ("congested").
The inputs were identical in both arms for every seed (checked per run). Times are simulated minutes.
Median/p90 are shown only when n ≥ 5 and n ≥ 20, respectively. "Paired" compares the same synthetic patient
under both policies, among patients who completed under both.

### Comparison A: sequential vs. parallel diagnostics (advisor off in both)

| | Normal: sequential | Normal: parallel | Congested: sequential | Congested: parallel |
|---|---|---|---|---|
| Arrivals (10 runs) | 608 | 608 | 834 | 834 |
| Completed (throughput) | 565 | 563 | 629 | 627 |
| Walkouts | 36 (5.9%) | **44 (7.2%)** | 165 (19.8%) | **178 (21.3%)** |
| Still in ED at horizon | 7 | 1 | 40 | 29 |
| LOS, all completed: median / p90 | 139 / 342 (n 565) | 129 / 286 (n 563) | 175 / 399 (n 629) | 150 / 374 (n 627) |
| LOS, with diagnostics | 255 / 382 (n 264) | 199.5 / 333 (n 268) | 288 / 474 (n 308) | 237 / 444 (n 320) |
| LOS, levels 4–5 | 66.5 / 215 (n 198) | 68 / 198 (n 193) | 108 / 227 (n 165) | 109 / 202 (n 153) |
| Arrival → first clinician, all | 27 / 71 (n 572) | 26 / 72 (n 564) | 35 / 104 (n 669) | 36 / 108 (n 656) |
| Arrival → first clinician, level 3 | 28 / 57 | 27.5 / 55 | 38 / 90 | **41.5 / 98** |
| Synthetic target LOS > 300 min | 87 / 570 | 40 / 563 | 171 / 655 | 123 / 644 |
| Synthetic target first clinician > 90 min | 69 / 600 | 70 / 599 | 253 / 818 | **273 / 818** |

Paired, with-diagnostics route: the median change in LOS was −54 min (normal; 257 better, 5 worse, n 262)
and −52.5 min (congested; 284 better, 20 worse, n 308).
Paired, levels 4–5: median change 0 in both (69 better / 70 worse; 62 / 65).

**Reading.** Parallel diagnostics shortens stays for patients who need lab and imaging. The effect is large,
and it holds when each patient is paired with themselves. It is not a free improvement, though.
Results come back sooner, so reassessments arrive earlier and compete with first assessments for the same
two physicians. Walkouts rose in both traffic levels. Under congestion, arrival→first clinician got worse
for level 3 (+3.5 min median) and more patients missed the synthetic 90-minute target.
Low-acuity stays did not improve.

### Comparison B: advisor off vs. advisor AUTO (sequential diagnostics in both)

| | Normal: off | Normal: AUTO | Congested: off | Congested: AUTO |
|---|---|---|---|---|
| Standby X-ray opened (runs) | 0 | 7 of 10 | 0 | 10 of 10 |
| Walkouts | 36 (5.9%) | **46 (7.6%)** | 165 (19.8%) | **184 (22.1%)** |
| LOS, all completed: median / p90 | 139 / 342 | **157.5** / 301 | 175 / 399 | **181.5** / 347 |
| LOS, with diagnostics | 255 / 382 | 234.5 / 361 | 288 / 474 | 263 / 387 |
| Arrival → first clinician > 90 min (synthetic) | 69 / 600 | 74 / 599 | 253 / 818 | **300 / 818** |

**Reading. This is mostly a null or negative result.** Opening the second X-ray room cuts X-ray waits
and the p90 of LOS. The physicians stay the binding constraint, though: faster imaging returns patients to
the physician queue sooner, which slows first assessments and raises walkouts. The overall LOS median rises,
partly because the completed population changes (paired median change 0). With this configuration the
X-ray trigger aims at the wrong bottleneck. The advisor should key on the physician queue, which no action
in the current tool set can relieve.

The full lists of subgroups that got worse are part of every stored comparison and are shown in the UI.
They include walkout and synthetic-target increases, not only medians.

### Comparison C: Parallel vs. Smart order (advisor off in both)

The settings were seeds 1–10 at traffic 1.0, 1.4 and 1.8, so 30 paired days. The result was identical, patient for patient:
0 improved, 0 worsened, 0 changed walkouts.

Smart order did decide. It made 446 choices among several free stations, and 445 of them were "lab
sample first". That is the same as Parallel's default, because in this synthetic workflow the lab result
(40–70 min) is the longest background wait. In this configuration the whole gain comes from running the
branches in parallel: per patient, a median of −12.5 to −13 min against Sequential, at every traffic
level.

Smart order would matter in a workflow whose branches are more balanced, or where the imaging branch
has the longer background wait. Examples are a CT with a long report, or a third branch such as a
consult. The rule and the routing tool are ready for that. Adding such a branch is a configuration
change, which also changes the configuration hash.

### Limitations

* Synthetic model: every arrival rate, duration, capacity and target is a demonstration value, not data
  from any hospital. The results say nothing about a real ED.
* Policies change who walks out, so the completed-visit populations of the two arms differ. The paired
  rows compare only patients who completed under both.
* Medians and p90s are descriptive. No significance test is applied, and 10 seeds is a small sample.
* Priority is strict by synthetic level, with no ageing, so low levels can wait long under congestion.
* Exam bays are held only during assessments. The return trip from imaging is folded into the X-ray time.
* One configuration only. The results depend on it and on the seeds listed.

## Traceability

Columns: Part A requirement · stakeholder intake · status · concrete change · verification · open assumption.

The stakeholder intake is taken from the brief we received, which relays a preliminary discussion with a
hospital stakeholder. No meeting notes are in this repository, so **every intake item below is unverified
and preliminary**. Items marked *engineering proposal* are ours, not the stakeholder's.

| Part A requirement | Intake from stakeholder (relayed, preliminary) | Status | Concrete change | Verification | Open assumption |
|---|---|---|---|---|---|
| §3 FR: simulate patient arrivals at predefined intervals | Arrivals vary across the day | Refined | Poisson arrivals with a 12-hour synthetic profile, scaled by traffic | `EdInputs`; comparison reports arrivals per run | Profile shape is invented |
| §3 FR: store urgency level, waiting time, treatment status | Measure each milestone separately: registration, triage, vitals, first clinician, diagnostics, disposition | Refined | Per-stage ready/start/end in `ed_stage_records`; milestones on `ed_patients` | Hand-calculated fixture; journey API | Stage list is a generic ED model, not a specific hospital's |
| §3 FR: assign each patient to a department by rules | Two pathway families, with and without diagnostics; no specialist EDs | Refined | `NO_DIAGNOSTICS` / `WITH_DIAGNOSTICS` routes in config, revealed after first assessment | Invariants test; journey shows "not decided yet" | Shares per level are synthetic |
| §3 FR: track queues and waiting time | Find avoidable waiting along the whole journey | Retained + extended | Flow view: waiting per stage, longest/average wait, bottleneck with reason; journey "why it waited" | `EdApiTest` flow assertions; UI demo | "Avoidable" is judged by the reviewer; the system only exposes the wait and its cause |
| §3 FR: department operational states | Show saturated or unavailable resources | Refined | Resource states FREE/BUSY/BUSY_THEN_OFF/OFF_SHIFT/CLOSED with utilisation | Flow view | — |
| — (new) | Walkouts are a separate outcome | New | `WALKED_OUT` outcome, never in completed or LOS | `walkoutsAreKeptApartFromCompletedVisits` | Patience windows are synthetic |
| — (new) | Limited staff and equipment, role eligibility, changing availability, a constrained diagnostic resource | New | Roles and qualifications, stations, schedule changes, standby X-ray | Invariants test; availability test | Staffing numbers are synthetic |
| — (new) | Parallel work only where allowed | New | `group` + `parallelAllowed` in config; `SEQUENTIAL`/`PARALLEL` policy | `parallelDiagnosticsOverlapOnlyWhereTheGroupAllowsIt` | Which steps may overlap in reality is an open question |
| §4.3.4 tool calling and backend validation | The agent must never assign urgency, order tests, make clinical decisions or bypass a gate | Retained, made stricter | ED tools are operational only: read state, open a standby station, suggest. All clinical inputs are fixed | Tool list test; `EdActionValidator`; invariants | — |
| §4.3.4 only validated requests are executed | On capacity change, use only eligible alternatives; otherwise keep the queue and raise an exception | Refined | "adds no capacity" check; `EXCEPTION` with queue intact | Availability and exception tests | — |
| §3 NFR: AI actions recorded; explanations for all actions; §8.4 explanation coverage | Every attempt, decision, explanation and outcome logged | Retained | `ai_actions` (agent) and `ed_events` (all actors) with reason, actor and outcome; rejected attempts become review requests | API test checks the exact event sequence and `ai_actions` rows | — |
| §3 NFR: restricted, authenticated access | Reuse existing auth and roles; no patient portal | Retained | Same JWT and roles; manager-only mutations | Role, downgrade and deactivation tests | — |
| §8 success metrics (detection, action accuracy, incorrect action rate) | Evaluate the effect honestly, without real-world claims | Refined (*engineering proposal*) | Paired comparison on identical inputs, slices by route and level, worse-subgroups list, limitations | `EdApiTest.aPairedComparisonRunsBothPoliciesOnIdenticalInputsAndStoresEveryRun`; results above | §8.1–8.3 percentages need labelled scenarios, not yet built for ED |
| §9 testing process | Clinic still works; replay; hand-calculated fixture | Retained + extended | 16 new tests; 87 existing still pass | `./mvnw -pl clinic-app test` → 103/103 | — |
| §11 UI/UX | See the journey per patient ID, time in each stage and total time | New | Patient journey panel, deep-linkable per run and patient | UI demo screenshot | — |
| — | Synthetic deadlines only | New (*engineering proposal*) | `targets` in config, labelled "synthetic" everywhere | Metrics show violations of denominator | Values 30/90/300 min are not clinical thresholds |

## Assumptions

1. The stakeholder intake is the brief's summary. No raw notes were available, and nothing from any hospital document was used.
2. Synthetic levels 1–5 are simple input labels, not a triage scale. Levels 1–2 never walk out.
3. Every duration, share, staffing level, shift change and target is made up for the demonstration and configurable.
4. A patient is in one service at a time. Delay stages (lab turnaround, report, bed wait) need no staff and run in the background.
5. Exam bays are held only for assessments. The patient's location between steps is not modelled.
6. The ED simulation runs independently of the clinic simulation. A server restart marks a live ED run `INTERRUPTED`.
7. The run date is "today" in Asia/Jerusalem from 08:00. The day ends at 24:00, and arrivals stop at 20:00.

## Open questions

1. Which steps does the stakeholder's ED actually allow in parallel, and under which conditions?
2. Which milestones does the stakeholder measure today, and how are "first clinician" and "disposition" defined?
3. Should walkouts be split into "left before triage" and "left after triage"?
4. Is a physician-capacity lever (e.g. a flexible clinician) in scope for operational actions? The results suggest it is the real bottleneck.
5. Should the advisor trigger on the physician queue instead of the X-ray queue?
6. Should low-acuity patients age in priority to prevent starvation? That would be a policy decision for the stakeholder, not for the agent.
7. Does Part A §8.1–8.3 need ED scenarios with expected actions, so the agent's accuracy can be measured as in the clinic demo?
