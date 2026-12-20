import yovelPhoto from './team/yovel.jpg'
import amiPhoto from './team/ami.jpg'
import nataliPhoto from './team/natali.png'
import amirPhoto from './team/amir.png'
import Overview from './Overview'
import { Brand, Icon } from './Design'
import { useCallback, useEffect, useState, type ReactNode } from 'react'
import { ROLE_LABELS, type Session } from './api'
import EdView, { EdTitle, ReconnectBanner, useEdStatus, type EdSection } from './EdView'
import Login from './Login'
import StaffView from './StaffView'

const SESSION_KEY = 'clinic.session'

function loadSession(): Session | null {
  try {
    const raw = sessionStorage.getItem(SESSION_KEY)
    if (!raw) return null
    const session = JSON.parse(raw) as Session
    return new Date(session.expiresAt) > new Date() ? session : null
  } catch {
    return null
  }
}

function saveSession(session: Session | null) {
  try {
    if (session) sessionStorage.setItem(SESSION_KEY, JSON.stringify(session))
    else sessionStorage.removeItem(SESSION_KEY)
  } catch {
    // storage unavailable (private mode); the session just won't survive a reload
  }
}


import { edApi, runName, type RunSummary } from './edApi'

const groups = [
  ['flow','Simulation', [['ed-new','Choose a day','flow'],['ed','Hospital map','flow'],['ed-decisions','Decisions','flow'],['ed-results','Results','flow']]],
  ['ai','AI agent', [['ed-ai','How the AI agent helps','ai']]],
  ['summary','Analysis', [['ed-summary','Performance','summary'],['ed-journey','Patient journeys','journey'],['ed-compare','Experiments','compare'],['history','Run history','history'],['exports','Export data','summary']]],
  ['staff','Operations', [['resources','Staff shifts','resources'],['rooms','Rooms & equipment','resources'],['ed-oncall','On-call alerts','oncall'],['staff','Staff accounts','staff']]],
] as const

const team = [
  {
    photo:yovelPhoto, linkedin:'https://www.linkedin.com/in/yovel-katz/',
    name:'Yovel Katz', role:'Student Developer',
    title:'Cloud Engineer at AWS Annapurna',
    bio:'Yovel studies software engineering at Braude College of Engineering and has worked as a cloud engineer at AWS Annapurna for a year and a half.',
  },
  {
    photo:amirPhoto, linkedin:'https://www.linkedin.com/in/amir-azulay-a68b87330/',
    name:'Amir Azulay', role:'Student Developer',
    title:'Backend Developer at Upwind Security',
    bio:'Amir studies software engineering at Braude College of Engineering and works on backend development at Upwind Security.',
  },
  {
    photo:nataliPhoto, linkedin:'https://www.linkedin.com/in/natalisoskin/',
    name:'Dr. Natali Levi', fullName:'Dr. Natali Levi (Levi-Soskin)', role:'Project Advisor',
    title:'Senior Lecturer in Software Engineering at Braude College of Engineering',
    bio:'Dr. Levi earned her Ph.D. at the Technion and previously worked at Intel and in the Israeli Air Force. She teaches and researches cloud computing, software architecture and model-based systems engineering.',
  },
  {
    photo:amiPhoto, linkedin:'https://www.linkedin.com/in/ami-harel-34698b6/',
    name:'Ami Harel', role:'Project Mentor',
    title:'CEO of End To End Systems',
    bio:'Ami helps the team define project requirements and understand how patients move through the emergency department. He connects the team with department staff and serves on the board of the Israeli Association for Systems Engineering.',
  },
]

