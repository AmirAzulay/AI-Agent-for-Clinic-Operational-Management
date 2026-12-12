import { useState } from 'react'
import { api, ApiError, SCENARIOS, scenarioLabel, type Scenario, type SimulationStatus } from './api'
import RunControls, { type StartValues } from './RunControls'

const SCENARIO_KEYS = Object.keys(SCENARIOS) as Scenario[]
const STOP_REASON: Record<NonNullable<SimulationStatus['stopReason']>, string> = {
  STOPPED: 'stopped',
  COMPLETED: 'finished its day',
  INTERRUPTED: 'interrupted by a server restart',
  ERROR: 'stopped after an error',
}

/** One line for the header of every tab: running or not, clock, scenario, traffic, mass-casualty event. */
export function SimulationPill({ status, onClick }: { status: SimulationStatus | null; onClick: () => void }) {
  const running = status?.running ?? false
  return (
    <button className="sim-pill" onClick={onClick} title="Open the Simulation tab">
      <span className={`dot ${running ? 'dot-live' : ''}`} aria-hidden />
      {status?.runId ? (
        <span>
          {running ? `Clinic simulation: day ${status.simDay}, ${status.simClock}` : 'Clinic simulation stopped'}
          {running && <> · {scenarioLabel(status.scenario)} · {formatX(status.speed)} speed · {formatX(status.trafficMultiplier)} traffic</>}
        </span>
      ) : <span>No clinic simulation</span>}
      {status?.massCasualty && <span className="badge severity-critical">Mass-casualty event</span>}
    </button>
  )
}

function formatX(value: number | null) {
  return value == null ? '' : `${Number.isInteger(value) ? value : value.toFixed(1)}×`
}

