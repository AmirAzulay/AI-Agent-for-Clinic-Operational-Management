// Typed client for the ED workflow API (/api/ed). All data is synthetic simulation output.
import { request } from './api'

export type Diagnostics = 'SEQUENTIAL' | 'PARALLEL' | 'SMART'
export type AdvisorMode = 'OFF' | 'SUGGEST' | 'AUTO'
export interface Policy { diagnostics: Diagnostics; advisor: AdvisorMode }
export interface Time { minute: number; clock: string }

export interface EdStatus {
  runId: number | null; live: boolean; running: boolean; status: string | null; seed: number | null
  traffic: number | null; policy: Policy | null; speed: number | null; now: Time | null; simDate: string | null
  horizonMinute: number; configVersion: string; configHash: string; notice: string
  /** Run A of a mirrored day: its run B. Run B: the run A it mirrors. */
  mirrorRunId: number | null; mirrorOf: number | null; agentUsed: boolean
  /** Run A of a mirrored day: the AI agent's own day (run C), when the agent ran. */
  agentRunId: number | null
}

export interface EdEvent { minute: number; type: string; patientId: string | null; stage: string | null
  resourceId: string | null; actor: string | null; detail: string | null }

export interface Counts { arrived: number; completed: number; discharged: number; admitted: number; walkedOut: number; inProgress: number }

export interface StageFlow { stage: string; label: string; area: string; kind: 'SERVICE' | 'DELAY'; waiting: number
  inProgress: number; oldestWaitMinutes: number | null; averageWaitMinutes: number | null; mainReason: string | null }
export interface ResourceFlow { id: string; name: string; kind: 'STAFF' | 'STATION'; qualifications: string[]; type: string | null
  standby: boolean; state: 'FREE' | 'BUSY' | 'BUSY_THEN_OFF' | 'OFF_SHIFT' | 'CLOSED'; busyWith: string | null; utilisationPercent: number
  role: string; busyPatient: string | null; busyPatientLevel: number | null; busyStageLabel: string | null
  /** Different patients this person or room has served so far. */
  patientsSeen: number }
export interface Flow { now: Time; horizonMinute: number; finished: boolean; counts: Counts; stages: StageFlow[]
  resources: ResourceFlow[]; bottleneck: { stage: string; label: string; explanation: string } | null
  openExceptions: string[]; decisions: EdEvent[] }

export interface Stat { n: number; median: number | null; p90: number | null; mean: number | null }
export interface TargetCheck { name: string; syntheticMinutes: number; violations: number; denominator: number; basis: string }
export interface StageStat { stage: string; label: string; area: string; waitMinutes: Stat; serviceMinutes: Stat; stillWaiting: number }
export interface RunMetrics { counts: Counts; walkoutRate: string; arrivalToTriage: Stat; arrivalToFirstClinician: Stat
  lengthOfStay: Stat; stages: StageStat[]; targets: TargetCheck[]; completedPerHour: number; observedMinutes: number }
export interface MetricsView { at: Time; live: boolean; notice: string; all: RunMetrics; slices: Record<string, RunMetrics> }

export interface PatientRow { patientId: string; reason: string | null; priorityLevel: number; outcome: string; arrivedAt: Time
  currentStage: string | null; minutesInEd: number | null; lengthOfStayMinutes: number | null
  /** One plain sentence: the synthetic case (priority, route) and what happened to the patient. */
  story: string | null }

export interface JourneyStage { stage: string; label: string; area: string; kind: 'SERVICE' | 'DELAY'; status: string
  prerequisites: string[]; readyAt: Time | null; startedAt: Time | null; endedAt: Time | null
  waitMinutes: number | null; serviceMinutes: number | null; staffId: string | null; stationId: string | null; delayReason: string | null
  staffName: string | null; stationName: string | null }
