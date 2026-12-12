// Typed client for the clinic-app API. Same origin in the Docker image; proxied by Vite in dev.

export type Role = 'CLINIC_MANAGER' | 'RECEPTION' | 'MEDICAL_STAFF'
export type DepartmentStatus = 'NORMAL' | 'WARNING' | 'OVERLOADED' | 'CRITICAL'
export type RoomStatus = 'AVAILABLE' | 'OCCUPIED' | 'INACTIVE' | 'MAINTENANCE'
export type AlertSeverity = 'INFO' | 'WARNING' | 'CRITICAL'

export interface Session {
  token: string
  expiresAt: string
  email: string
  displayName: string
  role: Role
}

export interface Room { id: number; departmentId: number; name: string; status: RoomStatus }
export interface Doctor { id: number; departmentId: number; name: string; available: boolean; maxConcurrentPatients: number }
export interface Medication { id: number; name: string; stock: number; threshold: number; belowThreshold: boolean }
export interface Alert {
  id: number; type: string; severity: AlertSeverity; departmentId: number | null; message: string
  active: boolean; createdBy: 'AI' | 'USER' | 'SYSTEM'; createdAt: string; resolvedAt: string | null
}
export interface DepartmentState {
  id: number; name: string; status: DepartmentStatus; maxQueue: number
  waitingCount: number; inTreatmentCount: number; avgWaitMinutes: number; maxWaitMinutes: number
  roomsAvailable: number; roomsOccupied: number; roomsInactive: number; roomsMaintenance: number
  doctorsAvailable: number; doctorsTotal: number; rooms: Room[]; doctors: Doctor[]
}
export interface ClinicState {
  generatedAt: string; departments: DepartmentState[]; medications: Medication[]; activeAlerts: Alert[]
}
export interface StaffAccount {
  id: number; email: string; displayName: string; role: Role; active: boolean; createdAt: string
}

export type Scenario = 'NORMAL' | 'WAR' | 'COVID' | 'STAFF_SHORTAGE' | 'MEDICATION_SHORTAGE' | 'DISASTER'

export interface SimulationStatus {
  runId: number | null; running: boolean; autoTick: boolean; scenario: Scenario | null; seed: number | null
  tick: number; maxTicks: number | null; minutesPerTick: number | null; tickIntervalSeconds: number | null
  simDay: number; simClock: string | null; simNow: string | null
  startedAt: string | null; stoppedAt: string | null; stopReason: 'STOPPED' | 'COMPLETED' | 'INTERRUPTED' | 'ERROR' | null
  /** Null once the run has stopped. */
  trafficMultiplier: number | null
  /** Simulated minutes per real minute (1 = real time); null once the run has stopped. */
  speed: number | null
  massCasualty: { manual: boolean; startedClock: string; endsClock: string } | null
}

export type FlowEventType = 'ARRIVED' | 'TREATMENT_STARTED' | 'TREATED' | 'WALKED_OUT'
export interface FlowCounts { arrived: number; treatmentStarted: number; treated: number; walkedOut: number }
export interface FlowEvent {
  at: string; simClock: string; type: FlowEventType; patientId: number; departmentId: number
  department: string; urgency: 'LOW' | 'MEDIUM' | 'HIGH'; waitedMinutes: number | null
}
export interface Activity {
  runId: number | null; simClock: string | null; minutes: number
  departments: { departmentId: number; name: string; counts: FlowCounts }[]
  total: FlowCounts; events: FlowEvent[]
}

export interface ScenarioInfo { label: string; description: string; defaultTraffic: number }

