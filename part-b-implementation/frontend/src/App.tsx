import naomiPhoto from './team/naomi.webp'
import ClinicSetup from './ClinicSetup'
import Discover from './Discover'
import yovelPhoto from './team/yovel.jpg'
import amiPhoto from './team/ami.jpg'
import nataliPhoto from './team/natali.png'
import amirPhoto from './team/amir.png'
import { Impact } from './Impact'
import { Brand, Icon } from './Design'
import { useCallback, useEffect, useState } from 'react'
import { request, ROLE_LABELS, type Session } from './api'
import EdView, { ReconnectBanner, useEdStatus, type EdSection } from './EdView'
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


import { edApi, type EdStatus, type RunSummary } from './edApi'

const groups = [
  ['flow','Simulation', [['ed','Simulation','flow']]],
  ['summary','History', [['history','Clinic days','history'],['ed-summary','Performance','summary'],['ed-journey','Patient journeys','journey'],['exports','Export data','summary']]],
  ['compare','Settings', [['ed-decisions','Decision log','flow'],['resources','Staff shifts','resources'],['rooms','Rooms & equipment','resources'],['ed-oncall','On-call alerts','oncall'],['staff','Staff accounts','staff']]],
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
    photo:naomiPhoto, linkedin:'https://www.linkedin.com/in/naomi-unkelos-shpigel-phd-48573a3/',
    name:'Dr. Naomi Unkelos-Shpigel', role:'Lecturer, Braude College of Engineering',
    bio:'Dr. Naomi Unkelos-Shpigel earned her Ph.D. from the University of Haifa and is an award-winning lecturer in the Department of Software Engineering at Braude College of Engineering. She teaches and researches Augmented Reality, Industry 4.0, Physical AI, and the integration of AI agents into software engineering.',
  },
  {
    photo:amiPhoto, linkedin:'https://www.linkedin.com/in/ami-harel-34698b6/',
    name:'Ami Harel', role:'Project Mentor',
    title:'CEO of End To End Systems',
    bio:'Ami helps the team define project requirements and understand how patients move through the emergency department. He connects the team with department staff and serves on the board of the Israeli Association for Systems Engineering.',
  },
]

function Portrait({src,token}:{src:string;token:string}){
  const [url,setUrl]=useState('')
  useEffect(()=>{
    const controller=new AbortController()
    let objectUrl=''
    fetch(src,{signal:controller.signal,headers:{Authorization:'Bearer '+token},redirect:'error',mode:'same-origin'})
      .then(response=>response.ok?response.blob():null)
      .then(blob=>{
        if(blob && !controller.signal.aborted){
          objectUrl=URL.createObjectURL(blob)
          setUrl(objectUrl)
        }
      }).catch(()=>setUrl(''))
    return ()=>{controller.abort();if(objectUrl)URL.revokeObjectURL(objectUrl)}
  },[src,token])
  return url?<img src={url} alt=""/>:null
}