export interface AreaTime { area: string; waitMinutes: number; serviceMinutes: number; resultOrBedMinutes: number; stages: number }
export interface Journey {
  patientId: string; reason: string | null; priorityLevel: number; pathway: string | null; pathwayLabel: string; outcome: string
  arrivedAt: Time; triageStartedAt: Time | null; firstClinicianAt: Time | null; departedAt: Time | null
  arrivalToTriageMinutes: number | null; arrivalToFirstClinicianMinutes: number | null
  lengthOfStayMinutes: number | null; minutesInEdSoFar: number; currentStage: string | null
  stages: JourneyStage[]; byArea: AreaTime[]; totalWaitMinutes: number; totalServiceMinutes: number
  totalResultOrBedMinutes: number; next: { known: boolean; stages: string[]; note: string }; events: EdEvent[]; note: string
  story: string | null
}

export interface RunSummary { id: number; mode: 'LIVE' | 'BATCH'; comparisonId: number | null; seed: number; traffic: number
  policy: Policy; status: string; startedAt: string; stoppedAt: string | null; patients: number
  mirrorOf: number | null; mirrorRunId: number | null; agentUsed: boolean }

export interface SliceResult { slice: string; metric: string; baseline: Stat; candidate: Stat; medianDelta: number | null; verdict: string }
export interface PairedResult { slice: string; metric: string; pairedPatients: number; medianDifference: number | null
  improved: number; worsened: number; unchanged: number }
export interface ArmSummary { runs: number; counts: Counts; walkoutRate: string; completedPerRun: number; targets: TargetCheck[]; actionsExecuted: number }
export interface ComparisonScenario { traffic: number; label: string; arrivalsPerRunMin: number; arrivalsPerRunMax: number
  inputsIdentical: boolean; baseline: ArmSummary; candidate: ArmSummary; slices: SliceResult[]; paired: PairedResult[] }
export interface ComparisonReport { configVersion: string; configHash: string; seeds: number[]; trafficLevels: number[]
  baseline: Policy; candidate: Policy; scenarios: ComparisonScenario[]; worseSubgroups: string[]; limitations: string[] }
export interface StoredComparison { id: number; createdAt: string; createdBy: string; runsStored: boolean; runIds: number[]; report: ComparisonReport }
export interface ListedComparison { id: number; createdAt: string; createdBy: string; request: Record<string, unknown> }

export interface PatientTotals { patientId: string; reason: string | null; priorityLevel: number; outcome: string; arrivedAt: Time; departedAt: Time | null
  timeInEdMinutes: number; stillInEd: boolean; waitMinutes: number; serviceMinutes: number; resultOrBedMinutes: number
  arrivalToTriageMinutes: number | null; arrivalToFirstClinicianMinutes: number | null; currentStage: string | null
  story: string | null }
export interface StageTotals { stage: string; label: string; area: string; kind: 'SERVICE' | 'DELAY'; patients: number
  totalWaitMinutes: number; averageWaitMinutes: number | null; longestWaitMinutes: number | null
  totalServiceMinutes: number; averageServiceMinutes: number | null; waitingNow: number }
export interface AreaTotals { area: string; patients: number; waitMinutes: number; serviceMinutes: number; resultOrBedMinutes: number }
export interface RunSummaryView { at: Time; patients: number; completed: number; walkedOut: number; stillInEd: number
  totalTimeInEdMinutes: number; totalWaitMinutes: number; totalServiceMinutes: number; totalResultOrBedMinutes: number
  averageTimeInEdMinutes: number | null; averageWaitMinutes: number | null; averageServiceMinutes: number | null
  rows: PatientTotals[]; stages: StageTotals[]; areas: AreaTotals[]; note: string }

export interface PairMeasure { label: string; a: number | null; b: number | null; difference: number | null
  lowerIsBetter: boolean | null; unit: string }
export interface PairStage { stage: string; label: string; area: string; patientsA: number; patientsB: number
  averageWaitA: number | null; averageWaitB: number | null; longestWaitA: number | null; longestWaitB: number | null
  waitingNowA: number; waitingNowB: number }
