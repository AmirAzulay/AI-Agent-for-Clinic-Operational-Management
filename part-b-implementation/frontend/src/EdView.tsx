import { savedSetup } from './ClinicSetup'
import { Timeline, useActivity, decision } from './Activity'
import { Impact } from './Impact'
import { HospitalMap, WaitChart, QueueTrend, recordQueues } from './Experience'
import { DayClock, Icon } from './Design'
import { useCallback, useEffect, useRef, useState, type ReactNode } from 'react'
import { ApiError } from './api'
import { Stat as StatCard } from './common'
import {
  edApi, minutes, policyLabel, RUN_A_NAME, RUN_A_POLICY, RUN_B_NAME, RUN_B_POLICY, stat,
  type EdEvent, type EdStatus, type Flow, type Journey,
  type AgentStatus, type Finding, type PatientTotals, type RunSummaryView, type MetricsView, type PatientRow, type RunSummary,
} from './edApi'

/** Conclusions the agent wrote about one run or comparison (via its write_ed_finding tool). */
function Findings({ token, runId, comparisonId, guard }: { token: string; runId?: number; comparisonId?: number; guard: Guard }) {
  const [list, setList] = useState<Finding[]>([])
  useEffect(() => {
    guard(() => edApi.findings(token, { runId, comparisonId })).then((f) => f && setList(f))
  }, [guard, token, runId, comparisonId])
  return (
    <section className="card" aria-label="Agent findings">
      <h2>Agent findings <span className="muted small">written by the AI agent about this {runId ? 'day' : 'comparison'}. Synthetic data, not clinical advice</span></h2>
      {list.length === 0 ? <p className="muted small">No findings yet.</p> : (
        <ul className="findings">
          {list.map((f) => (
            <li key={f.id}><span className="muted small">#{f.id} · {new Date(f.createdAt).toLocaleString()} · {f.author.toLowerCase()}</span>
              <p>{f.text}</p></li>
          ))}
        </ul>
      )}
    </section>
  )
}

export type EdSection = 'resources' | 'flow' | 'ai' | 'oncall' | 'journey' | 'summary'

const REFRESH_MS = 2000

export const SECTION_LABEL: Record<EdSection, string> = {
  resources:'Staff & rooms', flow: 'Hospital flow', ai: 'AI agent', oncall: 'On call', journey: 'Patient journey', summary: 'Run summary',
}


/** Polls the ED run status every couple of seconds; the page title and every ED view read it. */
/**
 * Polls the ED status. If the server cannot be reached (it restarts on every rebuild), it says so and
 * keeps trying; once the server answers again it reloads the page, so it runs the newest version.
 */
export function useEdStatus(token: string | undefined, onUnauthorized: () => void) {
  const [status, setStatus] = useState<EdStatus | null>(null)
  const [offline, setOffline] = useState(false)
  const lost = useRef(false)
  const reload = useCallback(async () => {
    if(!token)return
    try {
      const s = await edApi.status(token)
      if (lost.current) { window.location.reload(); return }
      setStatus(s)
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else if (!(e instanceof ApiError) || e.status >= 502) { lost.current = true; setOffline(true) }
    }
  }, [token, onUnauthorized])
  useEffect(() => {
    if(!token){setStatus(null);setOffline(false);lost.current=false;return}
    reload()
    const timer = setInterval(reload, REFRESH_MS)
    return () => clearInterval(timer)
  }, [reload,token])
  return { status, reload, offline }
}

/** Shown while the server cannot be reached. */
export function ReconnectBanner() {
  return (
    <div className="reconnect-banner" role="status">
      <span className="spinner" aria-hidden /> Lost connection to the server (it may be restarting). Reconnecting… the page reloads by itself.
    </div>
  )
}

/** The ED workflow pages: live flow, patient journey and run comparison. Synthetic data only. */
export default function EdView({ token, isManager, section, status, reloadStatus, onUnauthorized, journeyLink }: {
  token: string
  isManager: boolean
  section: EdSection
  status: EdStatus | null
  reloadStatus: () => void
  onUnauthorized: () => void
  /** From the URL: #ed-journey/<run>/<patient> opens that journey. */
  journeyLink: { runId: number; patientId: string } | null
}) {
  const [error, setError] = useState<string | null>(null)


  const guard = useCallback(async <T,>(action: () => Promise<T>): Promise<T | undefined> => {
    try {
      setError(null)
      return await action()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      // A network failure (server restarting) is shown by the reconnect banner, not as an error here.
      else if (!(e instanceof TypeError)) setError(e instanceof Error ? e.message : String(e))
      return undefined
    }
  }, [onUnauthorized])

  const openJourney = (runId: number, patientId: string) => {
    window.location.hash = `#ed-journey/${runId}/${patientId}`
  }

  return (
    <>
      {error && <p className="error">{error}</p>}
      {section === 'flow' && <FlowView token={token} isManager={isManager} status={status} guard={guard}
                                         reload={reloadStatus} onPatient={openJourney} />}
      {section === 'resources' && (status?.runId ?
        <FlowPanel key={status.mirrorRunId ?? status.runId} token={token} runId={status.mirrorRunId ?? status.runId} side={status.mirrorRunId?'B':null} view="resources"
          isManager={isManager} running={status.running} status={status} guard={guard} reload={reloadStatus} onPatient={openJourney}/>
        : <p className="card">Staff shifts and room availability appear during a simulation. <a href="#ed">Open simulation →</a></p>)}
      {section === 'oncall' && (status?.mirrorRunId || status?.runId
        ? <EscalationPanel token={token} runId={status.mirrorRunId ?? status.runId!} running={!!status.running} status={status} wide />
        : <p className="muted center">Start a day to see on-call alerts.</p>)}
      {section === 'journey' && <JourneyView token={token} status={status} guard={guard} link={journeyLink} onPatient={openJourney} />}
      {section === 'summary' && <SummaryView token={token} status={status} guard={guard} onPatient={openJourney} />}
    </>
  )
}

type Guard = <T>(action: () => Promise<T>) => Promise<T | undefined>

/** The synthetic priority level of a patient, 1 = most urgent. Not a clinical triage scale. */
export function LevelBadge({ level }: { level: number | null | undefined }) {
  if (level == null) return null
  const word = level <= 2 ? 'most urgent' : level === 3 ? 'urgent' : 'less urgent'
  return <span className={`level level-${level}`} title={`Synthetic priority level ${level} of 5 (1 = most urgent)`}>Level {level} · {word}</span>
}

// ---------------------------------------------------------------------------------------------- flow

function FlowView({ token, isManager, status, guard, reload, onPatient }: {
  token: string; isManager: boolean; status: EdStatus | null; guard: Guard; reload: () => void
  onPatient: (runId: number, patientId: string) => void
}) {
  const [busy, setBusy] = useState(false)
  const runId=status?.runId
  const [watched,setWatched]=useState<number|null>(null)
  useEffect(()=>{if(status?.running&&runId)setWatched(runId)},[status?.running,runId])
  useEffect(()=>{window.scrollTo(0,0)},[status?.running,watched])
  async function act(action:()=>Promise<unknown>){
    setBusy(true)
    try{await guard(action);await reload()}finally{setBusy(false)}
  }
  if(!status)return <p role="status">Loading the clinic…</p>
  const shown=status.agentRunId??status.mirrorRunId??runId
  if(location.hash==='#ed-decisions')return shown?<LiveDecisions token={token} runId={status.mirrorRunId??shown} status={status} running={status.running} onPatient={onPatient}/>:<p>No decisions yet.</p>
  if(!status.running&&runId&&watched===runId)return <Impact token={token} runId={runId} baseline={status.mirrorRunId} actor={status.agentRunId} finished={status.status==='COMPLETED'} again={isManager?()=>setWatched(null):undefined}/>
  const controls=isManager&&<StartPanel token={token} status={status} busy={busy} act={act}/>
  if(!status.running||!shown)return <div className="day-start">
    <section className="welcome"><h1>Simulate a hospital day</h1>
    <p>{isManager?'Follow patients through the emergency department and see how AI affects waiting times.':'Waiting for a manager to start the simulation.'}</p></section>
    {controls}</div>
  return <div className="live-day">
    <FlowPanel controls={controls} key={shown} token={token} runId={shown} side={null} isManager={isManager} running status={status} guard={guard} reload={reload} onPatient={onPatient}/>
  </div>
}

/** Paid requests require explicit manager confirmation. */
function LiveBoard({token,isManager,guard,flow,runId,patients,onPatient,status}:{
  token:string;isManager:boolean;guard:Guard;flow:Flow;runId:number;patients:PatientRow[]
  onPatient:(run:number,id:string)=>void;status:EdStatus|null
}){
  const activity=useActivity(token,runId,!!status?.running)
  const latest=activity.events[0]
  const [recent,setRecent]=useState<EdEvent|null>(null)
  useEffect(()=>{
    if(!latest)return
    setRecent(latest)
    const timeout=setTimeout(()=>setRecent(null),6000)
    return ()=>clearTimeout(timeout)
  },[latest?.minute,latest?.detail,latest?.type])
  const [agent, setAgent] = useState<AgentStatus | null>(null)
  const [busy, setBusy] = useState(false)
  const load = useCallback(() => { guard(() => edApi.agent(token)).then((a) => a && setAgent(a)) }, [guard, token])
  useEffect(() => {
    load()
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load])
  async function turn(on: boolean) {
    if (on && !window.confirm([
      agent!.mode==='ACTOR'?'Let AI make decisions on a copy of this clinic day?':'Enable AI suggestions for this day? Suggestions do not change patient flow.',
      'This uses the clinic’s paid API. Spending limits are $'+agent!.runCapUsd.toFixed(2)+' per simulation and $'+agent!.dayCapUsd.toFixed(2)+' per calendar day.'
    ].join('\n\n'))) return
    setBusy(true)
    const r = await guard(() => edApi.setAgent(token, on, on))
    if (r) setAgent(r)
    setBusy(false)
  }
  return <div className="live-board">
    <div className="live-map">
      <HospitalMap highlight={recent?.type==='ACTION_EXECUTED'?recent.stage??undefined:undefined} flow={flow} patients={patients} open={id=>onPatient(runId,id)}
        notice={recent?decision(recent.type,recent.detail).title:undefined}
        activity={(status?.mirrorRunId||agent?.on)?<Timeline activity={activity} agent={agent} clock={m=>clockOf(status,m)} control={
      isManager&&agent&&(agent.on||(agent.available&&!!status?.mirrorRunId))&&
      <button disabled={busy||!agent.runGoing} onClick={()=>turn(!agent.on)}>{agent.on?'Turn off AI':'Enable AI · paid'}</button>
    }/>:null}/>
    </div>
  </div>
}

const AGENT_EVENT_TYPES = ['AGENT_WAKE', 'ACTION_EXECUTED', 'ACTION_REJECTED', 'SUGGESTION', 'FOCUS_ENDED']
function wakeParts(detail: string) {
  const m = /^Woke \((.*?)\): (.*) · (\d+) tool calls? · \$([\d.]+)$/.exec(detail)
  return m ? { why: m[1], said: m[2], calls: Number(m[3]), cost: m[4] } : null
}

