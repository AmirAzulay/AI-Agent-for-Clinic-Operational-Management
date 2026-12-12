# DRAFT: Requirements Refinement After Stakeholder Consultation

*A draft supplemental section for the project book, for the authors to review. It describes a synthetic
simulation only. The stakeholder input it refers to was preliminary and is summarised from our brief.
It is not a verified record of the discussion. The supporting details and full traceability table are in
`docs/ed-workflow.md`.*

## 1. Background

Part A defined an AI agent that watches a simulated multi-department clinic and acts through validated
backend tools (§4.3.4). After Part A, we held a preliminary discussion with a hospital stakeholder.
The stakeholder pointed us to a sharper problem: the avoidable waiting a patient meets across an
emergency-department visit, from arrival to discharge or transfer to inpatient care. We kept the Part A
system as it was and added a separate, selectable emergency-department (ED) workflow. All of its data
is synthetic.

We separate three things in this section:
- what the stakeholder raised (preliminary needs);
- what we proposed as engineers;
- what the code actually implements.

## 2. What stayed the same

- The whole Part A clinic demo: departments, simulation, dashboard, tools, alerts and its tests.
- The architecture: one Spring Boot backend, PostgreSQL with Flyway migrations, the React dashboard,
  JWT login with the same three roles, and the MCP tool interface for the agent.
- The safety principle of §4.3.4. The agent never touches the database. It may only call predefined
  tools. The backend validates every call against the current state, and every attempt is logged with its explanation.

## 3. What changed and why

| Area | Part A | After consultation | Reason |
|---|---|---|---|
| Unit of analysis | Department queues | The individual journey of a synthetic patient through ordered stages | The stakeholder's concern is time lost *between* steps, which department totals hide |
| Workflow | Arrive → wait → treat | Registration, triage, vital signs, first clinician assessment, optional lab and/or imaging with transfers, reassessment, then discharge or inpatient transfer | Each milestone must be measured separately (stakeholder) |
| Routes | One per department | Two pathway families, with and without diagnostics; no specialist EDs | Stakeholder scope |
| Resources | Rooms and doctors per department | Staff with role eligibility, stations, availability changes, one constrained diagnostic resource | The waits come from shared, limited resources (stakeholder); modelling them explicitly is our proposal |
| Parallel work | Not modelled | Allowed only inside groups the configuration marks as parallel | Stakeholder raised overlapping diagnostics; the rule that only configured groups may overlap is ours |
| Walkouts | Counted per department | A separate outcome, never counted as a completed visit | Stakeholder, to avoid flattering results |
| Agent authority | Open rooms, alerts, status, restock | Operational only: read state, open a standby station after checks, or leave an auditable suggestion. It never sets urgency, orders tests, decides routes or skips a gate | Stakeholder requirement; we enforce it by making those things fixed inputs the agent cannot reach |
| Capacity loss | Not specified | Use only eligible alternatives; otherwise keep the queue intact and raise an exception | Stakeholder |
| Targets | §8 accuracy targets for the agent | Additional synthetic, configurable deadlines (triage 30, first clinician 90, stay 300 min), labelled as non-clinical | No real thresholds may be used (constraint); targets make violations countable |
| Evaluation | §8 metrics on scenarios | Paired comparison of two fixed policies on identical synthetic inputs, with slices, sample sizes, worse subgroups and limitations | Our proposal, to measure an effect without real-world claims |

## 4. How the interface changed

The dashboard has a new **ED workflow** tab, with the same login, navigation and roles. It has three views:

1. **Live flow.** The manager starts a synthetic scenario and sees the simulated clock. The view shows:
   - patients waiting and in service at each stage, with the longest and average wait;
   - the state and utilisation of every staff member and station;
   - the current bottleneck and its cause;
   - a log of what the system recommended or did and why, including rejected actions and exceptions.
2. **Patient journey.** Any synthetic ID (for example `ED-0026`) can be opened from a live or stored run.
   The page shows:
   - total time in the ED, arrival to triage and arrival to first clinician;
   - the split between waiting for staff or rooms, being served, and waiting for results or a bed;
   - a timeline and a table of time per area;
   - every stage with its queued, start and end times, staff and station, and the reason it waited.

   Before the first assessment, the next steps are shown as unknown; the page gives no estimated times.
3. **Run comparison.** The user picks a baseline and a changed policy, the seeds and the traffic levels.
   The results show counts, walkouts, throughput, medians and p90 (only where the sample allows), paired
   per-patient changes, synthetic-deadline violations, the subgroups that got worse, and the limitations.

Staff and reception users can see all of this. Only the clinic manager can start runs, change availability or run comparisons.

## 5. How the effect was evaluated

Both policies run on the same model with the same synthetic patients. Arrivals, levels, routes,
durations and patience are generated once per seed from separate random streams, and the policy never
draws randomness. We ran 10 seeds at normal (1.0×) and congested (1.4×) traffic. That gives 608 and 834
synthetic arrivals per arm and 40 runs per comparison. Only the seeds and settings of these runs are
saved. Any of them can be replayed exactly to inspect a single patient's journey.

**Sequential vs. parallel diagnostics.** For patients who needed both lab and imaging, parallel
diagnostics reduced the median stay from 255 to 199.5 minutes at normal traffic and from 288 to 237 under
congestion. In paired terms the median change was −54 and −52.5 minutes, with 257 of 262 and 284 of 308
such patients better off. The improvement had costs:
- walkouts rose from 5.9% to 7.2% (normal) and from 19.8% to 21.3% (congested);
- under congestion, level-3 patients waited 3.5 minutes longer (median) to see a clinician;
- missed 90-minute first-clinician deadlines rose from 253 to 273 of 818;
- low-acuity stays did not change.

The mechanism: results return sooner, so reassessments compete earlier with first assessments for the
same two physicians.

**Advisor off vs. automatic.** Letting the rule-based advisor open a standby X-ray room cut the long tail
of stays (p90 399 → 347 min under congestion). It did not help overall: walkouts rose (19.8% → 22.1%) and
missed first-clinician deadlines rose (253 → 300 of 818). We report this as a negative result. In this
configuration the binding constraint is physician capacity. Speeding up a downstream resource sends
patients back to the physician queue sooner, and no action available to the agent can relieve that queue.

These numbers describe a synthetic model with invented parameters. They show that the method can detect
trade-offs and subgroups that get worse. They say nothing about any real emergency department.

## 6. Open points for the next stakeholder meeting

- Which steps may really run in parallel?
- How are "first clinician" and "disposition" defined locally?
- Should walkouts be split by stage?
- Is a physician-capacity lever an acceptable operational action?
- Should low-acuity patients age in priority?
