import { StrictMode } from 'react'
import { createRoot } from 'react-dom/client'
import App from './App'
import '@fontsource-variable/dm-sans'
import './styles.css'
import './workspace.css'
import './overview.css'
import './experience.css'
import './clinicflow.css'
import './shell.css'
import './discover.css'
import './ediq.css'

createRoot(document.getElementById('root')!).render(
  <StrictMode>
    <App />
  </StrictMode>,
)
