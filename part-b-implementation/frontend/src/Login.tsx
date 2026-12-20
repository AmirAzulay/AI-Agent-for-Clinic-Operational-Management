import { useEffect, useRef, useState, type FormEvent } from 'react'
import { api, ApiError, type Session } from './api'

export default function Login({ onLogin, destination }: { destination:string; onLogin: (session: Session) => void }) {
  const dialog=useRef<HTMLDialogElement>(null)
  useEffect(()=>{
    const el=dialog.current!
    el.showModal()
    return ()=>el.close()
  },[])
  const cancel=()=>{location.hash='overview'}
  const [email, setEmail] = useState('')
  const [password, setPassword] = useState('')
  const [error, setError] = useState<string | null>(null)
  const [visible, setVisible] = useState(false)
  const [busy, setBusy] = useState(false)

  async function submit(event: FormEvent) {
    event.preventDefault()
    setBusy(true)
    setError(null)
    try {
      onLogin(await api.login(email, password))
    } catch (e) {
      setError(e instanceof ApiError && e.status === 401
        ? 'Wrong email or password.'
        : 'Cannot reach the server. If it was asleep, wait a minute and try again.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <dialog className="sign-in" ref={dialog} aria-labelledby="login-title" onCancel={cancel}>
      <form className="card login-card" onSubmit={submit}>
        <h2 id="login-title">Sign in to continue</h2>
        <p className="muted">Your {destination} will open after sign-in.</p>
        <label>
          Email
          <input type="email" placeholder="name@clinic.local" autoComplete="username" value={email} required autoFocus
                 onChange={(e) => setEmail(e.target.value)} />
        </label>
        <label>
          Password
          <span className="password-field"><input type={visible ? "text" : "password"} placeholder="Enter password" autoComplete="current-password" value={password} required
                 onChange={(e) => setPassword(e.target.value)} />
            <button type="button" aria-label={visible ? "Hide password" : "Show password"} onClick={() => setVisible(!visible)}>{visible ? "Hide" : "Show"}</button></span>
        </label>
        {error && <p className="error" role="alert">{error}</p>}
        <button type="submit" className="primary" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}</button>
<button type="button" onClick={cancel}>Back to home</button>
      </form>
    </dialog>
  )
}