function About(){
  const [active,setActive]=useState<number|null>(null)
  useEffect(()=>{
    const outside=(e:PointerEvent)=>{
      if(e.target instanceof Element&&!e.target.closest('.team-member'))setActive(null)
    }
    const escape=(e:KeyboardEvent)=>{if(e.key==='Escape')setActive(null)}
    document.addEventListener('pointerdown',outside)
    document.addEventListener('keydown',escape)
    return ()=>{
      document.removeEventListener('pointerdown',outside)
      document.removeEventListener('keydown',escape)
    }
  },[])
  return <article className="about-us">
    <span className="eyebrow">Braude College of Engineering</span>
    <h1>Meet the team</h1>
    <p><span className="hover-hint">Hover over a portrait to meet the team.</span><span className="tap-hint">Tap a portrait to meet the team.</span></p>
    <div className="team-circle">
      <svg viewBox="0 0 400 400" aria-hidden="true">
        <circle cx="200" cy="200" r="155.56"/>
        <path d="M90 90L310 310M310 90L90 310" strokeDasharray="3 5"/>
        {[ [200,44.44],[355.56,200],[200,355.56],[44.44,200] ].map(([cx,cy])=>
          <circle key={cx+'-'+cy} cx={cx} cy={cy} r="3" fill="currentColor"/>)}
      </svg>
      <div className="team-core"><img src="/clinic.svg" alt="" width="36" height="36"/>ClinicFlow AI</div>
      {team.map((person,i)=><div className="team-member" key={person.name}
        onPointerEnter={e=>{if(e.pointerType!=='touch')setActive(i)}}
        onPointerLeave={e=>{if(e.pointerType!=='touch')setActive(n=>n===i?null:n)}}
        onBlur={e=>{if(!e.currentTarget.contains(e.relatedTarget))setActive(n=>n===i?null:n)}}>
        <button aria-expanded={active===i} aria-controls={'profile-'+i}
          onFocus={()=>setActive(i)} onPointerDown={e=>{if(e.pointerType==='touch')setActive(i)}}
          onKeyDown={e=>{if(e.key==='Enter'||e.key===' ')setActive(i)}}>
          <img src={person.photo} alt=""/>
          <strong>{person.name}</strong><small>{person.role}</small>
        </button>
        {active===i&&<section className="team-profile" id={'profile-'+i} aria-label={person.name}>
          <span className="eyebrow">{person.role}</span>
          <h2>{person.fullName??person.name}</h2>
          <strong>{person.title}</strong>
          <p>{person.bio}</p>
          <a href={person.linkedin} target="_blank" rel="noopener noreferrer">View LinkedIn profile ↗</a>
        </section>}
      </div>)}
    </div>
  </article>
}

const route = () => {
  const path=location.hash.slice(1)
  if(['ed-activity','ed-model','ed-rules'].includes(path))return 'ed-ai'
  return path==='about'||groups.some(g=>g[2].some(p=>p[0]===path.split('/')[0]))?path:'overview'
}
export default function App(){
  const [session,setSession]=useState(loadSession)
  const [path,navigate]=useState(route)
  const [dark,setDark]=useState(()=>localStorage.getItem('clinic-theme')!=='light')
  const logout=useCallback(()=>{saveSession(null);setSession(null);location.hash='overview'},[])
  useEffect(()=>{
    const sync=()=>navigate(route())
    window.addEventListener('hashchange',sync)
    return ()=>window.removeEventListener('hashchange',sync)
  },[])
  useEffect(()=>{
    document.documentElement.classList.toggle('night',dark)
    localStorage.setItem('clinic-theme',dark?'dark':'light')
  },[dark])
  useEffect(()=>{
    window.scrollTo(0,0)
    document.querySelector<HTMLElement>('main')?.focus({preventScroll:true})
  },[path,session])
  const theme=<button className="theme-btn" aria-label={dark?'Switch to light mode':'Switch to dark mode'} title={dark?'Light mode':'Dark mode'} onClick={()=>setDark(!dark)}>{dark?'☀':'☾'}</button>
  const site=path==='overview'||path==='about'
  useEffect(()=>{
    const reveal=(e:Event)=>{
    const item=e.target
    if(item instanceof HTMLDetailsElement && item.open && item.closest('main') && item.getBoundingClientRect().bottom>innerHeight)
      item.scrollIntoView({block:'start'})
    }
    document.addEventListener("toggle",reveal,true)
    return ()=>document.removeEventListener("toggle",reveal,true)
  },[])
  return <div className="app">
    {(site||!session)&&<header className="public-bar"><a href="#overview"><Brand/></a><nav>
      <a aria-current={path==='overview'?'page':undefined} href="#overview">Home</a>
      <a aria-current={path==='about'?'page':undefined} href="#about">About us</a>
      {theme}{session?<button onClick={logout}>Sign out</button>:<a href="#ed">Sign in</a>}
    </nav></header>}
    {site||!session?<main tabIndex={-1} className="content">{path==='about'?<About/>:<Overview/>}
      {!site&&<Login destination={path==='ed-ai'?'AI comparison':path.startsWith('ed-new')||path==='ed'?'simulation':'clinic workspace'} onLogin={s=>{saveSession(s);setSession(s)}}/>}
    </main>:<Workspace path={path} session={session} logout={logout} theme={theme}/>}
    {site&&<footer className="site-footer"><div><Brand/><p>Software Engineering · Braude College of Engineering</p></div>{path!=='about'&&<a href="#about">Meet the team</a>}<button onClick={()=>window.scrollTo(0,0)}>Back to top ↑</button></footer>}
  </div>
}