export function LiveToolbar({now,horizon,controls,waiting,treating,completed}:{
  now:EdStatus['now'];horizon:number;controls?:ReactNode;waiting?:number;treating?:number;completed?:number
}){
  return <section className="live-toolbar" aria-label="Live clinic status and controls">
    <div className="day-heading"><h1>Live clinic</h1>{now&&<DayClock clock={now.clock} running/>}</div>
    {controls}
    <div className="shift-progress">08:00 <progress aria-label="Clinic day" max={horizon||960} value={now?.minute??0}/> 24:00</div>
    <div className="clinic-counts">
      <span>Waiting <strong>{waiting??'—'}</strong></span>
      <span>Receiving care <strong>{treating??'—'}</strong></span>
      <span>Completed <strong>{completed??'—'}</strong></span>
    </div>
  </section>
}

function FlowPanel({ controls, token, runId, side, compact = false, view = 'flow', isManager, running, status, guard, reload, onPatient }: {
  controls?: ReactNode; token: string; runId: number; side: 'A' | 'B' | null; compact?: boolean; view?: 'flow' | 'ai' | 'resources'; isManager: boolean; running: boolean
  status: EdStatus | null; guard: Guard; reload: () => void; onPatient: (runId: number, patientId: string) => void
}) {
  const [flow, setFlow] = useState<Flow | null>(null)
  const [busy, setBusy] = useState(false)
  const [notice, setNotice] = useState<string | null>(null)
  const resourceKind=location.hash==='#rooms'?'STATION':'STAFF'
  const [search,setSearch]=useState('')
  const [onlyFree,setOnlyFree]=useState(false)
  const [detailsOpen,setDetailsOpen]=useState(false)
  const [patients,setPatients]=useState<PatientRow[]>([])
  useEffect(()=>{
    if(view!=='flow'||compact)return
    let active=true
    const load=()=>guard(()=>edApi.patients(token,runId)).then(rows=>{if(active && rows)setPatients(rows)})
    load()
    const timer=running?setInterval(load,REFRESH_MS):undefined
    return ()=>{active=false; clearInterval(timer)}
  },[view,compact,token,runId,running,guard])
  const [allStages, setAllStages] = useState(false)
  const [stageFilter, setStageFilter] = useState(false)
  const [allEvents, setAllEvents] = useState(false)
  // On a mirrored day, today's process is never touched: actions go to the improved run.
  const canAct = isManager && running && side !== 'A'

  const load = useCallback(() => {
    guard(() => edApi.flow(token, runId)).then((f) => { if(f){recordQueues(runId,f);setFlow(f)} })
  }, [guard, token, runId])
  useEffect(() => {
    load()
    if (!running) return
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load, running])

  async function act(action: () => Promise<unknown>, done?: (r: unknown) => void) {
    setBusy(true)
    const result = await guard(action)
    if (result !== undefined) done?.(result)
    setBusy(false)
    reload()
    load()
  }

  function applySuggestion(e: EdEvent) {
    const reason = window.prompt('Reason for opening ' + e.resourceId + ' (it goes into the audit log):',
      'Manager applies the suggestion: ' + (e.detail ?? '').slice(0, 120))
    if (!reason || !e.resourceId) return
    act(() => edApi.openStation(token, e.resourceId!, reason), (r) => {
      const outcome = r as { executed: boolean; message: string }
      setNotice(outcome.executed ? outcome.message : 'Not executed: ' + outcome.message)
    })
  }

  const busyStages = flow ? flow.stages.filter((s) => s.kind !== 'DELAY' && (s.waiting > 0 || s.inProgress > 0))
    .sort((x, y) => (y.oldestWaitMinutes ?? -1) - (x.oldestWaitMinutes ?? -1)) : []
  const waitingForResults = flow ? flow.stages.filter((s) => s.kind === 'DELAY').reduce((n, s) => n + s.inProgress, 0) : 0
  const shownStages = stageFilter ? busyStages.filter(s => s.waiting > 0)
    : (flow?.stages ?? []).filter(s => allStages || s.waiting > 0 || s.inProgress > 0)
  const peak = Math.max(1, ...shownStages.map(s => s.waiting + s.inProgress))
  const worst = flow?.bottleneck ? flow.stages.find((s) => s.stage === flow.bottleneck!.stage) : undefined
  const events = flow ? flow.decisions.filter((e) => allEvents || (e.actor !== 'SCHEDULE' && e.actor !== 'SYSTEM')) : []

  const resources=flow?.resources.filter(r=>r.kind===resourceKind && (!onlyFree||r.state==='FREE') && [r.name,r.role,r.id,r.type].join(' ').toLowerCase().includes(search.toLowerCase()))??[]
  if (view === 'resources') return !flow ? <p>Loading resources…</p> : <div className="resources-page">
          <div className="stats-row">{(['STAFF','STATION'] as const).map(kind=>{
            const list=flow.resources.filter(r=>r.kind===kind)
            return <StatCard key={kind} label={kind==='STAFF'?'Staff free now':'Rooms & stations free now'} value={list.filter(r=>r.state==='FREE').length+' / '+list.length}/>
          })}</div>
          {notice && <p role="status">{notice}</p>}
          <section className="card" aria-label="Staff and rooms">
              <div className="resource-tools">
              <input type="search" aria-label="Search resources" placeholder="Search name, role or ID" value={search} onChange={e=>setSearch(e.target.value)}/>
              <button aria-pressed={onlyFree} onClick={()=>setOnlyFree(!onlyFree)}>{onlyFree?'Show all':'Free only'}</button></div>
              {!resources.length && <p className="muted">{flow.resources.length?"No matching resources. Try another filter.":"Availability is shown during a live day."}</p>}
              {groupByRole(resources).map(([role, list]) => (
                <div key={role} className="chip-row">
                  <span className="chip-role">{plural(role, list.length)}</span>
                  {list.map((r) => (
                    <span key={r.id} className={`chip state-${r.state.toLowerCase()}`}
                          title={`${r.name} (${r.id}) · ${RESOURCE_STATE[r.state]}${r.busyStageLabel ? ' · ' + r.busyStageLabel : ''} · busy ${r.utilisationPercent}% of the day so far`}>
                      {shortName(r.name)} <span className="chip-state">{r.busyPatient ? `busy · ${r.busyPatient}`
                        : r.standby && r.kind === 'STAFF' && r.state === 'OFF_SHIFT' ? 'on call' : RESOURCE_STATE[r.state].toLowerCase()}</span>
                    </span>
                  ))}
                </div>
              ))}
              <p className="muted small">Hover a name for details.</p>
              {canAct && (
                <details className="more"><summary>Change who is available</summary>
                  <AvailabilityControl flow={flow} busy={busy}
                    onChange={(id, available, reason) => act(() => edApi.availability(token, id, available, reason),
                      (r) => setNotice((r as { message: string }).message))} />
                  {side === 'B' && <p className="muted small">This happens to the department, so it is applied to both days and the comparison stays fair.</p>}
                </details>
              )}
            </section>
        </div>
  if (view === 'ai') return (
    <div>
      <section className="card side-title side-title-b">
        <h2>AI engine (fixed rules) on the {RUN_B_NAME}
          {flow && <span className="muted small"> · {flow.now.clock}{flow.finished ? ' (day over)' : ''}</span>}</h2>
        <p className="small muted">What the rules decided by themselves. {RUN_A_NAME} has none of this.</p>
      </section>
      {!flow ? <p className="muted center">Loading…</p> : (
        <>
          <AiEngineLog token={token} runId={runId} running={running} status={status} compact={false} onPatient={onPatient} />
            <section className="card" aria-label="Actions and suggestions">
              <h2>Actions and suggestions</h2>
              {notice && <p className="notice">{notice}</p>}
              {events.length === 0 ? <p className="muted">None yet.</p> : (
                <ol className="decisions">
                  {events.slice(0, allEvents ? undefined : 3).map((e, i) => (
                    <li key={`${e.minute}-${i}`} className={`decision type-${e.type.toLowerCase()}`}>
                      <span className="feed-time">{clockOf(status, e.minute)}</span>
                      <span className="badge">{DECISION_LABEL[e.type] ?? e.type}</span>
                      <span className="muted small">{ACTOR_LABEL[e.actor ?? ''] ?? e.actor ?? ''}</span>
                      <span>{e.detail}</span>
                      {canAct && e.type === 'SUGGESTION' && e.resourceId && (
                        <button disabled={busy} onClick={() => applySuggestion(e)}>Apply (checked again)</button>
                      )}
                    </li>
                  ))}
                </ol>
              )}
              <button className="link" onClick={() => setAllEvents(!allEvents)}>{allEvents ? 'Show only the latest actions' : 'Show all events, shift changes included'}</button>
            </section>
        </>
      )}
    </div>
  )

  const treating=new Set(flow?.resources.map(r=>r.busyPatient).filter(Boolean))
  const waiting=patients.filter(p=>p.outcome==='IN_PROGRESS'&&!treating.has(p.patientId)&&p.currentStage?.includes('(waiting)')).length
  return (
    <div className={side ? `mirror-side side-${side.toLowerCase()}` : undefined}>
      {view==='flow'&&running&&status&&<LiveToolbar now={status.now} horizon={status.horizonMinute} controls={controls}
        waiting={flow&&(patients.length||!flow.counts.inProgress)?waiting:undefined}
        treating={flow?treating.size:undefined} completed={flow?.counts.completed}/>}
      {side && compact && <h2 className="side-caption">{side} · {side === 'A' ? RUN_A_NAME : RUN_B_NAME}</h2>}
      {!flow ? <p className="muted center">Loading…</p> : (
        <>
          <LiveBoard token={token} isManager={isManager} guard={guard} flow={flow} runId={runId} patients={patients} onPatient={onPatient} status={status}/>
          <details className="card clinic-extras" onToggle={e=>setDetailsOpen(e.currentTarget.open)}>
            <summary>Queues and patient details</summary>
            {detailsOpen && <section className="patient-board">
              <div className="board-heading">
                <h2><Icon name="flow" />Patient flow</h2>
                <span>{flow.now.clock} · {flow.finished ? 'Final snapshot' : running ? 'Simulation time' : 'Stopped'}</span>
              </div>
              {worst && flow.bottleneck ? <details className="pressure">
                <summary><strong>{worst.label}</strong> · {worst.waiting} waiting · longest wait {minutes(worst.oldestWaitMinutes)}</summary>
                <p>{plainCause(flow,worst.stage)} {flow.bottleneck.explanation}</p>
              </details> : <p className="small muted">No bottleneck reported.</p>}
              {flow.openExceptions.map(x => <p key={x} className="error">{x} · No qualified staff available.</p>)}
              <div className="queue-tools">
                <span><i />Waiting</span><span><i />In care</span><span><i />Result or bed</span>
                <button aria-pressed={stageFilter} onClick={() => setStageFilter(!stageFilter)}>Queues only</button>
              </div>
              {!shownStages.length && <p className="muted">{stageFilter ? 'No active service queues.' : 'No patients at any stage.'}</p>}
              {shownStages.map(s => {
                const delay = s.kind === 'DELAY'
                return <div className={'stage-row' + (worst?.stage === s.stage ? ' busiest' : '')} key={s.stage}>
                  <div><strong>{s.label}</strong><span>{delay ? s.inProgress + ' pending' :
                    s.waiting + ' waiting · ' + s.inProgress + ' in care'}</span></div>
                  <div className="stage-track" aria-hidden="true">
                    <i style={{ width: s.waiting / peak * 100 + '%' }} />
                    <i className={delay ? 'pending' : ''} style={{ width: s.inProgress / peak * 100 + '%' }} />
                  </div>
                  {s.waiting > 0 && <small>Longest wait {minutes(s.oldestWaitMinutes)}</small>}
                </div>
              })}
              {waitingForResults > 0 && <p className="muted small">Pending stages include test results and ward beds. A patient can be at multiple stages.</p>}
              {!stageFilter && <button className="link" onClick={() => setAllStages(!allStages)}>{allStages ? 'Hide empty stages' : 'Show all stages'}</button>}
            </section>}
          {!compact && <details className="card"><summary>Queue history</summary><QueueTrend id={runId}/></details>}
          {!compact && <details className="card"><summary>Patient list</summary><RecentPatients rows={patients} runId={runId} onPatient={onPatient} /></details>}
          </details>
        </>
      )}
    </div>
  )
}