/** Status, scenario, traffic bar and mass-casualty button. Controls for the clinic manager only. */
export default function SimulationView({ token, status, isManager, onChange, onUnauthorized }: {
  token: string
  status: SimulationStatus | null
  isManager: boolean
  onChange: () => void
  onUnauthorized: () => void
}) {
  const [scenario, setScenario] = useState<Scenario>('NORMAL')
  const [start, setStart] = useState<StartValues>({ traffic: 1, speed: 1 })
  const [seed, setSeed] = useState('')
  const [busy, setBusy] = useState(false)
  const [error, setError] = useState<string | null>(null)

  const running = status?.running ?? false

  async function run(action: () => Promise<unknown>) {
    setBusy(true)
    setError(null)
    try {
      await action()
      onChange()
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) onUnauthorized()
      else setError(e instanceof Error ? e.message : String(e))
    } finally {
      setBusy(false)
    }
  }

  function chooseScenario(next: Scenario) {
    setScenario(next)
    setStart({ ...start, traffic: SCENARIOS[next].defaultTraffic })
  }

  const progress = status?.maxTicks ? Math.min(100, Math.round((status.tick / status.maxTicks) * 100)) : 0
  const shown = running && status?.scenario ? (status.scenario as Scenario) : scenario
  const info = SCENARIOS[shown]

  return (
    <>
      <section className="card simulation" aria-label="Simulation status">
        <div className="simulation-status">
          <span className={`dot ${running ? 'dot-live' : ''}`} aria-hidden />
          {status?.runId ? (
            <span>
              <strong>{running ? 'Simulation running' : `Simulation ${STOP_REASON[status.stopReason ?? 'STOPPED']}`}</strong>
              {' · '}Day {status.simDay}, {status.simClock}
              {' · '}{scenarioLabel(status.scenario)}
              {running && <> · {formatX(status.speed)} speed · {formatX(status.trafficMultiplier)} traffic</>}
              <span className="muted small"> · seed {status.seed} · run #{status.runId}</span>
            </span>
          ) : (
            <span><strong>No simulation yet.</strong> <span className="muted">The clinic is empty until a run starts.</span></span>
          )}
        </div>
        {status?.runId && status.maxTicks ? (
          <div className="bar thin" title={`${status.tick} of ${status.maxTicks} simulated minutes`}>
            <div className="bar-fill" style={{ width: `${progress}%` }} />
          </div>
        ) : null}
        {status?.massCasualty && (
          <p className="mass-casualty">
            <strong>Mass-casualty event</strong> since {status.massCasualty.startedClock}
            {status.massCasualty.manual ? ' (started by the clinic manager)' : ' (War scenario)'}:
            Emergency and Orthopedics flooded with injured patients until about {status.massCasualty.endsClock}.
          </p>
        )}
      </section>

      <section className="card simulation" aria-label="Speed and traffic">
        <h2>Speed and traffic</h2>
        <RunControls token={token} status={status} isManager={isManager} start={start} onStart={setStart}
                     onChange={onChange} onUnauthorized={onUnauthorized} />
        <p className="muted small">
          Speed: 1× is real time, and the simulated clock starts at the real time of day, so a regular day at 1× runs
          alongside the real one. Traffic: 1× is Rambam Health Care Campus's 2022 average day, about 373 emergency
          visits (292 adults, 81 children), busiest late morning. Both can be changed while the simulation runs, here
          or on the Overview. Mass-casualty events come on top of traffic and are not scaled by it.
        </p>
        {isManager && running && (
          <div>
            <button className="danger" disabled={busy || !!status?.massCasualty}
                    onClick={() => run(() => api.triggerMassCasualty(token))}>
              Start a mass-casualty event now
            </button>
            <span className="muted small"> Floods Emergency (up to 6×) and Orthopedics (4×) for about two simulated hours, mostly urgent patients.</span>
          </div>
        )}
      </section>

      <section className="card simulation" aria-label="Scenario">
        <h2>Scenario</h2>
        {isManager && !running ? (
          <div className="simulation-controls">
            <label>Scenario
              <select value={scenario} onChange={(e) => chooseScenario(e.target.value as Scenario)}>
                {SCENARIO_KEYS.map((s) => <option key={s} value={s}>{SCENARIOS[s].label}</option>)}
              </select>
            </label>
            <label>Seed (optional)
              <input inputMode="numeric" placeholder="random" value={seed}
                     onChange={(e) => setSeed(e.target.value.replace(/[^0-9]/g, ''))} />
            </label>
            <button className="primary" disabled={busy} onClick={() => run(() => api.startSimulation(token, {
              scenario, speed: start.speed, trafficMultiplier: start.traffic, ...(seed ? { seed: Number(seed) } : {}),
            }))}>
              Start simulation
            </button>
          </div>
        ) : null}
        {info && <p><strong>{info.label}.</strong> {info.description}</p>}
        {isManager && running && (
          <button className="danger" disabled={busy} onClick={() => run(() => api.stopSimulation(token))}>Stop simulation</button>
        )}
        {isManager && !running && <p className="muted small">Starting a run resets the clinic: patients cleared, rooms, doctors and stock back to their starting values.</p>}
        {!isManager && <p className="muted small">Only the clinic manager can start or stop the simulation.</p>}
        {error && <p className="error">{error}</p>}
      </section>

      <section className="card sources">
        <h2>Where the numbers come from</h2>
        <ul className="small">
          <li>Regular day: Rambam 2022, 106,641 adult emergency patients and 29,550 pediatric emergency visits (AFORAM, "Rambam HCC 2022 in numbers").</li>
          <li>War: adult visits −13.5%, children −19.5%, more level 1–3 cases at a Gaza-border hospital, Oct 2023 – Nov 2024 (BMC Emergency Medicine, 2026); Clalit, first month of the war: general ED −12%, pediatric −30%.</li>
          <li>COVID-19: Sheba ED visits −18.5%, March–October 2020; Shaare Zedek pediatric ED −45%, March–April 2020.</li>
          <li>Mass-casualty size and timing, doctors in isolation and longer COVID treatments are assumptions, not measured values.</li>
        </ul>
      </section>
    </>
  )
}