function History({token,logout}:{token:string;logout:()=>void}){
  const [runs,setRuns]=useState<RunSummary[]>()
  const [error,setError]=useState(false)
  useEffect(()=>{edApi.runs(token).then(setRuns).catch(e=>e.status===401?logout():setError(true))},[token,logout])
  return <section className="card history-list">{error?'Could not load run history.':!runs?'Loading history…':!runs.length?'No saved runs yet.':runs.map(r=>
    <a key={r.id} href={'#ed-summary/'+r.id}>#{r.id} · {runName(r)} <small>{r.status} →</small></a>)}</section>
}

function Workspace({path,session,logout,theme}:{path:string;session:Session;logout:()=>void;theme:ReactNode}){
  const manager=session.role==='CLINIC_MANAGER'
  const ed=useEdStatus(session.token,logout)
  const [id,run,patient]=path.split('/')
  const group=groups.find(g=>g[2].some(p=>p[0]===id && (manager||id!=='staff')))
  const page=group?.[2].find(p=>p[0]===id)
  const [open,setOpen]=useState<string|undefined>(group?.[0])
  const [drawer,setDrawer]=useState(false)
  const [compact,setCompact]=useState(()=>localStorage.getItem('compact-nav')==='true')
  useEffect(()=>{setOpen(group?.[0]);setDrawer(false)},[path,group])
  useEffect(()=>{
    const escape=(e:KeyboardEvent)=>{if(e.key==='Escape')setDrawer(false)}
    window.addEventListener('keydown',escape)
    return ()=>window.removeEventListener('keydown',escape)
  },[])
  const toggle=()=>{
    if(matchMedia('(max-width: 980px)').matches)setDrawer(!drawer)
    else{setCompact(!compact);localStorage.setItem('compact-nav',String(!compact))}
  }
  return <div className={'workspace'+(compact?' compact':'')+(drawer?' revealed':'')}>
    {drawer&&<button className="shade" aria-label="Close menu" onClick={()=>setDrawer(false)}/>}
    <aside className="side" onClick={e=>{if((e.target as Element).closest('a'))setDrawer(false)}}>
      <a href="#overview" aria-label="ClinicFlow AI home"><Brand/></a>
      <nav aria-label="Clinic navigation">
        <a href="#overview" title="Home" aria-current={!page?'page':undefined}><Icon name="home"/><span>Home</span></a>
        {groups.map(([icon,title,items])=>icon==='ai'?<a key={icon} href="#ed-ai" title={title} aria-current={id==='ed-ai'?'page':undefined}><Icon name={icon}/><span>{title}</span></a>:<div key={icon}>
          <button title={title} aria-expanded={open===icon} className={group?.[0]===icon?'chosen':''} onClick={()=>{
            if(matchMedia('(max-width: 980px)').matches&&!drawer){setDrawer(true);setOpen(icon)}
            else if(compact&&!drawer){toggle();setOpen(icon)}
            else setOpen(open===icon?undefined:icon)
          }}><Icon name={icon}/><span>{title}</span><i>{open===icon?'−':'+'}</i></button>
          {open===icon&&<div className="sub-links">{items.map(([key,label])=>key==='staff'&&!manager?null:<a key={key} aria-current={id===key?'page':undefined} href={'#'+key}>{label}</a>)}</div>}
        </div>)}
      </nav>
      <a href="#about" title="About us"><Icon name="staff"/><span>About us</span></a>
    </aside>
    <div className="desk">
      <header className="desk-bar"><button aria-label="Toggle navigation" onClick={toggle}>☰</button>
        <a href="#overview">Home</a>{group&&<span> / {group[1]}</span>}
        <small className={ed.offline?'lost':''}>{ed.offline?'Reconnecting':ed.status?.running?'● Live':ed.status?'● Ready':'Connecting'}</small>{theme}
        <details className="profile"><summary aria-label="Account">{session.displayName.slice(0,1)}</summary><div><b>{session.displayName}</b><small>{ROLE_LABELS[session.role]}</small><button onClick={logout}>Sign out</button></div></details>
      </header>
      <main className="content" tabIndex={-1}>
        {ed.offline&&<ReconnectBanner/>}
        {page?<>{page[2]!=='ai'&&<div className="page-title"><div><span className="eyebrow">{group?.[1]}</span><h1>{page[1]}</h1></div><EdTitle status={ed.status}/></div>}
          {page[2]==='staff'?<StaffView token={session.token} currentEmail={session.email} onUnauthorized={logout}/>:
            page[2]==='history'?<History token={session.token} logout={logout}/>:
            <EdView key={path} token={session.token} isManager={manager} section={page[2] as EdSection} onUnauthorized={logout} status={ed.status} reloadStatus={ed.reload}
            journeyLink={Number(run)>0&&patient&&/^[A-Za-z0-9-]+$/.test(patient)?{runId:Number(run),patientId:patient}:null}/>}</>:
          <Overview/>}
      </main>
      <footer className="desk-foot">ClinicFlow AI · Synthetic patients <a href="#about">About us</a></footer>
    </div>
  </div>
}