export interface PairPatient { patientId: string; priorityLevel: number; outcomeA: string | null; outcomeB: string | null
  timeInEdA: number | null; timeInEdB: number | null; stillInEdA: boolean; stillInEdB: boolean
  waitA: number | null; waitB: number | null; waitDifference: number | null
  toFirstClinicianA: number | null; toFirstClinicianB: number | null; differs: boolean }
export interface PairAction { at: Time; type: string; actor: string; resourceId: string | null; detail: string }
export interface RunPair { a: EdStatus; b: EdStatus; sameInputs: boolean; differences: string[]; warnings: string[]
  measures: PairMeasure[]; throughput: PairMeasure[]; resources: PairMeasure[]; stages: PairStage[]; patients: PairPatient[]; actionsA: PairAction[]; actionsB: PairAction[]; note: string }

export interface Finding { id: number; createdAt: string; runId: number | null; comparisonId: number | null; author: string; text: string }

export interface ActionOutcome { executed: boolean; message: string; runId: number | null; simTime: Time | null }

/** The AI agent (Claude or Gemini API) for the run going. It costs money, so it is off until a manager turns it on. */
export interface AgentStatus { available: boolean; unavailableReason: string | null; model: string | null; runGoing: boolean
  actingRunId: number | null; on: boolean; thinking: boolean; wakes: number; maxWakes: number; costUsd: number; runCapUsd: number
  costTodayUsd: number; dayCapUsd: number; note: string | null; mode: 'ADVISOR' | 'ACTOR' | null }

/** One AI-engine rule setting: what it does, its value now, its default and allowed range. */
export interface RuleSetting { key: string; rule: string; label: string; description: string; value: number; defaultValue: number
  min: number; max: number; step: number }
export interface RuleTotals { walkedOut: number; completed: number; stillInEd: number; averageTimeInEdMinutes: number }
export interface RuleTest { days: number; firstSeed: number; levels: { traffic: number; now: RuleTotals; changed: RuleTotals }[]
  now: RuleTotals; changed: RuleTotals; verdict: string; summary: string }
/** A rule change proposed by the AI agent or a manager, tested on many days, then approved or rejected by a manager. */
export interface RuleProposal { id: number; createdAt: string; proposedBy: string; basedOnRun: number | null; setting: string; rule: string
  label: string; oldValue: number; newValue: number; why: string; status: 'TESTED' | 'APPROVED' | 'REJECTED'
  verdict: 'BETTER' | 'WORSE' | 'MIXED' | 'SAME'; result: RuleTest; decidedBy: string | null; decidedAt: string | null }
export interface RulesView { rules: RuleSetting[]; proposals: RuleProposal[]; testDays: number; testTraffic: number[]
  designerAvailable: boolean; designerUnavailableReason: string | null; model: string | null; lastAiDay: number | null }
export interface DesignResult { proposal: RuleProposal | null; note: string; costUsd: number }

export interface StartEdRun { clinicPlan?:import('./ClinicSetup').ClinicPlan; seed?: number; traffic: number; diagnostics: Diagnostics; advisor: AdvisorMode; speed: number
  mirrorDiagnostics?: Diagnostics; mirrorAdvisor?: AdvisorMode }
export interface CompareRequest { seedCount: number; firstSeed: number; trafficLevels: number[]
  baselineDiagnostics: Diagnostics; baselineAdvisor: AdvisorMode; candidateDiagnostics: Diagnostics; candidateAdvisor: AdvisorMode }

const json = (body: unknown) => ({ method: 'POST', body: JSON.stringify(body) })