const AI_EVENT_TYPES = ['ROUTED', 'ACTION_EXECUTED', 'SUGGESTION_BLOCKED', 'AGENT_WAKE', 'PRIORITY_RAISED', 'PAGE_SENT', 'PAGE_ESCALATED']
const AI_ACTORS = new Set(['SMART_ORDER', 'ADVISOR'])

/**
 * What the rules did on the improved day, in plain words: which patients it sent to a different test
 * first (and the finish times it compared), and when it opened the standby X-ray room and why.
 */
function AiEngineLog({ token, runId, running, status, compact, onPatient }: {
  token: string; runId: number; running: boolean; status: EdStatus | null; compact: boolean
  onPatient: (runId: number, patientId: string) => void
}) {
  const [events, setEvents] = useState<EdEvent[] | null>(null)
  const [all, setAll] = useState(false)
  useEffect(() => {
    let live = true
    const load = () => edApi.events(token, runId, AI_EVENT_TYPES).then((e) => live && setEvents(e)).catch(() => {})
    load()
    if (!running) return () => { live = false }
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => { live = false; clearInterval(timer) }
  }, [token, runId, running])
  if (!events) return null
  const mine = events.filter((e) => e.actor && AI_ACTORS.has(e.actor))
  const orders = mine.filter((e) => e.type === 'ROUTED' && e.actor === 'SMART_ORDER')
  const rooms = mine.filter((e) => e.type === 'ACTION_EXECUTED' && /^Opened /.test(e.detail ?? ''))
  const raised = mine.filter((e) => e.type === 'PRIORITY_RAISED')
  const pages = mine.filter((e) => e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED')
  const changed = orders.filter((e) => orderSaving(e) > 0)
  const saved = changed.reduce((n, e) => n + orderSaving(e), 0)
  const shown = all ? mine : mine.slice(0, compact ? 3 : 6)
  return (
    <section className="card ai-log" aria-label="What the rules did">
      <h2>What the rules did <span className="muted small">on the {RUN_B_NAME}, so far</span></h2>
      {mine.length === 0 ? <p className="muted">No rule decisions recorded yet.</p> : (
        <>
          <ul className="ai-summary">
            <li><strong>Test order:</strong> checked {orders.length} patient{orders.length === 1 ? '' : 's'} who could start either test.{' '}
              {changed.length === 0 ? 'Every time both orders finished at about the same time, so it kept the usual order.'
                : `Sent ${changed.length} to the test that finishes sooner, about ${saved} min saved in all. The others had no time to gain.`}{' '}
              <span className="muted small">Today's process always sends them to the lab first, then X-ray.</span></li>
            <li><strong>Walk-outs:</strong> {raised.length === 0 ? 'nobody was close to walking out yet.'
              : `saw ${raised.length} patient${raised.length === 1 ? '' : 's'} close to walking out ahead of less urgent waits.`}{' '}
              <span className="muted small">Today's process serves strictly by priority level.</span></li>
            <li><strong>On-call doctors:</strong> {pages.length === 0 ? 'nobody needed to be paged yet.'
              : `paged ${pages.length} time${pages.length === 1 ? '' : 's'} (${pages.filter((e) => e.type === 'PAGE_ESCALATED').length} escalation${pages.filter((e) => e.type === 'PAGE_ESCALATED').length === 1 ? '' : 's'}). See the On call tab.`}{' '}
              <span className="muted small">Today's process never calls anyone in.</span></li>
            <li><strong>X-ray room:</strong> {rooms.length === 0 ? 'the standby room was not needed yet.'
              : rooms.map((e) => `opened at ${clockOf(status, e.minute)}`).join(', ') + '. Today\'s process keeps it closed all day.'}</li>
          </ul>
          <ol className="decisions">
            {shown.map((e, i) => (
              <li key={`${e.minute}-${i}`} className="decision">
                <span className="feed-time">{clockOf(status, e.minute)}</span>
                <span className="badge">{e.type === 'ROUTED' ? 'Test order' : e.type === 'ACTION_EXECUTED' ? 'Opened room'
                  : e.type === 'PAGE_SENT' ? 'Paged on-call' : e.type === 'PAGE_ESCALATED' ? 'Escalated'
                  : e.type === 'PRIORITY_RAISED' ? 'Seen first' : 'Could not act'}</span>
                <span>{aiSentence(e)}</span>
                {e.patientId && <button className="link" onClick={() => onPatient(runId, e.patientId!)}>journey</button>}
              </li>
            ))}
          </ol>
          {mine.length > shown.length || all
            ? <button className="link" onClick={() => setAll(!all)}>{all ? 'Show only the latest' : `Show all ${mine.length}`}</button> : null}
        </>
      )}
    </section>
  )
}

/** The smart-order choice in an event: the test chosen and every option with its estimated finish. */
function parseOrder(e: EdEvent) {
  const m = /^(.+?) first \((.*) · all free now\)$/.exec(e.detail ?? '')
  if (!m) return null
  const toMin = (c: string) => { const [h, mm] = c.split(':').map(Number); return h * 60 + mm }
  const options = m[2].split(' · ').map((o) => /^(.+?) first: done ≈ (\d\d:\d\d)(.*)$/.exec(o))
    .filter((x): x is RegExpExecArray => !!x).map((o) => ({ label: o[1], clock: o[2], minute: toMin(o[2]), note: o[3] }))
  return { chosen: options.find((o) => o.label === m[1]) ?? null, others: options.filter((o) => o.label !== m[1]) }
}

/** Minutes the chosen order saves over the best other order (0 when they tie). */
function orderSaving(e: EdEvent) {
  const o = parseOrder(e)
  if (!o?.chosen || o.others.length === 0) return 0
  return Math.max(0, Math.min(...o.others.map((x) => x.minute)) - o.chosen.minute)
}

const PAGE_TYPES = ['PAGE_ALERT', 'PAGE_SENT', 'PAGE_ACKED', 'PAGE_ARRIVED', 'PAGE_ESCALATED', 'PAGE_RELEASED', 'PAGE_CLOSED']
const PAGE_LABEL: Record<string, string> = {
  PAGE_ALERT: 'Alert opened', PAGE_SENT: 'Paged', PAGE_ACKED: 'Acknowledged', PAGE_ARRIVED: 'Arrived',
  PAGE_ESCALATED: 'Escalated', PAGE_RELEASED: 'Released', PAGE_CLOSED: 'Alert closed',
}

/**
 * The on-call escalation log, like an on-call tool's alert view: one card per alert (open or closed),
 * each with the pushes the AI engine sent ("Dr. Cohen, go to Exam bay 4 to help…") and what followed.
 * These are the events a pager integration (e.g. Opsgenie) would receive; here they are only shown.
 */
function EscalationPanel({ token, runId, running, status, wide = false }: {
  token: string; runId: number; running: boolean; status: EdStatus | null; wide?: boolean
}) {
  const [events, setEvents] = useState<EdEvent[]>([])
  const [flow, setFlow] = useState<Flow | null>(null)
  useEffect(() => {
    let live = true
    const load = () => {
      edApi.events(token, runId, PAGE_TYPES).then((e) => live && setEvents(e)).catch(() => {})
      if (wide) edApi.flow(token, runId).then((f) => live && setFlow(f)).catch(() => {})
    }
    load()
    if (!running) return () => { live = false }
    const timer = setInterval(load, REFRESH_MS)
    return () => { live = false; clearInterval(timer) }
  }, [token, runId, running, wide])
  const alerts: { no: number; open: boolean; acked: boolean; items: EdEvent[] }[] = []
  for (const e of [...events].sort((a, b) => a.minute - b.minute)) {
    if (e.type === 'PAGE_ALERT') {
      alerts.push({ no: Number(/#(\d+)/.exec(e.detail ?? '')?.[1] ?? alerts.length + 1), open: true, acked: false, items: [] })
    }
    const current = alerts[alerts.length - 1]
    if (!current) continue
    current.items.push(e)
    if (e.type === 'PAGE_ACKED') current.acked = true
    if (e.type === 'PAGE_CLOSED') current.open = false
  }
  alerts.reverse()
  return (
    <aside className={`card escalations ${wide ? 'escalations-wide' : ''}`} aria-label="On-call escalations">
      <div className="oncall-head">
        <h2>On-call escalations <span className="muted small">pushes to on-call doctors</span></h2>
        {wide && <div className="oncall-note" title="Who is paged, which room, acknowledgements, escalations. For now the pushes are only shown and logged.">
          <strong>Note:</strong> needs a managed on-call app (like Opsgenie) for the phone calls and this data</div>}
      </div>
      {wide && flow && <OnCallStatus flow={flow} events={events} status={status} />}
      {wide && alerts.length > 0 && (
        <p className="small">{alerts.length} alert{alerts.length === 1 ? '' : 's'} ({alerts.filter((a) => a.open).length} open) ·{' '}
          {events.filter((e) => e.type === 'PAGE_SENT').length} page{events.filter((e) => e.type === 'PAGE_SENT').length === 1 ? '' : 's'} ·{' '}
          {events.filter((e) => e.type === 'PAGE_ESCALATED').length} escalation{events.filter((e) => e.type === 'PAGE_ESCALATED').length === 1 ? '' : 's'}</p>
      )}
      {alerts.length === 0 ? <p className="muted small">No alerts yet. The AI engine pages an on-call doctor when 4 or more wait for a
        first doctor, or someone has waited 45 min.</p> : alerts.map((a) => (
        <div key={a.no} className={`alert-card ${a.open ? 'alert-open' : 'alert-closed'}`}>
          <div className="alert-head">
            <strong>#{a.no}</strong> <span className="badge">P2</span>{' '}
            <span className={`alert-status ${a.open ? (a.acked ? 'acked' : 'open') : 'closed'}`}>{a.open ? (a.acked ? 'Acknowledged' : 'Open') : 'Closed'}</span>
          </div>
          <ol className="alert-timeline">
            {a.items.map((e, i) => (
              <li key={i} className={`page-${e.type.toLowerCase()}`}>
                <span className="feed-time">{clockOf(status, e.minute)}</span>
                <span className="page-label">{PAGE_LABEL[e.type] ?? e.type}</span>
                <span className="page-text">{(e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED') ? `📟 ${e.detail}` : e.detail}</span>
              </li>
            ))}
          </ol>
        </div>
      ))}
      <p className="muted small">Shown here only. A pager integration (e.g. Opsgenie) can receive the same pushes.</p>
    </aside>
  )
}

/** One card per on-call doctor: where they are in the page flow, their room, and what they are doing now. */
function OnCallStatus({ flow, events, status }: { flow: Flow; events: EdEvent[]; status: EdStatus | null }) {
  const doctors = flow.resources.filter((r) => r.kind === 'STAFF' && r.standby)
  if (doctors.length === 0) return null
  return (
    <div className="oncall-status">
      {doctors.map((d) => {
        const mine = events.filter((e) => e.resourceId === d.id).sort((a, b) => a.minute - b.minute)
        const last = mine[mine.length - 1]
        const paged = [...mine].reverse().find((e) => e.type === 'PAGE_SENT' || e.type === 'PAGE_ESCALATED')
        const room = paged ? /go to (.+?) to help/.exec(paged.detail ?? '')?.[1] ?? null : null
        const arrives = last?.type === 'PAGE_ACKED' ? /arrives at (\d\d:\d\d)/.exec(last.detail ?? '')?.[1] : null
        const [label, tone, now] = !last || last.type === 'PAGE_RELEASED'
          ? [last ? 'Released' : 'On call', 'idle', last ? `went home at ${clockOf(status, last.minute)}` : 'at home, not paged']
          : last.type === 'PAGE_SENT' || last.type === 'PAGE_ESCALATED' ? ['Paged', 'paged', `paged at ${clockOf(status, last.minute)}, waiting for an answer`]
          : last.type === 'PAGE_ACKED' ? ['On the way', 'paged', `arrives at ${arrives ?? '…'}`]
          : d.busyPatient ? ['Seeing a patient', 'busy', `${d.busyPatient} · ${d.busyStageLabel ?? ''}`]
          : ['On site, free', 'free', 'ready for the next patient']
        return (
          <div key={d.id} className={`oncall-doc oncall-${tone}`}>
            <div className="oncall-doc-head"><strong>{d.name}</strong> <span className={`oncall-pill oncall-${tone}`}>{label}</span></div>
            <div className="small">{now}</div>
            <div className="muted small">{room && last?.type !== 'PAGE_RELEASED' ? `Room: ${room} · ` : ''}{d.patientsSeen} patient{d.patientsSeen === 1 ? '' : 's'} seen today</div>
          </div>
        )
      })}
    </div>
  )
}

/** "Told patient 14 to go to X-ray first: done ≈ 10:40, 15 min sooner than ≈ 10:55 with the lab first." */
function aiSentence(e: EdEvent) {
  const d = e.detail ?? ''
  if (e.type === 'ROUTED' && e.actor === 'SMART_ORDER') {
    const o = parseOrder(e)
    if (!o?.chosen) return `Told patient ${e.patientId} the order: ${d}`
    const saving = orderSaving(e)
    const other = o.others.map((x) => `≈ ${x.clock} with ${x.label} first${x.note}`).join(' or ')
    return saving > 0
      ? `Told patient ${e.patientId} to go to ${o.chosen.label} first: done ≈ ${o.chosen.clock}, ${saving} min sooner than ${other}.`
      : `Checked patient ${e.patientId}: ${o.chosen.label} first, done ≈ ${o.chosen.clock}. The other order (${other}) gains nothing.`
  }
  if (e.type === 'ROUTED') return `Told patient ${e.patientId}: ${d}`
  return d.replace('Synthetic advisor: ', 'because ')
}

/** One plain sentence on why a stage is stuck, from the staff and room states. */
function plainCause(flow: Flow, stage: string) {
  const s = flow.stages.find((x) => x.stage === stage)
  const r = s?.mainReason ?? ''
  if (/XRAY_ROOM|X-ray room/.test(r)) {
    const open = flow.resources.filter((x) => x.type === 'XRAY_ROOM' && x.state !== 'CLOSED').length
    return `Only ${open} X-ray room${open === 1 ? '' : 's'} open${flow.resources.some((x) => x.type === 'XRAY_ROOM' && x.state === 'CLOSED') ? ', and the standby room is closed' : ''}.`
  }
  if (/PHYSICIAN/.test(r)) return 'All doctors are busy.'
  if (/TRIAGE/.test(r)) return 'All triage nurses are busy.'
  if (/NURSING/.test(r)) return 'All nurses are busy.'
  if (/RADIOGRAPHY/.test(r)) return 'All radiographers are busy.'
  if (/TRANSPORT/.test(r)) return 'The porter is busy.'
  if (/REGISTRATION/.test(r)) return 'The clerk is busy.'
  if (/EXAM_BAY/.test(r)) return 'All exam bays are in use.'
  return ''
}

/** "Dr. Omar Haddad" → "Dr. Haddad", "Maya Rosen" → "Maya R.", rooms unchanged. */
function shortName(name: string) {
  if (/room|bay/i.test(name)) return name.replace(' (standby)', '')
  const parts = name.split(' ')
  if (parts[0] === 'Dr.') return `Dr. ${parts[parts.length - 1]}`
  return parts.length > 1 ? `${parts[0]} ${parts[parts.length - 1][0]}.` : name
}

const ACTOR_LABEL: Record<string, string> = {
  AGENT: 'AI agent', MANAGER: 'manager', ADVISOR: 'rule', SCHEDULE: 'shift', SYSTEM: 'system', SMART_ORDER: 'smart order',
}

const RESOURCE_STATE: Record<string, string> = {
  FREE: 'Free', BUSY: 'Busy', BUSY_THEN_OFF: 'Busy, goes off after this patient', OFF_SHIFT: 'Off shift', CLOSED: 'Closed',
}

function groupByRole(resources: Flow['resources']): [string, Flow['resources']][] {
  const groups = new Map<string, Flow['resources']>()
  for (const r of resources) groups.set(r.role, [...(groups.get(r.role) ?? []), r])
  return [...groups.entries()]
}

function plural(role: string, n: number) {
  return n === 1 ? role : `${role}s`
}

const DECISION_LABEL: Record<string, string> = {
  SUGGESTION: 'Suggestion', SUGGESTION_BLOCKED: 'Suggestion blocked', ACTION_EXECUTED: 'Action done',
  ACTION_REJECTED: 'Action rejected', REVIEW_REQUESTED: 'For staff review', EXCEPTION: 'Exception',
  EXCEPTION_CLEARED: 'Exception cleared', RESOURCE_GOING_OFF: 'Going off', RESOURCE_UNAVAILABLE: 'Unavailable',
  RESOURCE_AVAILABLE: 'Available', POLICY_NOTE: 'Policy note', AGENT_WAKE: 'AI agent',
}

function clockOf(status: EdStatus | null, minute: number) {
  if (!status?.now) return `+${minute}m`
  const start = status.now.minute
  const [h, m] = status.now.clock.split(':').map(Number)
  const total = ((h * 60 + m + (minute - start)) % 1440 + 1440) % 1440
  return `${String(Math.floor(total / 60)).padStart(2, '0')}:${String(total % 60).padStart(2, '0')}`
}

function StartPanel({ token, status, busy, act }: {
  token: string; status: EdStatus | null; busy: boolean; act: (a: () => Promise<unknown>) => void
}) {
  const [seed, setSeed] = useState('')
  const [traffic, setTraffic] = useState(()=>savedSetup().traffic)
  const [speed, setSpeed] = useState(()=>savedSetup().speed)
  const running = status?.running ?? false
  const [enableAI,setEnableAI]=useState(false)
  const [agent,setAgent]=useState<AgentStatus|null>(null)
  useEffect(()=>{
    if(running)return
    let active=true
    edApi.agent(token).then(a=>{if(active)setAgent(a)}).catch(()=>{})
    return ()=>{active=false}
  },[token,running])
  const available=agent?.available&&agent.mode==='ACTOR'
  async function start(){
    const paid=enableAI&&available
    const day=await edApi.start(token,{traffic,speed,clinicPlan:savedSetup().clinicPlan,...(seed?{seed:Number(seed)}:{}),
      ...(paid?{...RUN_A_POLICY,mirrorDiagnostics:RUN_B_POLICY.diagnostics,mirrorAdvisor:RUN_B_POLICY.advisor}:RUN_B_POLICY)})
    if(paid&&day.running&&!day.agentRunId)await edApi.setAgent(token,true,true)
  }
  return (
    <section className={running ? "card simulation playing" : "card simulation"} aria-label="ED run controls">
      {!running && <div><h2>Patient demand · {traffic}×</h2><p className="muted">Choose a preset or <a href="#clinic">edit staff, rooms and AI permissions</a>.</p></div>}
      {!running ? (
        <div className="simulation-controls">
          <div className="scenario-choice">{TRAFFIC_CHOICES.map(([n,label],i)=><button key={n} aria-pressed={traffic===n} onClick={()=>setTraffic(n)}>
            <span className="density" aria-hidden="true">{[1,2,3,4,5].map(v=><i key={v} style={{opacity:v<=i*2+1?1:.15,height:6+v*4}}/>)}</span><strong>{i===2?'Extremely busy':label}</strong></button>)}</div>
          <label className="day-ai"><input type="checkbox" disabled={!available||busy} checked={enableAI} onChange={e=>setEnableAI(e.target.checked)}/>
            <span><strong>Enable AI agent</strong><small>{available&&agent?
              'Compare the same patients with and without AI. Paid API calls up to $'+agent.runCapUsd.toFixed(2)+' per run and $'+agent.dayCapUsd.toFixed(2)+' per day.':
              'AI comparison unavailable. You can still run a clinic day.'}</small></span></label>
          <details className="advanced"><summary>Simulation speed · {speed}× and advanced settings</summary>
            <SpeedSlider value={speed} onChange={setSpeed}/>
            <label>Day number (optional)<input inputMode="numeric" placeholder="Random day" value={seed} onChange={e=>setSeed(e.target.value.replace(/[^0-9]/g,''))}/></label>
            <details><summary>Manage saved days</summary>
              <button className="danger" disabled={busy} onClick={()=>{
                if(window.confirm('Permanently delete all finished runs and their patient records?'))act(()=>edApi.deleteStoredRuns(token))
              }}>Delete saved days</button>
            </details>
          </details>
          <button className="primary" disabled={busy} onClick={()=>act(start)}><Icon name="play" />{busy ? "Please wait…" : "Start simulation"}</button>

        </div>
      ) : null}
      {running && <div className="ed-run-buttons">
          <details className="controls-more"><summary>Skip ahead</summary><button disabled={busy} onClick={() => act(() => edApi.step(token, 30))}>Skip 30 min</button>
          <button disabled={busy} onClick={() => act(() => edApi.step(token, 120))}>Skip 2 h</button>
</details>
          <LiveSpeed speed={status?.speed ?? 30} onCommit={(v) => act(() => edApi.speed(token, v))} />
          <button className="danger" disabled={busy} onClick={() => act(() => edApi.stop(token))}>Stop and save</button>
        </div>}
    </section>
  )
}

const SPEED_MIN = 1
const SPEED_MAX = 120
const DAY_MINUTES = 16 * 60

/** "a full day takes 32 min" at 30×; the day runs 08:00–24:00 simulated. */
function dayTakes(speed: number) {
  const m = DAY_MINUTES / speed
  return m >= 60 ? `${Math.floor(m / 60)} h ${Math.round(m % 60)} min` : `${Math.round(m)} min`
}

/** Any speed from 1× to 120×: a slider plus a number box, with how long a whole day takes at that speed. */
function SpeedSlider({ value, onChange, onCommit, inline = false }: {
  value: number; onChange: (v: number) => void; onCommit?: () => void; inline?: boolean
}) {
  const clamp = (v: number) => Math.min(SPEED_MAX, Math.max(SPEED_MIN, Math.round(v) || SPEED_MIN))
  return (
    <label className={inline ? 'inline speed-slider' : 'speed-slider'}>
      <span>Speed: <strong>{value}×</strong> <span className="muted small">· Full day in {dayTakes(value)}</span></span>
      <span className="speed-row">
        <input type="range" min={SPEED_MIN} max={SPEED_MAX} step={1} value={value}
               onChange={(e) => onChange(Number(e.target.value))}
               onPointerUp={onCommit} onKeyUp={onCommit} aria-label="Simulated minutes per real minute" />
        <input type="number" min={SPEED_MIN} max={SPEED_MAX} value={value} className="speed-number"
               onChange={(e) => onChange(clamp(Number(e.target.value)))} onBlur={onCommit}
               onKeyDown={(e) => { if (e.key === 'Enter') onCommit?.() }} aria-label="Speed" />
      </span>
    </label>
  )
}

/** The speed of the day playing: changes as you drag, sent to the server when you let go. */
function LiveSpeed({ speed, onCommit }: { speed: number; onCommit: (v: number) => void }) {
  const [value, setValue] = useState(speed)
  const editing = useRef(false)
  useEffect(() => { if (!editing.current) setValue(speed) }, [speed])
  const commit = () => {
    editing.current = false
    if (value !== speed) onCommit(value)
  }
  return <SpeedSlider inline value={value} onChange={(v) => { editing.current = true; setValue(v) }} onCommit={commit} />
}

function AvailabilityControl({ flow, busy, onChange }: {
  flow: Flow; busy: boolean; onChange: (id: string, available: boolean, reason: string) => void
}) {
  const [id, setId] = useState('')
  const r = flow.resources.find((x) => x.id === id)
  const off = r && (r.state === 'OFF_SHIFT' || r.state === 'CLOSED')
  return (
    <div className="availability">
      <label className="inline">Change availability
        <select value={id} onChange={(e) => setId(e.target.value)}>
          <option value="">choose…</option>
          {flow.resources.map((x) => <option key={x.id} value={x.id}>{x.name}, {x.role} ({x.id}) – {RESOURCE_STATE[x.state].toLowerCase()}</option>)}
        </select>
      </label>
      {r && (
        <button disabled={busy} onClick={() => {
          const reason = window.prompt(`Reason for marking ${r.name} (${r.id}) ${off ? 'available' : 'unavailable'}:`, off ? 'Back on shift' : 'Called away')
          if (reason) onChange(r.id, !!off, reason)
        }}>{off ? 'Mark available' : 'Mark unavailable'}</button>
      )}
    </div>
  )
}

function RecentPatients({rows,runId,onPatient}:{rows:PatientRow[];runId:number;onPatient:(runId:number,id:string)=>void}) {
  const [all, setAll] = useState(false)
  const everyone = rows.filter((r) => r.outcome === 'IN_PROGRESS').sort((a, b) => (b.minutesInEd ?? 0) - (a.minutesInEd ?? 0))
  const inEd = all ? everyone : everyone.slice(0, 3)
  return (
    <section className="card" aria-label="Patients in the ED">
      <h2>Patients in the ED <span className="muted small">· Longest stays first · Select a patient to follow their journey</span></h2>
      {inEd.length === 0 ? <p className="muted">Nobody in the ED.</p> : (
        <table className="table">
          <thead><tr><th>Patient</th><th>Came in with</th><th>Priority</th><th>Arrived</th><th>Now</th><th className="num">Time in ED</th></tr></thead>
          <tbody>
            {inEd.map((p) => (
              <tr key={p.patientId} title={p.story ?? undefined}>
                <td><button className="link" onClick={() => onPatient(runId, p.patientId)}>{p.patientId}</button></td>
                <td className="small">{p.reason ?? '—'}</td>
                <td><LevelBadge level={p.priorityLevel} /></td><td>{p.arrivedAt.clock}</td><td>{p.currentStage ?? '—'}</td>
                <td className="num">{minutes(p.minutesInEd)}</td>
              </tr>
            ))}
          </tbody>
        </table>
      )}
      {everyone.length > 3 && <button className="link" onClick={() => setAll(!all)}>{all ? 'Show the top 3' : `Show all ${everyone.length}`}</button>}
    </section>
  )
}

// ---------------------------------------------------------------------------------------------- journey

const OUTCOME: Record<string, string> = {
  IN_PROGRESS: 'In the ED', DISCHARGED: 'Discharged', ADMITTED: 'Transferred to inpatient care', WALKED_OUT: 'Walked out',
}
const STATUS_LABEL: Record<string, string> = {
  DONE: 'done', IN_SERVICE: 'in progress', WAITING: 'waiting', PENDING: 'blocked by gate', CANCELLED: 'cancelled',
}

type SeverityFilter = 'ALL' | 'URGENT_MOST' | 'URGENT' | 'LESS' | 'L1' | 'L2' | 'L3' | 'L4' | 'L5'
const SEVERITY_LABEL: Record<SeverityFilter, string> = {
  ALL: 'All levels', URGENT_MOST: 'Most urgent (levels 1–2)', URGENT: 'Urgent (level 3)', LESS: 'Less urgent (levels 4–5)',
  L1: 'Level 1 only', L2: 'Level 2 only', L3: 'Level 3 only', L4: 'Level 4 only', L5: 'Level 5 only',
}
const SEVERITY_FILTER: Record<Exclude<SeverityFilter, 'ALL'>, number[]> = {
  URGENT_MOST: [1, 2], URGENT: [3], LESS: [4, 5], L1: [1], L2: [2], L3: [3], L4: [4], L5: [5],
}
type StateFilter = 'ALL' | 'COMPLETED' | 'DISCHARGED' | 'ADMITTED' | 'IN_PROGRESS' | 'WALKED_OUT'
const STATE_LABEL: Record<StateFilter, string> = {
  ALL: 'All patients', COMPLETED: 'Completed (discharged or admitted)', DISCHARGED: 'Completed: discharged',
  ADMITTED: 'Completed: transferred to inpatient care', IN_PROGRESS: 'Not completed: still in the ED',
  WALKED_OUT: 'Not completed: walked out',
}
const STATE_FILTER: Record<Exclude<StateFilter, 'ALL'>, string[]> = {
  COMPLETED: ['DISCHARGED', 'ADMITTED'], DISCHARGED: ['DISCHARGED'], ADMITTED: ['ADMITTED'],
  IN_PROGRESS: ['IN_PROGRESS'], WALKED_OUT: ['WALKED_OUT'],
}

function JourneyView({ token, status, guard, link, onPatient }: {
  token: string; status: EdStatus | null; guard: Guard; link: { runId: number; patientId: string } | null
  onPatient: (runId: number, patientId: string) => void
}) {
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [runId, setRunId] = useState<number | null>(link?.runId ?? status?.agentRunId ?? status?.mirrorRunId ?? status?.runId ?? null)
  const [query, setQuery] = useState('')
  const [severity, setSeverity] = useState<SeverityFilter>('ALL')
  const [state, setState] = useState<StateFilter>('ALL')
  const choosing = useRef(false)
  const [notFound, setNotFound] = useState<string | null>(null)
  const [patients, setPatients] = useState<PatientRow[]>([])
  const [journey, setJourney] = useState<Journey | null>(null)
  const [metrics, setMetrics] = useState<MetricsView | null>(null)
  const patientId = link && link.runId === runId ? link.patientId : null
  const liveRun = status?.running && (status.runId === runId || status.mirrorRunId === runId || status.agentRunId === runId)

  useEffect(() => { guard(() => edApi.runs(token)).then((r) => r && setRuns(r)) }, [guard, token, status?.runId])
  useEffect(() => {
    if (status?.runId && runId == null) setRunId(status.agentRunId??status.mirrorRunId??status.runId)
  }, [runId, status?.runId, status?.mirrorRunId, status?.agentRunId])
  // Only when the URL points at another patient: the parent re-renders every few seconds with a new
  // link object, and resetting the box then would undo the user's typing.
  const linkRun = link?.runId
  const linkPatient = link?.patientId
  useEffect(() => {
    if (linkRun != null && linkPatient) setRunId(linkRun)
  }, [linkRun, linkPatient])

  useEffect(() => {
    if (runId == null) return
    const load = () => {
      // While the user has the patient list open, keep it still: new arrivals join after they choose.
      guard(() => edApi.patients(token, runId)).then((r) => { if (r && !choosing.current) setPatients(r) })
      guard(() => edApi.metrics(token, runId)).then((m) => m && setMetrics(m))
      if (patientId) guard(() => edApi.journey(token, runId, patientId)).then((j) => setJourney(j ?? null))
    }
    load()
    if (!liveRun) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, runId, patientId, liveRun])

  const q = query.trim().toUpperCase()
  const filtered = patients.filter((p) =>
    (!q || p.patientId.toUpperCase().includes(q))
    && (severity === 'ALL' || SEVERITY_FILTER[severity].includes(p.priorityLevel))
    && (state === 'ALL' || STATE_FILTER[state].includes(p.outcome)))
  const runOptions = [...runs]
  if (status?.runId && !runs.some((r) => r.id === status.runId)) {
    runOptions.unshift({ id: status.runId, mode: 'LIVE', comparisonId: null, seed: status.seed ?? 0, traffic: status.traffic ?? 1,
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0,
      mirrorOf: status.mirrorOf, mirrorRunId: status.mirrorRunId, agentUsed: status.agentUsed })
  }
  const chosenShown = patientId != null && filtered.some((p) => p.patientId === patientId)

  /** Opens the typed patient number. "26", "026" and "patient 26" all mean 26. */
  function openTyped() {
    if (runId == null) return
    const raw = query.trim().toUpperCase()
    if (!raw) return
    const id = raw.replace(/^(ED-?|PATIENT\s*)/, '').replace(/^0+(?=\d)/, '')
    const found = patients.find((p) => p.patientId === id)
    if (!found) { setNotFound(`No patient ${id} on this day (yet).`); return }
    setNotFound(null)
    setQuery(found.patientId)
    onPatient(runId, found.patientId)
  }

  return (
    <>
      <section className="card simulation" aria-label="Find a patient">
        <h2>Find a patient journey</h2>
        <div className="simulation-controls journey-filters">
          <CurrentRunSwitch runs={runOptions} status={status} runId={runId} onChange={(id) => { setRunId(id); setJourney(null) }} />
          <label>Priority
            <select value={severity} onChange={(e) => setSeverity(e.target.value as SeverityFilter)}>
              {(Object.keys(SEVERITY_LABEL) as SeverityFilter[]).map((k) => <option key={k} value={k}>{SEVERITY_LABEL[k]}</option>)}
            </select>
          </label>
          <label>Status
            <select value={state} onChange={(e) => setState(e.target.value as StateFilter)}>
              {(Object.keys(STATE_LABEL) as StateFilter[]).map((k) => <option key={k} value={k}>{STATE_LABEL[k]}</option>)}
            </select>
          </label>
          <label className="patient-select">Patient number ({filtered.length} of {patients.length} match the filters)
            <span className="id-entry">
              <input value={query} placeholder="Type a patient number, e.g. 26, then Enter" list="ed-patient-ids"
                     onFocus={() => { choosing.current = true }} onBlur={() => { choosing.current = false }}
                     onChange={(e) => { setQuery(e.target.value); setNotFound(null) }}
                     onKeyDown={(e) => { if (e.key === 'Enter') openTyped() }} />
              <button className="primary" disabled={runId == null || !query.trim()} onClick={openTyped}>Open</button>
            </span>
            <datalist id="ed-patient-ids">
              {filtered.map((p) => <option key={p.patientId} value={p.patientId} label={p.reason ?? undefined} />)}
            </datalist>
          </label>
        </div>
        {notFound && <p className="error small">{notFound}</p>}
        {patientId && !chosenShown && filtered.length > 0 && (
          <p className="muted small">Patient {patientId}, shown below, is outside these filters.</p>
        )}
      </section>

      {journey && patientId ? <JourneyDetail journey={journey} /> : <p className="muted center">Pick a patient to see their journey.</p>}
      <details className="card more-card">
        <summary><h2>Whole-day numbers for this run</h2></summary>
        {metrics && <RunMetricsPanel metrics={metrics} />}
        {runId != null && <Findings token={token} runId={runId} guard={guard} />}
      </details>
    </>
  )
}

function JourneyDetail({ journey: j }: { journey: Journey }) {
  const start = j.arrivedAt.minute
  const end = j.departedAt?.minute ?? start + j.minutesInEdSoFar
  const span = Math.max(1, end - start)
  const pct = (m: number) => `${((m - start) / span) * 100}%`
  return (
    <>
      <section className="card" aria-label="Journey summary">
        <h2>Patient {j.patientId} <span className={`badge outcome-${j.outcome.toLowerCase()}`}>{OUTCOME[j.outcome]}</span>
           <LevelBadge level={j.priorityLevel} />
          <span className="muted small"> · {j.pathwayLabel}</span></h2>
        <p className="verdict">{j.story ?? journeySentence(j)}</p>
        <div className="stats-row">
          <StatCard label={j.lengthOfStayMinutes != null ? 'Total time in the ED' : j.outcome === 'WALKED_OUT' ? 'Time before walking out' : 'Time in the ED so far'}
                    value={minutes(j.lengthOfStayMinutes ?? j.minutesInEdSoFar)} />
          <StatCard label="Wait to see a doctor" value={minutes(j.arrivalToFirstClinicianMinutes)} />
          <StatCard label="Waiting for staff or rooms" value={minutes(j.totalWaitMinutes)} tone={j.totalWaitMinutes > 60 ? 'warn' : undefined} />
          <StatCard label="Waiting for results or a bed" value={minutes(j.totalResultOrBedMinutes)} />
        </div>
        <p className="muted small">Arrived {j.arrivedAt.clock}{j.departedAt ? `, left ${j.departedAt.clock}` : ''}.
          {j.currentStage && <> Now: {j.currentStage}.</>} {j.note}</p>

        <div className="timeline" aria-label="Timeline">
          {j.stages.filter((s) => s.readyAt).map((s) => {
            const ready = s.readyAt!.minute
            const startAt = s.startedAt?.minute ?? end
            const endAt = s.endedAt?.minute ?? end
            return (
              <div key={s.stage} className="timeline-row" title={`${s.label}: ${STATUS_LABEL[s.status]}`}>
                <span className="timeline-label small">{s.label}</span>
                <span className="timeline-track">
                  {startAt > ready && s.kind === 'SERVICE' && (
                    <span className="seg wait" style={{ left: pct(ready), width: `calc(${pct(startAt)} - ${pct(ready)})` }} />
                  )}
                  {s.startedAt && (
                    <span className={`seg ${s.kind === 'DELAY' ? 'delay' : 'service'}`}
                          style={{ left: pct(startAt), width: `max(2px, calc(${pct(endAt)} - ${pct(startAt)}))` }} />
                  )}
                </span>
              </div>
            )
          })}
          <div className="timeline-legend small muted">
            <span><i className="seg wait" /> waiting for staff/room</span>
            <span><i className="seg service" /> being served</span>
            <span><i className="seg delay" /> waiting for results or a bed</span>
            <span>{j.arrivedAt.clock} → {j.departedAt?.clock ?? 'now'}</span>
          </div>
        </div>
      </section>

      <section className="card" aria-label="Next step">
        <h2>Next step</h2>
        <p className={j.next.known ? '' : 'uncertain'}>{j.next.known ? '' : 'Not known yet. '}{j.next.note}</p>
        {j.next.stages.length > 0 && <ul className="small">{j.next.stages.map((s) => <li key={s}>{s}</li>)}</ul>}
      </section>

      <details className="card more-card">
        <summary><h2>Show details: every stage, time per area, log</h2></summary>
        <section className="plain" aria-label="Time per area">
          <h2>Time per area</h2>
          <table className="table">
            <thead><tr><th>Area</th><th className="num">Waiting</th><th className="num">Served</th><th className="num">Results / bed</th><th className="num">Total</th></tr></thead>
            <tbody>
              {j.byArea.map((a) => (
                <tr key={a.area}><td>{a.area}</td><td className="num">{minutes(a.waitMinutes)}</td><td className="num">{minutes(a.serviceMinutes)}</td>
                  <td className="num">{minutes(a.resultOrBedMinutes)}</td>
                  <td className="num"><strong>{minutes(a.waitMinutes + a.serviceMinutes + a.resultOrBedMinutes)}</strong></td></tr>
              ))}
            </tbody>
          </table>
        </section>

      <section className="plain" aria-label="Stages">
        <h2>Every stage</h2>
        <table className="table journey">
          <thead><tr><th>Stage</th><th>Status</th><th>Queued</th><th>Started</th><th>Ended</th><th className="num">Wait</th>
            <th className="num">Duration</th><th>Who / where</th><th>Why it waited</th></tr></thead>
          <tbody>
            {j.stages.map((s) => (
              <tr key={s.stage} className={s.status === 'WAITING' ? 'row-warn' : s.status === 'PENDING' || s.status === 'CANCELLED' ? 'row-muted' : ''}>
                <td>{s.label}<div className="muted small">{s.area}</div></td>
                <td>{STATUS_LABEL[s.status]}{s.status === 'PENDING' && s.prerequisites.length > 0 &&
                  <div className="muted small">after {s.prerequisites.join(', ')}</div>}</td>
                <td>{s.readyAt?.clock ?? '—'}</td><td>{s.startedAt?.clock ?? '—'}</td><td>{s.endedAt?.clock ?? '—'}</td>
                <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.waitMinutes)}</td>
                <td className="num">{minutes(s.serviceMinutes)}</td>
                <td className="small">{[s.staffName ?? s.staffId, s.stationName ?? s.stationId].filter(Boolean).map((x) => <div key={x}>{x}</div>)}
                  {!s.staffId && !s.stationId && (s.kind === 'DELAY' ? 'No staff needed' : '—')}</td>
                <td className="small">{plainReason(s.delayReason)}</td>
              </tr>
            ))}
          </tbody>
        </table>
        {j.events.length > 0 && (
          <ul className="small journey-events">{j.events.map((e, i) => <li key={i}><strong>{e.type.replace(/_/g, ' ').toLowerCase()}</strong> · {plainReason(e.detail)}</li>)}</ul>
        )}
      </section>
      </details>
    </>
  )
}

/** "Patient 5 has been in the ED 381 min; the longest wait was 233 min for reassessment. Both doctors were busy." */
function journeySentence(j: Journey) {
  const total = j.lengthOfStayMinutes ?? j.minutesInEdSoFar
  const head = j.outcome === 'IN_PROGRESS' ? `Patient ${j.patientId} has been in the ED ${minutes(total)}`
    : j.outcome === 'WALKED_OUT' ? `Patient ${j.patientId} waited ${minutes(total)} and walked out`
      : `Patient ${j.patientId} spent ${minutes(total)} in the ED`
  const worst = [...j.stages].filter((s) => s.kind !== 'DELAY' && (s.waitMinutes ?? 0) > 0)
    .sort((a, b) => (b.waitMinutes ?? 0) - (a.waitMinutes ?? 0))[0]
  if (!worst || (worst.waitMinutes ?? 0) < 10) return `${head}, with little waiting.`
  const why = plainReason(worst.delayReason).split(/[:;]/)[0].trim()
  return `${head}. The longest wait was ${minutes(worst.waitMinutes)} for ${worst.label.toLowerCase()}.${why ? ' ' + why + '.' : ''}`
}

/** Engine wording to plain words: "all 2 PHYSICIAN-qualified staff busy" → "Both doctors were busy". */
const ROLE_WORD: Record<string, [string, string]> = {
  PHYSICIAN: ['doctor', 'doctors'], TRIAGE: ['triage nurse', 'triage nurses'], NURSING: ['nurse', 'nurses'],
  RADIOGRAPHY: ['radiographer', 'radiographers'], TRANSPORT: ['porter', 'porters'], REGISTRATION: ['clerk', 'clerks'],
  PHLEBOTOMY: ['lab tech', 'lab techs'],
}
function plainReason(text: string | null | undefined) {
  if (!text) return ''
  return text
    .replace(/all (\d+) ([A-Z_]+)-qualified staff busy/g, (_m, n: string, role: string) => {
      const w = ROLE_WORD[role] ?? [role.toLowerCase(), role.toLowerCase() + 's']
      return n === '1' ? `The only ${w[0]} was busy` : n === '2' ? `Both ${w[1]} were busy` : `All ${n} ${w[1]} were busy`
    })
    .replace(/\b[A-Z]+(?:_[A-Z]+)+\b/g, (m) => m.replace(/_/g, ' ').toLowerCase())
}

function RunMetricsPanel({ metrics: m }: { metrics: MetricsView }) {
  const rows: [string, (x: MetricsView['all']) => ReactNode][] = [
    ['Arrival to triage', (x) => stat(x.arrivalToTriage)],
    ['Arrival to first clinician', (x) => stat(x.arrivalToFirstClinician)],
    ['Length of stay, completed visits', (x) => stat(x.lengthOfStay)],
    ['Completed / walked out / still in the ED', (x) => `${x.counts.completed} / ${x.counts.walkedOut} / ${x.counts.inProgress} of ${x.counts.arrived}`],
  ]
  return (
    <section className="card" aria-label="Run metrics">
      <h2>This run, in simulated minutes <span className="muted small">at {m.at.clock}{m.live ? ' (live)' : ''}</span></h2>
      <table className="table">
        <thead><tr><th /><th>All patients</th>{Object.keys(m.slices).map((k) => <th key={k}>{k}</th>)}</tr></thead>
        <tbody>
          {rows.map(([label, f]) => (
            <tr key={label}><td>{label}</td><td>{f(m.all)}</td>{Object.values(m.slices).map((s, i) => <td key={i} className="small">{f(s)}</td>)}</tr>
          ))}
        </tbody>
      </table>
      <h2 className="spaced">Wait and service per stage</h2>
      <table className="table">
        <thead><tr><th>Stage</th><th>Wait</th><th>Service</th><th className="num">Still waiting</th></tr></thead>
        <tbody>{m.all.stages.map((s) => (
          <tr key={s.stage}><td>{s.label}</td><td className="small">{stat(s.waitMinutes)}</td><td className="small">{stat(s.serviceMinutes)}</td>
            <td className="num">{s.stillWaiting}</td></tr>))}</tbody>
      </table>
      <p className="muted small">Walkouts: {m.all.walkoutRate}. Synthetic targets (not clinical): {m.all.targets.map((t) =>
        `${t.name} > ${t.syntheticMinutes} min: ${t.violations} of ${t.denominator}`).join(', ')}. A median needs 5 values and a p90 20.</p>
    </section>
  )
}

/** Downloads rows as a CSV file Excel opens correctly (UTF-8 with BOM, quoted where needed). */
function downloadCsv(filename: string, header: string[], rows: (string | number | null | undefined)[][]) {
  const cell = (v: string | number | null | undefined) => {
    const t = v == null ? '' : String(v)
    return /[",\n\r]/.test(t) ? `"${t.replace(/"/g, '""')}"` : t
  }
  const text = [header, ...rows].map((r) => r.map(cell).join(',')).join('\r\n')
  const url = URL.createObjectURL(new Blob(['﻿' + text], { type: 'text/csv;charset=utf-8' }))
  const a = document.createElement('a')
  a.href = url
  a.download = filename
  a.click()
  URL.revokeObjectURL(url)
}

// ---------------------------------------------------------------------------------------------- run summary

type SortKey = 'patientId' | 'priorityLevel' | 'outcome' | 'arrived' | 'timeInEdMinutes' | 'waitMinutes' | 'serviceMinutes'
  | 'resultOrBedMinutes' | 'arrivalToTriageMinutes' | 'arrivalToFirstClinicianMinutes'

const SORT_VALUE: Record<SortKey, (r: PatientTotals) => number | string> = {
  patientId: (r) => r.patientId, priorityLevel: (r) => r.priorityLevel, outcome: (r) => OUTCOME[r.outcome],
  arrived: (r) => r.arrivedAt.minute, timeInEdMinutes: (r) => r.timeInEdMinutes, waitMinutes: (r) => r.waitMinutes,
  serviceMinutes: (r) => r.serviceMinutes, resultOrBedMinutes: (r) => r.resultOrBedMinutes,
  arrivalToTriageMinutes: (r) => r.arrivalToTriageMinutes ?? -1,
  arrivalToFirstClinicianMinutes: (r) => r.arrivalToFirstClinicianMinutes ?? -1,
}

/** Totals for one run: waiting, being served, results or bed, per patient, per stage and per area. */
function SummaryView({ token, status, guard, onPatient }: {
  token: string; status: EdStatus | null; guard: Guard; onPatient: (runId: number, patientId: string) => void
}) {
  const [allColumns, setAllColumns] = useState(false)
  const [runs, setRuns] = useState<RunSummary[]>([])
  const [runId, setRunId] = useState<number | null>(Number(location.hash.split('/')[1]) || status?.agentRunId || status?.mirrorRunId || status?.runId || null)
  const [severity, setSeverity] = useState<SeverityFilter>('ALL')
  const [state, setState] = useState<StateFilter>('ALL')
  const [summary, setSummary] = useState<RunSummaryView | null>(null)
  const [sort, setSort] = useState<{ key: SortKey; desc: boolean }>({ key: 'waitMinutes', desc: true })
  const liveRun = status?.running && (status.runId === runId || status.mirrorRunId === runId || status.agentRunId === runId)

  useEffect(() => { guard(() => edApi.runs(token)).then((r) => r && setRuns(r)) }, [guard, token, status?.runId])
  useEffect(() => {
    if (status?.runId && runId == null) setRunId(status.agentRunId??status.mirrorRunId??status.runId)
  }, [runId, status?.runId, status?.mirrorRunId, status?.agentRunId])
  useEffect(() => {
    if (runId == null) return
    const levels = severity === 'ALL' ? [] : SEVERITY_FILTER[severity]
    const outcomes = state === 'ALL' ? [] : STATE_FILTER[state]
    const load = () => guard(() => edApi.summary(token, runId, levels, outcomes)).then((s) => s && setSummary(s))
    load()
    if (!liveRun) return
    const timer = setInterval(load, REFRESH_MS * 2)
    return () => clearInterval(timer)
  }, [guard, token, runId, severity, state, liveRun])

  const runOptions = [...runs]
  if (status?.runId && !runs.some((r) => r.id === status.runId)) {
    runOptions.unshift({ id: status.runId, mode: 'LIVE', comparisonId: null, seed: status.seed ?? 0, traffic: status.traffic ?? 1,
      policy: status.policy!, status: 'RUNNING', startedAt: '', stoppedAt: null, patients: 0,
      mirrorOf: status.mirrorOf, mirrorRunId: status.mirrorRunId, agentUsed: status.agentUsed })
  }
  const rows = summary ? [...summary.rows].sort((a, b) => {
    const x = SORT_VALUE[sort.key](a), y = SORT_VALUE[sort.key](b)
    const c = typeof x === 'number' && typeof y === 'number' ? x - y : String(x).localeCompare(String(y))
    return sort.desc ? -c : c
  }) : []
  if(location.hash==='#exports')return <section className="card">
    <h2>Download a run as CSV</h2><p>Choose a simulation, then select the level of detail.</p>
    <CurrentRunSwitch runs={runOptions} status={status} runId={runId} onChange={id=>{setSummary(null);setRunId(id)}}/>
    {summary?<div className="export-buttons">{(['patients','stages','areas'] as const).map(kind=>
      <button key={kind} onClick={()=>exportCsv(kind)}>Download {kind}</button>)}</div>:<p>{runId?'Loading data…':'Select a run to export.'}</p>}
  </section>
  const th = (key: SortKey, label: string, num = true) => (
    <th className={`${num ? 'num' : ''} sortable`} onClick={() => setSort({ key, desc: sort.key === key ? !sort.desc : num })}>
      {label}{sort.key === key ? (sort.desc ? ' ▼' : ' ▲') : ''}
    </th>
  )
  return (
    <>
      <section className="card simulation" aria-label="Summary filters">
        <h2>Run summary {summary && <span className="muted small">at {summary.at.clock}{liveRun ? ' (live, updating)' : ''}</span>}</h2>
        <div className="simulation-controls journey-filters">
          <CurrentRunSwitch runs={runOptions} status={status} runId={runId} onChange={setRunId} />
          <label>Priority
            <select value={severity} onChange={(e) => setSeverity(e.target.value as SeverityFilter)}>
              {(Object.keys(SEVERITY_LABEL) as SeverityFilter[]).map((k) => <option key={k} value={k}>{SEVERITY_LABEL[k]}</option>)}
            </select>
          </label>
          <label>Status
            <select value={state} onChange={(e) => setState(e.target.value as StateFilter)}>
              {(Object.keys(STATE_LABEL) as StateFilter[]).map((k) => <option key={k} value={k}>{STATE_LABEL[k]}</option>)}
            </select>
          </label>
        </div>
      </section>

      {!summary ? <p className="muted center">{runId ? 'Loading…' : 'Start an ED run first.'}</p> : summary.patients === 0
        ? <p className="muted center">No patient matches these filters.</p> : (
        <>
          {runId && <QueueTrend id={runId}/>}
          <WaitChart data={summary}/>
          <div className="stats-row">
            <StatCard label="Patients" value={summary.patients}
                      hint={`${summary.completed} completed · ${summary.walkedOut} walked out · ${summary.stillInEd} still in the ED`} />
            <StatCard label="Average time in the ED" value={minutes(summary.averageTimeInEdMinutes)} />
            <StatCard label="Average wait for staff or rooms" value={minutes(summary.averageWaitMinutes)}
                      tone={(summary.averageWaitMinutes ?? 0) > 30 ? 'warn' : undefined} />
            <StatCard label="Walked out" value={summary.walkedOut} tone={summary.walkedOut ? 'warn' : undefined} />
          </div>
          <p className="verdict center">{longestWaits(summary.stages)}</p>

          <details className="card more-card">
            <summary><h2>Show details: per stage and per area</h2></summary>
          <div className="stack">
            <section className="plain" aria-label="Per stage">
              <h2>Per stage</h2>
              <table className="table">
                <thead><tr><th>Stage</th><th className="num">Patients</th><th className="num">Total wait</th><th className="num">Avg wait</th>
                  <th className="num">Longest wait</th><th className="num">Total service</th><th className="num">Avg service</th>
                  <th className="num">Waiting now</th></tr></thead>
                <tbody>
                  {summary.stages.map((s) => (
                    <tr key={s.stage}>
                      <td>{s.label}<div className="muted small">{s.area}{s.kind === 'DELAY' ? ' · results or bed, no staff' : ''}</div></td>
                      <td className="num">{s.patients}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.totalWaitMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.averageWaitMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : minutes(s.longestWaitMinutes)}</td>
                      <td className="num">{minutes(s.totalServiceMinutes)}</td>
                      <td className="num">{minutes(s.averageServiceMinutes)}</td>
                      <td className="num">{s.kind === 'DELAY' ? '—' : s.waitingNow}</td>
                    </tr>
                  ))}
                </tbody>
              </table>
            </section>
            <section className="plain" aria-label="Per area">
              <h2>Per area</h2>
              <table className="table">
                <thead><tr><th>Area</th><th className="num">Patients</th><th className="num">Waiting</th><th className="num">Served</th>
                  <th className="num">Results / bed</th><th className="num">Total</th></tr></thead>
                <tbody>
                  {summary.areas.map((a) => (
                    <tr key={a.area}><td>{a.area}</td><td className="num">{a.patients}</td><td className="num">{minutes(a.waitMinutes)}</td>
                      <td className="num">{minutes(a.serviceMinutes)}</td><td className="num">{minutes(a.resultOrBedMinutes)}</td>
                      <td className="num"><strong>{minutes(a.waitMinutes + a.serviceMinutes + a.resultOrBedMinutes)}</strong></td></tr>
                  ))}
                </tbody>
              </table>
            </section>
          </div>
          </details>

          <details className="card"><summary>Individual patient outcomes</summary>
            <h2>Every patient: what happened <span className="muted small">click a column to sort · click an ID for the full journey</span></h2>
            <label className="inline small"><input type="checkbox" checked={allColumns} onChange={(e) => setAllColumns(e.target.checked)} />
              {' '}Show every time column</label>
            <div className="table-scroll">
              <table className="table patient-stories">
                <thead><tr>
                  {th('patientId', 'Patient', false)}<th>Came in with</th>{th('priorityLevel', 'Priority', false)}{th('outcome', 'Status', false)}
                  {allColumns && <>{th('arrived', 'Arrived', false)}<th>Left</th></>}
                  {th('timeInEdMinutes', 'Time in ED')}{th('waitMinutes', 'Waiting')}
                  {allColumns ? <>{th('serviceMinutes', 'Served')}
                    {th('resultOrBedMinutes', 'Results / bed')}{th('arrivalToTriageMinutes', 'To triage')}
                    {th('arrivalToFirstClinicianMinutes', 'To first clinician')}</> : <th>What happened</th>}
                </tr></thead>
                <tbody>
                  {rows.map((r) => (
                    <tr key={r.patientId}>
                      <td><button className="link" onClick={() => runId != null && onPatient(runId, r.patientId)}>{r.patientId}</button></td>
                      <td className="small">{r.reason ?? '—'}</td>
                      <td><LevelBadge level={r.priorityLevel} /></td>
                      <td className="small">{OUTCOME[r.outcome]}{r.stillInEd && r.currentStage ? <div className="muted">{r.currentStage}</div> : null}</td>
                      {allColumns && <><td>{r.arrivedAt.clock}</td><td>{r.departedAt?.clock ?? '—'}</td></>}
                      <td className="num">{minutes(r.timeInEdMinutes)}{r.stillInEd ? ' so far' : ''}</td>
                      <td className="num">{minutes(r.waitMinutes)}</td>
                      {allColumns ? <>
                        <td className="num">{minutes(r.serviceMinutes)}</td>
                        <td className="num">{minutes(r.resultOrBedMinutes)}</td>
                        <td className="num">{minutes(r.arrivalToTriageMinutes)}</td>
                        <td className="num">{minutes(r.arrivalToFirstClinicianMinutes)}</td>
                      </> : <td className="small story">{r.story}</td>}
                    </tr>
                  ))}
                </tbody>
              </table>
            </div>
            <div className="export-buttons">
              <span className="muted small">Download as CSV (synthetic data, with the filters above):</span>
              <button onClick={() => exportCsv('patients')}>Per patient</button>
              <button onClick={() => exportCsv('stages')}>Per stage</button>
              <button onClick={() => exportCsv('areas')}>Per area</button>
            </div>
          </details>
          <p className="muted small">{summary.note}</p>
        </>
      )}
    </>
  )

  function exportCsv(kind: 'patients' | 'stages' | 'areas') {
    if (!summary || runId == null) return
    const run = runOptions.find((r) => r.id === runId)
    const context = [runId, run?.seed ?? '', run?.traffic ?? '', run ? policyLabel(run.policy) : '', summary.at.clock,
      SEVERITY_LABEL[severity], STATE_LABEL[state]]
    const contextHeader = ['run_id', 'seed', 'traffic', 'policy', 'simulated_time', 'severity_filter', 'status_filter']
    const name = `ed-run-${runId}-${kind}-${summary.at.clock.replace(':', '')}.csv`
    if (kind === 'patients') {
      downloadCsv(name, [...contextHeader, 'patient_id', 'priority_level', 'status', 'current_stage', 'arrived', 'left',
        'time_in_ed_min', 'still_in_ed', 'waiting_min', 'served_min', 'results_or_bed_min', 'arrival_to_triage_min',
        'arrival_to_first_clinician_min', 'what_happened'],
      rows.map((r) => [...context, r.patientId, r.priorityLevel, OUTCOME[r.outcome], r.currentStage, r.arrivedAt.clock,
        r.departedAt?.clock, r.timeInEdMinutes, r.stillInEd ? 'yes' : 'no', r.waitMinutes, r.serviceMinutes,
        r.resultOrBedMinutes, r.arrivalToTriageMinutes, r.arrivalToFirstClinicianMinutes, r.story]))
    } else if (kind === 'stages') {
      downloadCsv(name, [...contextHeader, 'stage', 'area', 'kind', 'patients', 'total_wait_min', 'avg_wait_min',
        'longest_wait_min', 'total_service_min', 'avg_service_min', 'waiting_now'],
      summary.stages.map((st) => [...context, st.label, st.area, st.kind === 'DELAY' ? 'results or bed (no staff)' : 'service',
        st.patients, st.kind === 'DELAY' ? '' : st.totalWaitMinutes, st.kind === 'DELAY' ? '' : st.averageWaitMinutes,
        st.kind === 'DELAY' ? '' : st.longestWaitMinutes, st.totalServiceMinutes, st.averageServiceMinutes,
        st.kind === 'DELAY' ? '' : st.waitingNow]))
    } else {
      downloadCsv(name, [...contextHeader, 'area', 'patients', 'waiting_min', 'served_min', 'results_or_bed_min', 'total_min'],
        summary.areas.map((ar) => [...context, ar.area, ar.patients, ar.waitMinutes, ar.serviceMinutes, ar.resultOrBedMinutes,
          ar.waitMinutes + ar.serviceMinutes + ar.resultOrBedMinutes]))
    }
  }
}

// ---------------------------------------------------------------------------------------------- two runs

/** "Longest waits: First clinician assessment (avg 23 min, 10 waiting now), X-ray (avg 38 min)." */
function longestWaits(stages: { label: string; kind: string; averageWaitMinutes: number | null; waitingNow: number }[]) {
  const top = stages.filter((s) => s.kind !== 'DELAY' && (s.averageWaitMinutes ?? 0) >= 5)
    .sort((a, b) => (b.averageWaitMinutes ?? 0) - (a.averageWaitMinutes ?? 0)).slice(0, 3)
  if (top.length === 0) return 'No stage had a real wait.'
  return 'Longest waits: ' + top.map((s) => `${s.label} (avg ${minutes(s.averageWaitMinutes)}${s.waitingNow ? `, ${s.waitingNow} waiting now` : ''})`).join(', ') + '.'
}

function CurrentRunSwitch({ status,runId,onChange,runs }:{status:EdStatus|null;runId:number|null;onChange:(id:number)=>void;runs:RunSummary[]}) {
  const options = new Map<number,string>()
  const current=status?.mirrorRunId??status?.runId
  if(current) options.set(current,'Without AI · #'+current)
  if(status?.agentRunId) options.set(status.agentRunId,'With AI · #'+status.agentRunId)
  for(const day of runs){
    if(day.mode!=='LIVE'||day.mirrorOf||day.id===status?.runId)continue
    const baseline=day.mirrorRunId??day.id
    const date=new Date(day.startedAt).toLocaleString()
    options.set(baseline,date+' · Without AI · #'+baseline)
    const actor=day.mirrorRunId&&runs.find(r=>r.mirrorOf===day.id&&r.id!==baseline)
    if(actor) options.set(actor.id,date+' · With AI · #'+actor.id)
  }
  if(runId && !options.has(runId)) options.set(runId,'Run #'+runId)
  return <label>Current or saved run<select value={runId??''} onChange={e=>onChange(Number(e.target.value))}>
    {!runId && <option value="" disabled>Select a run</option>}
    {[...options].map(([id,label])=><option value={id} key={id}>{label}</option>)}
  </select></label>
}

const TRAFFIC_CHOICES: [number, string][] = [[1.0, 'Normal day'], [1.4, 'Busy day'], [1.8, 'Very busy day']]

function LiveDecisions({ token, runId, status, running, onPatient }: {
  token: string; runId: number; status: EdStatus | null; running: boolean
  onPatient: (run: number, patient: string) => void
}) {
  const separate = status?.agentRunId
  const [feed, setFeed] = useState<{agent: AgentStatus; rules: EdEvent[]; model: EdEvent[]} | null>(null)
  const [failed, setFailed] = useState(false)
  const [mode, setMode] = useState<'All' | 'Rules' | 'Model'>('All')
  useEffect(() => {
    let live = true
    let timer: ReturnType<typeof setTimeout>
    async function refresh() {
      try {
        const [agent, events, other] = await Promise.all([
          edApi.agent(token),
          edApi.events(token, runId, [...new Set([...AI_EVENT_TYPES, ...AGENT_EVENT_TYPES])], 100),
          separate ? edApi.events(token, separate, AGENT_EVENT_TYPES, 50) : Promise.resolve(null),
        ])
        if (!live) return
        setFeed({agent, rules: events.filter(e => e.actor === 'SMART_ORDER' || e.actor === 'ADVISOR'),
          model: (other ?? events).filter(e => e.actor === 'AGENT')})
        setFailed(false)
      } catch { if (live) setFailed(true) }
      finally { if (live && running) timer = setTimeout(refresh, REFRESH_MS * 2) }
    }
    refresh()
    return () => { live = false; clearTimeout(timer) }
  }, [token, runId, separate, running])
  const agent = feed?.agent
  const modelState = !running ? 'Run ended' : !agent ? 'Checking…' : agent.thinking ? 'Analyzing' :
    !agent.on ? 'Off' : agent.mode === 'ACTOR' ? 'Acting' : 'Advising'
  const rows = [...(mode === 'Model' ? [] : feed?.rules ?? []), ...(mode === 'Rules' ? [] : feed?.model ?? [])]
    .sort((a,b) => b.minute - a.minute)
  return <section className="card activity-stream" id="live-decisions" tabIndex={-1}>
    <div className="board-heading"><h2><Icon name="ai" />Decision feed</h2><a href="#ed">Simulation</a></div>
    <div className="model-line"><strong>AI model</strong><span>{failed ? 'Status unavailable' : modelState}</span></div>
    <div className="stream-filter" role="group" aria-label="Filter decisions">
      {(['All','Rules','Model'] as const).map(m => <button key={m} aria-pressed={mode === m} onClick={() => setMode(m)}>{m}</button>)}
    </div>
    {failed && <p role="status" className="error">Could not refresh decisions. Entries may be out of date.</p>}
    {!feed && !failed && <p>Loading decisions…</p>}
    {feed && !rows.length && <p className="muted">{mode === 'Model' ? 'No model activity recorded in recent events.' : 'No recent decisions to show.'}</p>}
    <ol className="stream-list">{rows.slice(0, 12).map((e,i) => {
      const model = e.actor === 'AGENT'
      const wake = e.type === 'AGENT_WAKE' && wakeParts(e.detail ?? '')
      const title = ({ ROUTED:'Test order', PRIORITY_RAISED:'Queue priority', PAGE_SENT:'Doctor paged',
        PAGE_ESCALATED:'Page escalated', AGENT_WAKE:'Model review', FOCUS_ENDED:'Assignment ended' } as Record<string,string>)[e.type]
        ?? DECISION_LABEL[e.type] ?? e.type
      return <li key={i} className={model ? 'from-model' : ''}>
        <div><b>{model ? 'AI agent' : 'Rule'}</b><strong>{title}</strong><time>{clockOf(status,e.minute)}</time></div>
        <p>{wake ? wake.why + ' — ' + wake.said : aiSentence(e)}</p>
        <details className="decision-detail"><summary>Decision details</summary>
          <p>Source: {model ? 'Language model' : 'Automatic rule'} · Run #{model && separate ? separate : runId}</p>
          {e.stage && <p>Stage: {e.stage.replaceAll('_',' ').toLowerCase()}</p>}
          {e.resourceId && <p>Resource: {e.resourceId}</p>}
          <p>{e.type==='SUGGESTION'?'Recommendation only. No change was applied.':e.type==='ACTION_REJECTED'||e.type==='SUGGESTION_BLOCKED'?'Blocked by validation.':e.type==='AGENT_WAKE'?'Review logged. Check the activity list for any resulting action.':'Recorded event. Check results in History to assess the overall effect.'}</p>
          {wake && <p>{wake.calls} tool calls · USD {wake.cost}</p>}
        </details>
        {e.patientId && <button className="link" onClick={() => onPatient(model && separate ? separate : runId,e.patientId!)}>Patient {e.patientId} →</button>}
      </li>
    })}</ol>
  </section>
}