function Team({token}:{token:string}){
  const [profile,select]=useState<number|null>(null)
  const person=profile===null?null:team[profile]
  return <section id="team" aria-labelledby="team-heading" onKeyDown={e=>{if(e.key==='Escape')select(null)}}>
    <svg width="72" height="32" viewBox="0 0 72 32" aria-hidden="true">
      <path d="M0 17H19L24 11L30 23L37 2L43 29L49 13L53 17H72" fill="none" stroke="currentColor" strokeWidth="2"/>
    </svg>
    <h2 id="team-heading">Meet the Team</h2>
    <div className="team-layout">
      <div className="orbit">
        <img src="/clinic.svg" alt="EDIQ"/>
        {team.map((member,i)=><button type="button" key={member.name}
          aria-label={member.name} aria-expanded={profile===i} aria-controls="team-profile"
          onPointerEnter={e=>{if(e.pointerType==='mouse')select(i)}}
          onClick={()=>select(i)}>
          <Portrait src={member.photo} token={token}/>
          {i<2&&<strong>{member.name}</strong>}
        </button>)}
      </div>
      <aside className="contacts">
        <h3>Contact Us</h3>
        {team.map(member=><a key={member.name} href={member.linkedin} target="_blank" rel="noopener noreferrer"
          aria-label={member.name+' on LinkedIn'}>
          <span><Portrait src={member.photo} token={token}/></span>
          <div>{member.name}<small>{member.role}</small></div>
          <b aria-hidden="true">in</b>
        </a>)}
      </aside>
      <div id="team-profile" aria-live="polite">
        {person&&<><button type="button" aria-label="Close profile" onClick={()=>select(null)}>×</button>
          <strong>{person.name}</strong><p>{person.bio}</p>
          <a href={person.linkedin} target="_blank" rel="noopener noreferrer">LinkedIn ↗</a></>}
      </div>
    </div>
    <footer>
      <strong>Software Engineering Final Project · Braude College of Engineering</strong>
      <p>EDIQ simulates emergency department operations at Rambam Health Care Campus in Haifa. The team can test decisions without affecting real patients.</p>
    </footer>
  </section>
}

const route = () => {
  const path=location.hash.slice(1)
  return ['overview','department','how-ai','clinic'].includes(path)||groups.some(g=>g[2].some(p=>p[0]===path.split('/')[0]))?path:'overview'
}
export default function App(){
  const [session,setSession]=useState<Session|null>(null)
  const [checking,setChecking]=useState(()=>!!loadSession())
  useEffect(()=>{
    const saved=loadSession()
    if(!saved){setChecking(false);return}
    const controller=new AbortController()
    const timeout=setTimeout(()=>controller.abort(),15000)
    let active=true
    request<Pick<Session,'email'|'displayName'|'role'>>('/api/auth/me',{signal:controller.signal},saved.token)
      .then(user=>{
        if(active){
          const verified={...saved,email:user.email,displayName:user.displayName,role:user.role}
          saveSession(verified)
          setSession(verified)
        }
      })
      .catch(()=>{if(active)saveSession(null)})
      .finally(()=>{clearTimeout(timeout);if(active)setChecking(false)})
    return ()=>{active=false;clearTimeout(timeout);controller.abort()}
  },[])
  const [path,navigate]=useState(route)
  const [dark,setDark]=useState(()=>localStorage.getItem('clinic-theme')!=='light')
  const logout=useCallback(()=>{saveSession(null);setSession(null);location.hash='overview'},[])
  useEffect(()=>{
    if(!session)return
    const timer=setTimeout(logout,Math.max(0,Date.parse(session.expiresAt)-Date.now()))
    return ()=>clearTimeout(timer)
  },[session,logout])
  useEffect(()=>{
    const sync=()=>{
      const next=route()
      if(next!==location.hash.slice(1))history.replaceState(null,'','#'+next)
      navigate(next)
    }
    sync()
    window.addEventListener('hashchange',sync)
    return ()=>window.removeEventListener('hashchange',sync)
  },[])
  useEffect(()=>{
    document.documentElement.classList.toggle('night',dark)
    localStorage.setItem('clinic-theme',dark?'dark':'light')
  },[dark])
  useEffect(()=>{
    window.scrollTo(0,0)
    if(session)document.querySelector<HTMLElement>('main')?.focus({preventScroll:true})
  },[path,session])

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
    {checking?<main className="login-screen" role="status">Checking your session…</main>:
      session?<Workspace path={path} session={session} logout={logout} dark={dark} toggleTheme={()=>setDark(!dark)}/>:
      <Login onLogin={s=>{saveSession(s);setSession(s)}}/>}
  </div>
}