export const edApi = {
  status: (t: string) => request<EdStatus>('/api/ed/status', {}, t),
  start: (t: string, body: StartEdRun) => request<EdStatus>('/api/ed/runs', json(body), t),
  stop: (t: string) => request<EdStatus>('/api/ed/runs/stop', { method: 'POST' }, t),
  restart: (t: string) => request<EdStatus>('/api/ed/runs/restart', { method: 'POST' }, t),
  deleteStoredRuns: (t: string) => request<{ runs: number }>('/api/ed/runs', { method: 'DELETE' }, t),
  step: (t: string, minutes: number) => request<EdStatus>(`/api/ed/runs/step?minutes=${minutes}`, { method: 'POST' }, t),
  speed: (t: string, speed: number) => request<EdStatus>('/api/ed/runs/speed', { method: 'PUT', body: JSON.stringify({ speed }) }, t),
  runs: (t: string) => request<RunSummary[]>('/api/ed/runs?limit=60', {}, t),
  run: (t: string, runId: number) => request<EdStatus>(`/api/ed/runs/${runId}`, {}, t),
  agent: (t: string) => request<AgentStatus>('/api/ed/agent', {}, t),
  setAgent: (t: string, on: boolean, confirmCost: boolean) =>
    request<AgentStatus>('/api/ed/agent', { method: 'PUT', body: JSON.stringify({ on, confirmCost }) }, t),
  rules: (t: string) => request<RulesView>('/api/ed/rules', {}, t),
  proposeRule: (t: string, setting: string, value: number, why: string) =>
    request<RuleProposal>('/api/ed/rules/proposals', json({ setting, value, why }), t),
  designRule: (t: string) => request<DesignResult>('/api/ed/rules/design', json({}), t),
  decideRule: (t: string, id: number, decision: 'approve' | 'reject' | 'undo') =>
    request<RuleProposal>(`/api/ed/rules/proposals/${id}/${decision}`, { method: 'POST' }, t),
  events: (t: string, runId: number, types: string[], limit = 2000) =>
    request<EdEvent[]>(`/api/ed/runs/${runId}/events?${types.map((x) => `type=${x}`).join('&')}&limit=${limit}`, {}, t),
  flow: (t: string, runId: number) => request<Flow>(`/api/ed/runs/${runId}/flow`, {}, t),
  metrics: (t: string, runId: number) => request<MetricsView>(`/api/ed/runs/${runId}/metrics`, {}, t),
  patients: (t: string, runId: number, q = '') => request<PatientRow[]>(`/api/ed/runs/${runId}/patients?q=${encodeURIComponent(q)}`, {}, t),
  journey: (t: string, runId: number, patientId: string) =>
    request<Journey>(`/api/ed/runs/${runId}/patients/${encodeURIComponent(patientId)}`, {}, t),
  openStation: (t: string, stationId: string, reason: string) =>
    request<ActionOutcome>('/api/ed/actions/open-station', json({ stationId, reason }), t),
  availability: (t: string, resourceId: string, available: boolean, reason: string) =>
    request<ActionOutcome>('/api/ed/actions/availability', json({ resourceId, available, reason }), t),
  compare: (t: string, body: CompareRequest) => request<StoredComparison>('/api/ed/comparisons', json(body), t),
  comparisons: (t: string) => request<ListedComparison[]>('/api/ed/comparisons', {}, t),
  comparison: (t: string, id: number) => request<StoredComparison>(`/api/ed/comparisons/${id}`, {}, t),
  summary: (t: string, runId: number, levels: number[], outcomes: string[]) =>
    request<RunSummaryView>(`/api/ed/runs/${runId}/summary?${[...levels.map((l) => `levels=${l}`),
      ...outcomes.map((o) => `outcomes=${o}`)].join('&')}`, {}, t),
  pair: (t: string, a: number, b: number) => request<RunPair>(`/api/ed/run-pairs?a=${a}&b=${b}`, {}, t),
  findings: (t: string, target: { runId?: number; comparisonId?: number }) =>
    request<Finding[]>(`/api/ed/findings?${target.runId ? `runId=${target.runId}` : `comparisonId=${target.comparisonId}`}`, {}, t),
}

export const POLICY_LABEL: Record<Diagnostics, string> = {
  SEQUENTIAL: 'Tests one at a time (lab, then X-ray)',
  PARALLEL: 'Tests at the same time (whichever frees first)',
  SMART: 'Smarter test order (the free test that finishes soonest)',
}
export const ADVISOR_LABEL: Record<AdvisorMode, string> = {
  OFF: 'No suggestions',
  SUGGEST: 'Rule suggests opening the 2nd X-ray room',
  AUTO: 'Rule opens the 2nd X-ray room itself',
}

