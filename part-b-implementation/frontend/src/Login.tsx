import { useState, type FormEvent } from 'react'
import { api, ApiError, type Session } from './api'

import { Brand } from './Design'

export default function Login({onLogin}:{onLogin:(session:Session)=>void}){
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
      onLogin(await api.login(email.trim(), password))
    } catch (e) {
      setError(e instanceof ApiError && e.status === 401
        ? 'Wrong email or password.'
        : 'Cannot reach the server. If it was asleep, wait a minute and try again.')
    } finally {
      setBusy(false)
    }
  }

  return (
    <main className="login-screen"><section className="sign-in" aria-labelledby="login-title">
      <form className="card login-card" onSubmit={submit}>
        <Brand/>
        <h1 id="login-title">Sign in</h1>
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
      </form>
    </section></main>
  )
}
