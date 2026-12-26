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
    <main className="login-screen ediq-entry">
      <div className="entry-panel">
      <div className="entry-intro">
        <Brand/>
        <h1>Emergency Department <em>Intelligence</em></h1>
        <p>Simulate complex scenarios. Evaluate decisions. Improve emergency department operations.</p>
        <svg viewBox="0 0 600 140" aria-hidden="true" fill="none">
          {Array.from({length:17}, (_,i) =>
            <path key={i} stroke="#db527130" d={`M-20 ${32+6*i} Q125 ${174-4*i} 300 ${110+3*i} T625 ${6+6*i}`}/>)}
          <path d="M0 89H133l10 -9 11 9h39l12 -23 15 48 22 -95 20 78 13 -16 12 8H600" stroke="#cd3454" strokeWidth="2" strokeLinejoin="round"/>
          <circle cx="480" cy="89" r="11" fill="#c7325320"/>
          <circle cx="480" cy="89" r="4" fill="#c73253"/>
        </svg>
      </div>
      <section className="sign-in" aria-labelledby="login-title">
      <form className="card login-card" onSubmit={submit}>
        <h2 id="login-title">Welcome back</h2>
        <p>Sign in to your EDIQ workspace.</p>
        <label>
          Email address
          <input type="email" placeholder="name@clinic.local" autoComplete="username" value={email} required
                 onChange={(e) => setEmail(e.target.value)} />
        </label>
        <label>
          Password
          <span className="password-field"><input type={visible ? "text" : "password"} placeholder="Enter password" autoComplete="current-password" value={password} required
                 onChange={(e) => setPassword(e.target.value)} />
            <button type="button" aria-label={visible ? "Hide password" : "Show password"} onClick={() => setVisible(!visible)}>{visible ? "Hide" : "Show"}</button></span>
        </label>
        {error && <p className="error" role="alert">{error}</p>}
        <button type="submit" className="primary" disabled={busy}>{busy ? 'Signing in…' : 'Sign in'}{!busy && <span aria-hidden="true">　→</span>}</button>
      </form>
    </section>
      </div>
      <footer>Software Engineering Final Project · Braude College of Engineering<span aria-hidden="true"> • </span>Yovel Katz &amp; Amir Azulay</footer>
    </main>
  )
}