function History({token,logout,selected}:{token:string;logout:()=>void;selected:number}){
  const [runs,setRuns]=useState<RunSummary[]>()
  const [error,setError]=useState(false)
  useEffect(()=>{edApi.runs(token).then(setRuns).catch(e=>e.status===401?logout():setError(true))},[token,logout])
  const days=runs?.filter(r=>r.mode==='LIVE'&&!r.mirrorOf)
  const day=days?.find(r=>r.id===selected)
  if(day){
    const copies=runs!.filter(r=>r.mirrorOf===day.id).sort((a,b)=>a.id-b.id)
    return <><a href="#history">← All clinic days</a>
      <Impact key={day.id} token={token} runId={day.id} baseline={day.mirrorRunId} actor={copies[1]?.id??null} finished={day.status==='COMPLETED'}/>
    </>
  }
  return <section className="card history-list">{error?'Could not load run history.':!days?'Loading history…':!days.length?'No saved days yet.':days.map(r=>
    <a key={r.id} href={r.status==='RUNNING'?'#ed':'#history/'+r.id}>
      <span>{new Date(r.startedAt).toLocaleString()} · {r.traffic===1?'Normal':r.traffic===1.8?'Extremely busy':r.traffic===1.4?'Busy':r.traffic+'× arrivals'}</span>
      <small>{r.status==='RUNNING'?'Watch live':r.status==='COMPLETED'?'View results':'Stopped early'} →</small>
    </a>)}</section>
}