/** The two days of a comparison, in plain words. */
export const RUN_A_NAME = "Today's process"
export const RUN_B_NAME = 'Adaptive process'
export const RUN_A_ABOUT = 'Lab, then X-ray. Strict priority order. Nobody steps in.'
export const RUN_B_ABOUT = 'Same patients. Smart test order, opens X-ray room 2 when needed, sees patients about to walk out sooner, keeps triage nurses free, pages on-call doctors.'

/** The fixed settings of a mirrored day: today's process is never improved; the AI-improved day has everything on. */
export const RUN_A_POLICY = { diagnostics: 'SEQUENTIAL', advisor: 'OFF' } as const
export const RUN_B_POLICY = { diagnostics: 'SMART', advisor: 'AUTO' } as const

export const TRAFFIC_WORD: Record<string, string> = { '1': 'normal day', '1.4': 'busy day', '1.8': 'very busy day' }

/**
 * A run's name from what it is: its role in a mirrored day (Regular day / Smart ED), else its policy;
 * the AI agent if it was turned on; the comparison it belongs to; traffic and seed.
 * E.g. "Smart ED + AI agent · congested · seed 10".
 */
export function runName(r: { mode?: string; comparisonId?: number | null; seed: number | null; traffic: number | null
  policy: Policy | null; mirrorOf?: number | null; mirrorRunId?: number | null; agentUsed?: boolean } | null): string {
  if (!r) return ''
  const p = r.policy
  const short = p ? ({ SEQUENTIAL: 'Tests one at a time', PARALLEL: 'Tests at the same time', SMART: 'Smarter test order' }[p.diagnostics]
    + (p.advisor === 'OFF' ? '' : p.advisor === 'AUTO' ? ' + automatic rule' : ' + suggestions')) : 'Run'
  let base = r.mirrorRunId ? RUN_A_NAME : r.mirrorOf ? RUN_B_NAME : short
  if (r.mirrorRunId && p && (p.diagnostics !== 'SEQUENTIAL' || p.advisor !== 'OFF')) base += ` (${short})`
  if (r.mirrorOf && p && (p.diagnostics !== RUN_B_POLICY.diagnostics || p.advisor !== RUN_B_POLICY.advisor)) base += ` (${short})`
  if (r.agentUsed) base += ' + AI assistant'
  const traffic = r.traffic == null ? '' : ` · ${TRAFFIC_WORD[String(r.traffic)] ?? `${r.traffic}×`}`
  const prefix = r.mode === 'BATCH' && r.comparisonId ? `Test run (comparison ${r.comparisonId}) · ` : ''
  return `${prefix}${base}${traffic}`
}

/** For run pickers: the name, then the id and status so repeats can be told apart. */
export function runOption(r: RunSummary) {
  const status = r.status === 'RUNNING' ? 'playing now' : r.status.toLowerCase()
  return `${runName(r)} — #${r.id}, ${status}`
}

export function policyLabel(p: Policy | null) {
  const d = p?.diagnostics === 'SMART' ? 'Smarter test order' : p?.diagnostics === 'PARALLEL' ? 'Tests at the same time' : 'Tests one at a time'
  return p ? `${d} · ${ADVISOR_LABEL[p.advisor]}` : ''
}

export function minutes(value: number | null | undefined) {
  return value == null ? '—' : `${Math.round(value)} min`
}

/** "median 42 · p90 120 (n 37)", hiding values the sample is too small for. */
export function stat(s: Stat | null | undefined) {
  if (!s || s.n === 0) return 'n 0'
  const parts = []
  parts.push(s.median == null ? 'median —' : `median ${round(s.median)}`)
  parts.push(s.p90 == null ? 'p90 —' : `p90 ${round(s.p90)}`)
  return `${parts.join(' · ')} (n ${s.n})`
}

function round(v: number) {
  return Number.isInteger(v) ? String(v) : v.toFixed(1)
}
