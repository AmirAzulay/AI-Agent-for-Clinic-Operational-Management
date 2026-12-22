import { useEffect, useState } from 'react'
import { request } from './api'

type Clinic = {
  staff:{id:string;name:string;role:string;onCall?:boolean}[]
  stations:{id:string;name:string;open?:boolean}[]
  availabilityChanges:{resource:string;at:string;note:string}[]
}
export type ClinicPlan={quantities:Record<string,number>;deniedTools:string[]}
export type Setup={traffic:number;speed:number;clinicPlan?:ClinicPlan}
const permissions=[
  ['page_on_call_doctor','Page an on-call physician'],
  ['open_ed_station','Open a standby room'],
  ['keep_staff_on_stage','Assign staff to one stage'],
  ['route_ed_patient','Change the order of tests'],
] as const
export const defaults:Setup={traffic:1.4,speed:30}
const storageKey='clinic.setup.v1'
export function savedSetup():Setup{
  try{
    const value=JSON.parse(localStorage.getItem(storageKey)||'null')
    if(value&&typeof value.traffic==='number'&&value.traffic>=.5&&value.traffic<=3&&Number.isInteger(value.speed)&&value.speed>=1&&value.speed<=120)return value
  }catch{/* Use the initial clinic settings when storage is unavailable. */}
  return defaults
}

export default function ClinicSetup({token,running,manager}:{token:string;running:boolean;manager:boolean}){
  const [clinic,setClinic]=useState<Clinic>()
  const [failed,fail]=useState(false)
  const [draft,set]=useState(savedSetup)
  const [message,notify]=useState('')
  useEffect(()=>{
    let active=true
    request<Clinic>('/api/ed/config',{},token).then(c=>{
      if(active&&Array.isArray(c.staff)&&Array.isArray(c.stations))setClinic(c)
      else if(active)fail(true)
    }).catch(()=>{if(active)fail(true)})
    return ()=>{active=false}
  },[token])
  const plan=draft.clinicPlan??{quantities:{},deniedTools:[]}
  const count=(id:string)=>plan.quantities[id]??1
  const total=(items:{id:string}[])=>items.reduce((n,r)=>n+count(r.id),0)
  function update(next:ClinicPlan){
    set({...draft,clinicPlan:next})
    notify('Unsaved changes')
  }
  function quantity(id:string,name:string){
    return manager&&<select aria-label={'Quantity for '+name} value={count(id)} onChange={e=>{
      const quantities={...plan.quantities}
      const n=Number(e.target.value)
      if(n===1)delete quantities[id]
      else quantities[id]=n
      update({...plan,quantities})
    }}>{[0,1,2,3,4,5].map(n=><option key={n} value={n}>{n}</option>)}</select>
  }
  function save(){
    try{
      localStorage.setItem(storageKey,JSON.stringify(draft))
      notify('Saved on this device for your next simulation.')
    }catch{notify('Unable to save settings in this browser.')}
  }
  return <div className="case-study clinic-setup">
    <header><span className="case-label">Workspace · Simulation defaults</span>
      <h1>Clinic Configuration</h1><p>{running?'The current day will keep its existing settings. ':''}Review the simulated clinic before starting a day.</p>
    </header>
    {manager&&<section className="card setup-defaults">
      <label>Patient arrivals · {draft.traffic}× normal
        <input type="range" min=".5" max="3" step=".1" value={draft.traffic} onChange={e=>{notify('');set({...draft,traffic:Number(e.target.value)})}}/>
        <small>50% to 300% of normal arrivals</small>
      </label>
      <label>Simulation speed · {draft.speed}×
        <input type="range" min="1" max="120" value={draft.speed} onChange={e=>{notify('');set({...draft,speed:Number(e.target.value)})}}/>
        <small>One real minute advances the clock by {draft.speed} simulated minutes.</small>
      </label>

    </section>}
    {clinic?<section className="card setup-roster">
      <h2>Staff and rooms</h2><p>Choose 0 to remove a position or room. Extra copies inherit its shift, qualifications and standby status. Keep every service staffed and at least one exam bay and X-ray room open.</p>
      <details><summary>Staff roster · {total(clinic.staff)}</summary>
        {clinic.staff.map(r=><div key={r.id}><strong>{r.name}</strong><span>{r.role}{r.onCall?' · On call':''}</span>{quantity(r.id,r.name)}</div>)}
      </details>
      <details><summary>Rooms and equipment · {total(clinic.stations)}</summary>
        {clinic.stations.map(r=><div key={r.id}><strong>{r.name}</strong><span>{r.open===false?'Standby':'Open'}</span>{quantity(r.id,r.name)}</div>)}
      </details>
      <details><summary>Scheduled changes</summary>
        {clinic.availabilityChanges.filter(r=>count(r.resource)>0).map((r,i)=><div key={i}><strong>{r.at} · {r.resource} × {count(r.resource)}</strong><span>{r.note}</span></div>)}
      </details>
    </section>:<p>{failed?'Could not load the clinic roster.':'Loading the clinic roster…'}</p>}
    {manager&&<section className="card setup-roster">
      <details><summary>AI permissions · {permissions.length-plan.deniedTools.length} of {permissions.length} allowed</summary>
        <p>Applies to the AI agent only. Automatic rules and manager controls stay active. Paid AI still requires enabling it at launch.</p>
        {permissions.map(([id,title])=><label key={id}><input type="checkbox" checked={!plan.deniedTools.includes(id)}
          onChange={e=>update({...plan,deniedTools:e.target.checked?plan.deniedTools.filter(t=>t!==id):[...plan.deniedTools,id]})}/>{title}</label>)}
      </details>
      <div className="case-links"><button className="primary" onClick={save}>Save defaults</button>
        <button onClick={()=>{set(defaults);notify('Save to restore these defaults.')}}>Reset</button></div>
      <span role="status">{message}</span>
    </section>}
    <div><a className="case-go" href="#ed">{running?'Return to simulation':'Open simulation'} →</a></div>
  </div>
}