function Workspace({path,session,logout,dark,toggleTheme}:{
  path:string;session:Session;logout:()=>void;dark:boolean;toggleTheme:()=>void
}){
  const manager=session.role==='CLINIC_MANAGER'
  const ed=useEdStatus(session.token,logout)
  const [id,run,patient]=path.split('/')
  const group=groups.find(g=>g[2].some(p=>p[0]===id))
  const page=group?.[2].find(p=>p[0]===id)
  const [drawer,setDrawer]=useState(false)
  const live=id==='ed'&&!!ed.status?.running
  const [expanded,setExpanded]=useState(false)
  useEffect(()=>setExpanded(false),[live])
  const [compact,setCompact]=useState(()=>localStorage.getItem('compact-nav')==='true')
  const [advanced,setAdvanced]=useState(false)
  useEffect(()=>{setDrawer(false);setAdvanced(group?.[0]==='compare')},[path,group])
  useEffect(()=>{
    const escape=(e:KeyboardEvent)=>{if(e.key==='Escape')setDrawer(false)}
    window.addEventListener('keydown',escape)
    return ()=>window.removeEventListener('keydown',escape)
  },[])
  const toggle=()=>{
    if(matchMedia('(max-width: 980px)').matches)setDrawer(!drawer)
    else if(live)setExpanded(!expanded)
    else{setCompact(!compact);localStorage.setItem('compact-nav',String(!compact))}
  }
  const menu=[
    ['Discover',[['overview','Overview','home'],['department','Emergency Department','hospital'],['how-ai','How AI Works','ai']]],
    ['Workspace',[['clinic','Clinic Configuration','settings'],['ed','Simulation','flow'],['history','History','summary']]],
    ['System',[]],
  ] as const
  const collapsed=live?!expanded:compact
  return <div className={'workspace'+(collapsed?' compact':'')+(drawer?' revealed':'')}>
    {drawer&&<button className="shade" aria-label="Close menu" onClick={()=>setDrawer(false)}/>}
    <aside className="side" onClick={e=>{if((e.target as Element).closest('a'))setDrawer(false)}}>
      <Brand/>
      <button className="nav-size" title="Toggle navigation" onClick={toggle}>☰<span>{drawer?'Close menu':collapsed?'Expand menu':'Collapse menu'}</span></button>
      <nav aria-label="Clinic navigation">
        {menu.map(([title,items])=><div className="nav-cluster" key={title}>
          <span className="nav-group">{title}</span>
          {items.map(([key,label,icon])=><a key={key} href={'#'+key} onClick={()=>{if(key==='overview'&&id===key)window.scrollTo(0,0)}} title={label} aria-label={label}
            aria-current={id===key||(key==='history'&&group?.[0]==='summary')?'page':undefined}>
            <Icon name={icon}/><span>{label}</span>{key==='ed'&&ed.status?.running&&<b className="run-dot" aria-label="Running"/>}
          </a>)}
        </div>)}
      <button title="Settings" aria-expanded={advanced} className={group?.[0]==='compare'?'chosen':''} onClick={()=>{
        if(matchMedia('(max-width: 980px)').matches&&!drawer){setDrawer(true);setAdvanced(true)}
        else if(collapsed&&!drawer){toggle();setAdvanced(true)}
        else setAdvanced(!advanced)
      }}><Icon name="settings"/><span>Settings</span><i>{advanced?'−':'+'}</i></button>
      {advanced&&<div className="sub-links">{groups[2][2].map(([key,label])=>key==='staff'&&!manager?null:
        <a key={key} aria-current={id===key?'page':undefined} href={'#'+key}>{label}</a>)}</div>}
      </nav>
      {ed.status?.running&&!live&&<RunLink key={ed.status.runId} token={session.token} status={ed.status}/>}
      <div className="sim-label" title="Simulation Environment"><span>Simulation Environment</span></div>
      <button className="mode-switch" onClick={toggleTheme} title={dark?'Light mode':'Dark mode'}>{dark?'☀':'☾'}<span>{dark?'Light mode':'Dark mode'}</span></button>
      <div className="account-box"><span>{session.displayName}<small>{ROLE_LABELS[session.role]}</small></span>
        <button title="Sign out" onClick={logout}>⇥<span>Sign out</span></button></div>
    </aside>
    <div className="desk">
      <button className="mobile-menu" aria-label="Open navigation" onClick={toggle}>☰ Menu</button>
      <main className="content" tabIndex={-1}>
        {ed.offline&&<ReconnectBanner/>}
        {path==='clinic'?<ClinicSetup token={session.token} running={!!ed.status?.running} manager={manager}/>: (path==='overview'||path==='department'||path==='how-ai')?<><Discover key={path} page={path} running={!!ed.status?.running}/>{path==='overview'&&<Team token={session.token}/>}</>:!page?null:
        page[2]==='staff'&&!manager?<p>Only managers can edit staff accounts.</p>:<>
          {group?.[0]==='summary'?<><h1>History</h1><nav className="report-links" aria-label="Reports">
            {groups[1][2].map(([key,label])=><a key={key} href={'#'+key} aria-current={id===key?'page':undefined}>{label}</a>)}
          </nav></>:group?.[0]==='compare'?<h1>{page[1]}</h1>:null}
          {page[2]==='staff'?<StaffView token={session.token} currentEmail={session.email} onUnauthorized={logout}/>:
            page[2]==='history'?<History selected={Number(run)} token={session.token} logout={logout}/>:
            <EdView key={path} token={session.token} isManager={manager} section={page[2] as EdSection} onUnauthorized={logout} status={ed.status} reloadStatus={ed.reload}
              journeyLink={Number(run)>0&&patient&&/^[A-Za-z0-9-]+$/.test(patient)?{runId:Number(run),patientId:patient}:null}/>}
        </>}
      </main>
    </div>
  </div>
}

function RunLink({status,token}:{status:EdStatus;token:string}){
  const id=status.agentRunId??status.mirrorRunId??status.runId
  const [count,setCount]=useState<number>()
  useEffect(()=>{
    if(!id)return
    let active=true
    let timer:ReturnType<typeof setTimeout>
    const poll=async()=>{
      try{
        const result=await edApi.flow(token,id)
        if(active)setCount(result.counts.inProgress)
      }catch{if(active)setCount(undefined)}
      finally{if(active)timer=setTimeout(poll,5000)}
    }
    poll()
    return ()=>{active=false;clearTimeout(timer)}
  },[id,token])
  return <a className="run-link" href="#ed" title="Return to simulation" aria-label="Return to simulation">
    <b className="run-dot"/><span>Simulation running</span>
    <span>{status.now?.clock}{count!=null&&' · '+count+' in care or waiting'}</span>
    <span><progress max={status.horizonMinute||960} value={status.now?.minute??0}/>Return to simulation →</span>
  </a>
}