export const SCENARIOS: Record<Scenario, ScenarioInfo> = {
  NORMAL: {
    label: 'Regular day',
    description: 'Arrivals at Rambam\'s 2022 daily average (≈373 a day across the four departments). Busy late morning, quiet at night.',
    defaultTraffic: 1,
  },
  WAR: {
    label: 'War',
    description: 'As measured in Israel since Oct 2023: about 13% fewer arrivals (20% fewer children), more urgent cases, and 1–2 mass-casualty events a day that flood Emergency and Orthopedics for 1–2 hours.',
    defaultTraffic: 1,
  },
  COVID: {
    label: 'COVID-19 lockdown',
    description: 'As measured in Israel in 2020: about 18% fewer arrivals, 45% fewer children, fewer injuries. Assumed: one doctor per department in isolation and 30% longer treatments.',
    defaultTraffic: 1,
  },
  STAFF_SHORTAGE: {
    label: 'Staff shortage',
    description: 'One doctor per department is off for the whole run.',
    defaultTraffic: 1,
  },
  MEDICATION_SHORTAGE: {
    label: 'Medication shortage',
    description: 'Every medication starts just above its threshold, so shortages come within hours.',
    defaultTraffic: 1,
  },
  DISASTER: {
    label: 'Disaster',
    description: 'Staff and medication shortages together, starting at 4× traffic. The clinic collapses.',
    defaultTraffic: 4,
  },
}

/** Label for a scenario name, including names from older runs that no longer exist (e.g. RUSH). */
export function scenarioLabel(name: string | null): string {
  if (!name) return ''
  return SCENARIOS[name as Scenario]?.label ?? name.charAt(0) + name.slice(1).toLowerCase().replace(/_/g, ' ')
}

export const ROLE_LABELS: Record<Role, string> = {
  CLINIC_MANAGER: 'Clinic manager',
  RECEPTION: 'Reception',
  MEDICAL_STAFF: 'Medical staff',
}

/** Thrown for any non-2xx answer; `status` 401 means the session is over. */
export class ApiError extends Error {
  constructor(public status: number, message: string) {
    super(message)
  }
}

export async function request<T>(path: string, init: RequestInit = {}, token?: string): Promise<T> {
  const headers = new Headers(init.headers)
  if (init.body) headers.set('Content-Type', 'application/json')
  if (token) headers.set('Authorization', `Bearer ${token}`)
  const response = await fetch(path, { ...init, headers })
  if (!response.ok) {
    let message = response.statusText || `HTTP ${response.status}`
    try {
      const body = await response.json()
      message = body.detail || body.message || body.title || message
    } catch {
      // not JSON; keep the status text
    }
    throw new ApiError(response.status, message)
  }
  if (response.status === 204) return undefined as T
  return response.json() as Promise<T>
}

export const api = {
  login: (email: string, password: string) =>
    request<Session>('/api/auth/login', { method: 'POST', body: JSON.stringify({ email, password }) }),
  clinicState: (token: string) => request<ClinicState>('/api/clinic/state', {}, token),
  listStaff: (token: string) => request<StaffAccount[]>('/api/users', {}, token),
  createStaff: (token: string, body: { email: string; displayName: string; password: string; role: Role }) =>
    request<StaffAccount>('/api/users', { method: 'POST', body: JSON.stringify(body) }, token),
  updateStaff: (token: string, id: number,
                body: Partial<{ displayName: string; role: Role; active: boolean; password: string }>) =>
    request<StaffAccount>(`/api/users/${id}`, { method: 'PATCH', body: JSON.stringify(body) }, token),
  activity: (token: string, minutes = 60, limit = 40) =>
    request<Activity>(`/api/clinic/activity?minutes=${minutes}&limit=${limit}`, {}, token),
  simulationStatus: (token: string) => request<SimulationStatus>('/api/simulation/status', {}, token),
  startSimulation: (token: string,
                    body: { scenario: Scenario; seed?: number; speed?: number; trafficMultiplier?: number }) =>
    request<SimulationStatus>('/api/simulation/start', { method: 'POST', body: JSON.stringify(body) }, token),
  setTraffic: (token: string, multiplier: number) =>
    request<SimulationStatus>('/api/simulation/traffic', { method: 'PUT', body: JSON.stringify({ multiplier }) }, token),
  setSpeed: (token: string, speed: number) =>
    request<SimulationStatus>('/api/simulation/speed', { method: 'PUT', body: JSON.stringify({ speed }) }, token),
  triggerMassCasualty: (token: string) =>
    request<SimulationStatus>('/api/simulation/mass-casualty', { method: 'POST' }, token),
  stopSimulation: (token: string) => request<SimulationStatus>('/api/simulation/stop', { method: 'POST' }, token),
  changeOwnPassword: (token: string, currentPassword: string, newPassword: string) =>
    request<void>('/api/auth/password', { method: 'POST', body: JSON.stringify({ currentPassword, newPassword }) }, token),
}
