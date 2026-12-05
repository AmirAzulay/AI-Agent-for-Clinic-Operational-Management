import { useCallback, useEffect, useState } from 'react'
import { api, ApiError, type Activity, type ClinicState, type SimulationStatus } from './api'

const REFRESH_MS = 3000

export interface ClinicData {
  state: ClinicState | null
  simulation: SimulationStatus | null
  /** The last simulated hour: per-department counts and the newest events. */
  activity: Activity | null
  error: string | null
  updatedAt: Date | null
  reload: () => void
}

/** Polls the clinic state, simulation status and patient flow every few seconds, for every tab. */
export function useClinicData(token: string, onUnauthorized: () => void): ClinicData {
  const [state, setState] = useState<ClinicState | null>(null)
  const [simulation, setSimulation] = useState<SimulationStatus | null>(null)
  const [activity, setActivity] = useState<Activity | null>(null)
  const [error, setError] = useState<string | null>(null)
  const [updatedAt, setUpdatedAt] = useState<Date | null>(null)

  const load = useCallback(async () => {
    try {
      const [clinic, sim, flow] = await Promise.all(
        [api.clinicState(token), api.simulationStatus(token), api.activity(token, 60, 200)])
      setState(clinic)
      setSimulation(sim)
      setActivity(flow)
      setUpdatedAt(new Date())
      setError(null)
    } catch (e) {
      if (e instanceof ApiError && e.status === 401) {
        onUnauthorized()
        return
      }
      setError('Lost connection to the server; retrying…')
    }
  }, [token, onUnauthorized])

  useEffect(() => {
    load()
    const timer = setInterval(load, REFRESH_MS)
    return () => clearInterval(timer)
  }, [load])

  return { state, simulation, activity, error, updatedAt, reload: load }
}
