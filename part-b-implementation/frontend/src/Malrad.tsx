import { useLayoutEffect, useRef, useState } from 'react'
import type { Flow, PatientRow, StageFlow } from './edApi'
import './malrad.css'

// Coordinates are illustrative. A stage can represent an order awaiting a result.
// West edge, width, door centre, north/south side of the main corridor.
const plan=[
  [150,315,250,false],[150,245,207,true],[395,510,622,true],
  [465,244,528,false],[709,254,855,false],[905,268,975,true],
  [963,242,1116,false],[1173,291,1250,true],[1205,259,1388,false]
] as const
type Station={name:string;people:PatientRow[];stages:StageFlow[];waiting:number;active:number;hot:boolean}
type Point=[number,number]
function Fixtures(){
  return <defs>
    <linearGradient id="ed-wall" x2="0" y2="1"><stop stopColor="#fbffff"/><stop offset="1" stopColor="#c3d5df"/></linearGradient>
    <linearGradient id="ed-glass" x2=".9" y2=".3"><stop stopColor="#71b3cf"/><stop offset=".54" stopColor="#d7f7ff"/><stop offset=".55" stopColor="#9ad4e3"/><stop offset="1" stopColor="#75afcb"/></linearGradient>
    <pattern id="ed-tile" width="32" height="24" patternUnits="userSpaceOnUse"><rect width="32" height="24" fill="#e2edf1"/><path d="M0 24V0H32" stroke="#cddce5" fill="none"/></pattern>
    <filter id="ed-shadow" x="-30%" width="170%" height="170%"><feDropShadow dx="2" dy="5" stdDeviation="3" floodColor="#204566" floodOpacity=".22"/></filter>
    <g id="ed-chair">
      <path d="M-10 -8v9M10 -8v9" stroke="#55728d" strokeWidth="3"/>
      <rect x="-13" y="-27" width="26" height="20" rx="5" fill="#44749b"/>
      <rect x="-13" y="-14" width="26" height="9" rx="3" fill="#6f9cbb"/>
      <path d="M-12 -10h24" stroke="#99c6df" strokeWidth="2"/>
    </g>
    <g id="ed-screen">
      <path d="M0 0v-12m-9 12H9" stroke="#516f85" strokeWidth="4"/>
      <rect x="-19" y="-32" width="38" height="26" rx="3" fill="#29445b" stroke="white" strokeWidth="2"/>
      <path d="M-15 -18h7l3 -5 4 11 4 -15 3 9h9" fill="none" stroke="#61f8cf" strokeWidth="2" className="ed-ecg"/>
    </g>
    <g id="ed-bed">
      <ellipse cx="0" cy="0" rx="37" ry="8" fill="#345367" opacity=".15"/>
      {[-24,24].map(x=><circle key={x} cx={x} cy="-2" r="5" fill="#50647a"/>)}
      <rect x="-28" y="-77" width="56" height="28" rx="7" fill="#789cb5"/>
      <path d="M-27 -68h54l6 55h-66z" fill="#fcffff" stroke="#a3becd" strokeWidth="3"/>
      <rect x="-21" y="-65" width="42" height="16" rx="6" fill="#ebf5ff" stroke="#c6ddea"/>
      <path d="M-27 -46h54l5 30h-64z" fill="#72c5cc"/><path d="M-26 -43h52" stroke="#bdf1ef" strokeWidth="5"/>
      <rect x="-34" y="-22" width="68" height="17" rx="5" fill="#fbffff" stroke="#9cb9c8" strokeWidth="2"/>
      <rect x="-14" y="-18" width="28" height="5" rx="2" fill="#96b9cc"/>
      <path d="M36 -18v-67h-13" stroke="#7496ae" fill="none" strokeWidth="3"/>
      <rect x="23" y="-84" width="10" height="16" rx="3" fill="#e8ffff" stroke="#7bb4ce"/>
    </g>
    <g id="ed-desk">
      <rect width="114" height="32" rx="4" y="-31" fill="#7797a9"/>
      <rect width="114" height="21" y="-23" fill="#4d9fa9"/>
      <rect width="120" height="23" x="-3" y="-44" rx="6" fill="white" stroke="#c0d6df" strokeWidth="2"/>
      <use href="#ed-screen" x="30" y="-34"/>
      <path d="M61 -31h31" stroke="#b1cad7" strokeWidth="6"/>
      <path d="M57 -21v17" stroke="#92ccd2" strokeWidth="2"/>
    </g>
    <g id="ed-plant"><ellipse rx="14" ry="6" fill="#7997a1"/><path d="M-12 -17h24L8 0H-8z" fill="white"/>
      {[-60,-22,17,61].map(a=><ellipse key={a} cy="-27" rx="6" ry="16" transform={'rotate('+a+' 0 -14)'} fill={a<0?'#38877c':'#62b494'}/>)}
    </g>
    <g id="ed-lift">
      <rect width="76" height="72" rx="3" fill="#7890a6"/>
      <rect x="5" y="9" width="66" height="63" fill="url(#ed-wall)"/>
      <path d="M38 9v63" stroke="#768ea2" strokeWidth="2"/>
      <path d="M32 6l4 -5 4 5" fill="#91ffe5"/>
      <rect x="80" y="32" width="6" height="13" fill="#45657b"/>
    </g>
  </defs>
}

function Equipment({room:i}:{room:number}){
  if(i===8)return <><use href="#ed-lift" x="25" y="46"/><use href="#ed-lift" x="125" y="46"/><use href="#ed-plant" x="261" y="112"/></>
  if(i===4)return <g>
    <rect x="28" y="46" width="78" height="70" rx="9" fill="#7798b0"/>
    <rect x="34" y="49" width="66" height="63" rx="6" fill="#fafefe"/>
    <rect x="45" y="56" width="44" height="49" rx="4" fill="#476786"/>
    <path d="M67 59v42m-4-36q-15-8-13 14t13 8zm8 0q15-8 10 16t-10 6z" stroke="#bcdceb" fill="none" strokeWidth="3"/>
    <path d="M125 108V57h38v17" fill="none" stroke="#6f9ab5" strokeWidth="11"/>
    <rect x="146" y="70" width="35" height="21" rx="6" fill="white"/>
    <use href="#ed-desk" transform="translate(195 124) scale(.78)"/>
  </g>
  if(i===3)return <><use href="#ed-desk" x="20" y="121"/><use href="#ed-desk" x="136" y="121"/>
    {[0,1,2,3,4].map(n=><path key={n} d={'M'+(149+n*10)+' 62v20'} stroke={['#cf6282','#64b6e0','#59b7ac'][n%3]} strokeWidth="6" strokeLinecap="round"/>)}
    <rect x="204" y="51" width="52" height="36" rx="6" fill="#a6bbce"/><rect x="210" y="56" width="40" height="18" fill="#436881"/>
    <path d="M213 80h9m5 0h9" stroke="white" strokeWidth="3"/></>
  if(i===2||i===7)return <>{[48,152,252].map(x=><use key={x} href="#ed-bed" x={x} y="129"/>)}</>
  return <><use href="#ed-desk" x="22" y="120"/>
    {i===0||i===6?<><rect x="164" y="51" width="92" height="48" rx="2" fill="url(#ed-glass)" stroke="white" strokeWidth="5"/>
      <path d="M210 50v49" stroke="white" strokeWidth="4"/><use href="#ed-plant" x="268" y="126"/></>:
    <><use href="#ed-bed" x="224" y="128"/><use href="#ed-screen" x="170" y="90"/></>}
    {i===0&&<path d="M108 58v24m-12-12h24" stroke="#d55366" strokeWidth="8"/>}
  </>
}

function Figure({at,inBed=false,waiting=false,staff=false,id,label,inspect}:{at:Point;inBed?:boolean;waiting?:boolean;staff?:boolean;id:string;label:string;inspect?:()=>void}){
  const el=useRef<SVGGElement>(null)
  const from=useRef(at)
  const [x,y]=at
  useLayoutEffect(()=>{
    const [a,b]=from.current
    from.current=[x,y]
    const node=el.current
    if(!node||matchMedia('(prefers-reduced-motion: reduce)').matches||a===x&&b===y)return
    const path=route([a,b],[x,y])
    node.classList.add('in-transit')
    const distance=[0]
    for(let j=1;j<path.length;j++)distance.push(distance[j-1]+Math.hypot(path[j][0]-path[j-1][0],path[j][1]-path[j-1][1]))
    const length=distance[distance.length-1]
    const move=node.animate(path.map(([u,v],j)=>({transform:'translate('+u+'px,'+v+'px)',offset:distance[j]/length})),{duration:Math.min(2350,450+length*2.6),easing:'ease-in-out'})
    move.onfinish=()=>node.classList.remove('in-transit')
    return ()=>{move.cancel();node.classList.remove('in-transit')}
  },[x,y])
  const skin=['#d68e60','#f1bc8e','#985d45','#f7cba1'][id.charCodeAt(id.length-1)%4]
  const color=staff?'#336bcd':waiting?'#dd841b':'#008a79'
  return <g ref={el} transform={'translate('+x+' '+y+')'} className="ed-figure" role={inspect?'button':'img'} aria-label={label}
    tabIndex={inspect?0:undefined} onClick={inspect} onKeyDown={e=>{if(inspect&&['Enter',' '].includes(e.key)){e.preventDefault();inspect()}}}>
    <title>{label}</title>
    {inBed&&<g className="ed-resting">
      <rect x="-17" y="-48" width="34" height="39" rx="12" fill="#008a79"/>
      <circle cy="-50" r="11" fill={skin}/><path d="M-11 -49q-1-15 11-15t11 15l-6-6q-6 4-16 3" fill="#493731"/>
      <path d="M-5 -49h3m4 0h3" stroke="#543831" strokeWidth="2"/>
      <path d="M-25 -31h50l3 24h-56z" fill="#4eabb8"/><path d="M-25 -30h50" stroke="#acede9" strokeWidth="5"/>
    </g>}
    <g className={inBed?'ed-standing':''}>
    <ellipse rx="15" ry="5" fill="#203e59" opacity=".2"/>
    <path className="ed-legs" d={waiting?'M-5 -13l-3 5v6m12 -11 4 5v6':'M-5 -16v14m10 -14v14'} stroke={staff?'#2c5393':'#304b67'} strokeWidth="6" fill="none" strokeLinecap="round"/>
    <g className="ed-breathe" transform={waiting?'translate(0 5)':''}>
      <path d="M-12 -16v-7q0-7 12-7t12 7v7" stroke={skin} strokeWidth="5" strokeLinecap="round" fill="none"/>
      <rect x="-10" y="-31" width="20" height="19" rx="5" fill={color}/>
      {staff&&<path d="M-4 -30l4 6 4-6m-2 10h6" stroke="white" strokeWidth="2" fill="none"/>}
      <circle cy="-39" r="10" fill={skin}/><path d="M-10 -37q-4-14 10-14t10 14l-5-7q-6 5-15 4" fill={staff?'#3b83e1':'#443940'}/>
      <path d="M-4 -37h1m6 0h1" stroke="#443634" strokeWidth="2"/>
    </g>
    </g>
  </g>
}


// Every walk starts in a room aisle, passes the door, then follows one of
// two clear lanes around the central nurses' station.
function route(start:Point,end:Point):Point[]{
  const room=([x,y]:Point)=>plan.find(([left,w,,north])=>x>=left&&x<left+w&&north===(y<370))!
  const a=room(start),b=room(end)
  const aisle=(north:boolean)=>north?204:534
  const lane=(north:boolean)=>north?304:443
  const approach=([x,y]:Point,r:typeof a):Point[]=>{
    if(!r[3]&&y>600){
      // Pass the end of the waiting bench before approaching a counter.
      const gap=r===plan[0]?335:r[2]
      return [[x,600],[gap,600],[gap,534]]
    }
    return [[x,aisle(r[3])]]
  }
  const path:Point[]=[start,...approach(start,a)]
  if(a!==b){
    path.push([a[2],aisle(a[3])],[a[2],lane(a[3])])
    if(a[3]!==b[3]){
      const cross=a[2]+b[2]<1500?552:952
      path.push([cross,lane(a[3])],[cross,lane(b[3])])
    }
    path.push([b[2],lane(b[3])],[b[2],aisle(b[3])])
  }
  path.push(...approach(end,b).reverse(),end)
  return path
}
function Walls({x,y,w}:{x:number;y:number;w:number}){
  return <g transform={'translate('+x+' '+y+')'}>
    <rect y="-6" width={w} height="18" fill="#7794a5"/>
    <rect y="-16" width={w} height="13" fill="white" stroke="#ccdae3"/>
    <rect y="10" width={w} height="4" fill="#627f91" opacity=".3"/>
  </g>
}

function Grounds(){
  return <>
    <defs>
      <pattern id="ed-paving" width="52" height="26" patternUnits="userSpaceOnUse"><rect width="52" height="26" fill="#a9bdc5"/><path d="M0 0h52v26" fill="none" stroke="#94acb6"/></pattern>
      <g id="ed-tree" filter="url(#ed-shadow)">
        <circle r="31" fill="#286958"/><circle cx="-12" cy="-9" r="22" fill="#479676"/><circle cx="11" cy="-12" r="19" fill="#5fa581"/><circle cx="-6" cy="-21" r="13" fill="#7bb68a"/>
      </g>
      <g id="ed-ambulance">
        <rect x="-4" y="11" width="76" height="23" rx="5" fill="#243949"/><rect x="-4" y="100" width="76" height="20" rx="4" fill="#243949"/>
        <rect width="68" height="145" rx="12" fill="white" stroke="#bacad3" strokeWidth="3"/>
        <path d="M6 93h56l-5 25H11z" fill="#294d5e"/><path d="M8 6h52v79H8z" fill="#eef2f6"/>
        <path d="M2 6v80M66 6v80" stroke="#df4c52" strokeWidth="4"/>
        <path d="M34 23v33M17 40h34" stroke="#d83f4e" strokeWidth="10"/>
        <rect x="9" y="78" width="50" height="8" rx="3" fill="#387be0"/><rect x="9" y="78" width="25" height="8" rx="3" fill="#dd4651"/>
        <path d="M6 139h13m30 0h13" stroke="#ffd465" strokeWidth="6"/>
      </g>
    </defs>
    <rect width="1500" height="798" fill="url(#ed-paving)"/>
    <rect width="120" height="798" fill="#5b7080"/>
    <path d="M12 0v798M108 0v798" stroke="#fff3be" strokeWidth="3" strokeDasharray="34 12"/>
    <path d="M18 270V82h84v188M18 479v189h84V479" fill="none" stroke="#cfdae0" strokeWidth="3"/>
    <use href="#ed-ambulance" x="26" y="98" filter="url(#ed-shadow)"/>
    <use href="#ed-ambulance" x="26" y="492" filter="url(#ed-shadow)"/>
    {[0,1,2,3,4].map(n=><rect key={n} x={18+n*20} y="333" width="11" height="78" fill="#e6e9eb"/>)}
    <rect x="144" y="32" width="1328" height="689" fill="#567589" filter="url(#ed-shadow)"/>
    <rect x="151" y="46" width="1313" height="658" fill="url(#ed-tile)"/>
    <path d="M129 367H435Q470 367 470 331V304H1454M470 325V443H1454M150 443H470" stroke="#b2d8d8" strokeWidth="24" fill="none"/>
    <path d="M129 367H435Q470 367 470 331V304H1454M470 325V443H1454M150 443H470" stroke="#5ca5a9" strokeWidth="3" fill="none" strokeDasharray="18 9"/>
    <g fontSize="17" fontWeight="800" letterSpacing="2" fill="#45687a">
      <text x="190" y="350">AMBULANCE ENTRY</text><text x="221" y="399">EMERGENCY</text>
      <text x="1024" y="380">MAIN CORRIDOR</text>
      <path d="M997 374h-24m8 -8-8 8 8 8m244-8h24m-8-8 8 8-8 8" stroke="#45687a" fill="none" strokeWidth="4"/>
    </g>
    <g filter="url(#ed-shadow)">
      <rect x="588" y="335" width="325" height="76" rx="34" fill="#5b8f9c"/>
      <rect x="588" y="326" width="325" height="74" rx="34" fill="#fbffff" stroke="#aad1d6" strokeWidth="4"/>
      <rect x="608" y="340" width="285" height="44" rx="22" fill="#c3d5db"/>
      {[635,866].map(x=><use key={x} href="#ed-screen" x={x} y="374"/>)}
      <text x="750" y="369" textAnchor="middle" fontWeight="800" fontSize="17" fill="#34586d">Nurses’ station</text>
    </g>
    {[1330,1364,1398,1432].map(x=><use key={x} href="#ed-chair" x={x} y="385"/>)}
    {[175,430,1280].map(x=><use key={x} href="#ed-plant" x={x} y="428"/>)}
    <Walls x={144} y={48} w={1328}/>
    <Walls x={144} y={705} w={134}/><Walls x={361} y={705} w={696}/><Walls x={1140} y={705} w={332}/>
    {[320,1100].map((x,i)=><g key={x} transform={'translate('+x+' 702)'}>
      <rect x="-44" y="-15" width="88" height="29" fill="url(#ed-glass)" stroke="white" strokeWidth="4"/>
      <path d="M0 -14v26" stroke="#fff" strokeWidth="3"/>
      <rect x="-96" y="27" width="192" height="39" rx="8" fill="#23495d"/>
      <text y="53" textAnchor="middle" fill="white" fontSize="18" fontWeight="750">{i?'↓  Exit':'↑  Main entrance'}</text>
    </g>)}
    {[165,485,555,625,695,765,835,905,975,1270,1340,1410].map(x=><use key={x} href="#ed-tree" x={x} y="758"/>)}
  </>
}

function seat(i:number,n:number):Point{
  const [x,w,d,north]=plan[i]
  if(i===0)return [x+26+n*34,580]
  return [d-x>w/2?x+27+n*32:x+w-26-n*32,north?245:582]
}
function target(i:number,n:number):Point{
  const [x,w,,north]=plan[i]
  return [x+(i===2?57+n*100:45+n*(w-80)/3),north?172:664]
}
function Interior({i}:{i:number}){
  const [x,w,,north]=plan[i]
  const y=north?86:585
  return <g transform={'translate('+x+' '+y+')'}>
    {i===2?<>{[0,1,2,3,4].map(n=><g key={n} transform={'translate('+(n*100+55)+' 0)'}>
      <use href="#ed-bed" y="90"/>
      {n<4&&<><path d="M48 4v87" stroke="#76abb9" strokeWidth="9" strokeDasharray="7 2"/><path d="M46 4v87" stroke="#c1e4e7" strokeWidth="4"/></>}
      <use href="#ed-screen" transform="translate(-36 30) scale(.65)"/>
    </g>)}</>:i===7?<>{[50,145,238].map(v=><use key={v} href="#ed-bed" x={v} y="91"/>)}</>:
    i===0?<><use href="#ed-desk" x="25" y="85"/><use href="#ed-plant" x="284" y="82"/>
      {[0,1,2,3].map(n=><use key={n} href="#ed-chair" x={179+n*30} y="47"/>)}
      <path d="M86 8v26M73 21h26" stroke="#d64b61" strokeWidth="9"/></>:
    <g transform={'translate(4 -10) scale('+((w-10)/300)+' .87)'}><Equipment room={i}/></g>}
  </g>
}

const fit={z:1,x:0,y:0}
type Camera=typeof fit
function clampCamera({z,x,y}:Camera){
  return {z,x:Math.max(1500*(1-z),Math.min(0,x)),y:Math.max(798*(1-z),Math.min(0,y))}
}
function zoom(c:Camera,factor:number,x=750,y=399){
  const z=Math.max(1,Math.min(4,c.z*factor))
  return clampCamera({z,x:x-(x-c.x)*z/c.z,y:y-(y-c.y)*z/c.z})
}

export function Malrad({stations,flow,selected,select,open,marked,paused}:{
  stations:Station[];flow:Flow;selected:number|null;select:(i:number|null)=>void;open:(id:string)=>void;marked:number;paused:boolean
}){
  const canvas=useRef<SVGSVGElement>(null)
  const [camera,move]=useState(fit)
  const [follow,setFollow]=useState(true)
  const [dragging,drag]=useState(false)
  const start=useRef<{px:number;py:number;camera:Camera}|null>(null)
  const moved=useRef(false)
  const [tip,setTip]=useState('')
  const [hover,setHover]=useState<number|null>(null)
  useLayoutEffect(()=>{
    for(const animation of canvas.current?.getAnimations({subtree:true})??[]){
      if(paused)animation.pause()
      else if(animation.playState==='paused')animation.play()
    }
  },[paused])
  useLayoutEffect(()=>{
    const node=canvas.current!
    const wheel=(e:WheelEvent)=>{
      if(!e.ctrlKey)return
      e.preventDefault()
      setFollow(false)
      const bounds=node.getBoundingClientRect()
      move(c=>zoom(c,Math.exp(-e.deltaY*.0016),(e.clientX-bounds.left)*1500/bounds.width,(e.clientY-bounds.top)*798/bounds.height))
    }
    node.addEventListener('wheel',wheel,{passive:false})
    return ()=>node.removeEventListener('wheel',wheel)
  },[])
  useLayoutEffect(()=>{
    if(!follow)return
    if(marked<0){move(fit);return}
    const [x,w,,north]=plan[marked]
    move(clampCamera({z:1.45,x:750-1.45*(x+w/2),y:399-1.45*(north?158:590)}))
  },[marked,follow])
  const night=Number(flow.now.clock.split(':')[0])>=19||Number(flow.now.clock.split(':')[0])<7
  const shown=new Set<string>()
  const figures=new Map<string,{room:number;at:Point}>()
  const bays=new Map<string,number>()
  for(const r of flow.resources){
    if(r.type==='EXAM_BAY'&&r.busyPatient&&/^EX-[1-5]$/.test(r.id))bays.set(r.busyPatient,Number(r.id.slice(3))-1)
  }
  const people=stations.flatMap(({people,stages,name},i)=>{
    let seats=0,active=0
    return people.flatMap(p=>{
      if(shown.has(p.patientId))return []
      const stage=stages.find(s=>!['LAB_RESULT','IMAGING_REPORT'].includes(s.stage)&&p.currentStage?.split(', ').some(part=>part===s.label||part===s.label+' (waiting)'))
      if(!stage)return []
      const wait=p.currentStage?.split(', ').includes(stage.label+' (waiting)')??false
      const slot=wait?seats++:active++
      if(slot>=(wait?seatCount(i):i===2?5:3))return []
      shown.add(p.patientId)
      const bay=i===2&&!wait?bays.get(p.patientId):undefined
      const at=wait?seat(i,slot):target(i,bay??slot)
      if(!wait)figures.set(p.patientId,{room:i,at})
      const label=p.patientId+' · '+name+' · '+(wait?'Waiting':'In progress')+' · Priority '+p.priorityLevel+(p.minutesInEd!=null?' · '+p.minutesInEd+' min in ED':'')
      return [<g key={p.patientId} onMouseEnter={()=>setTip(label)} onMouseLeave={()=>setTip('')} onFocus={()=>setTip(label)} onBlur={()=>setTip('')}>
        <Figure at={at} inBed={bay!==undefined} waiting={wait} id={p.patientId} label={label} inspect={()=>open(p.patientId)}/>
      </g>]
    })
  })
  const occupied=new Set<string>()
  const staff=flow.resources.flatMap(r=>{
    if(r.kind!=='STAFF'||!r.busyPatient||occupied.has(r.busyPatient))return []
    const spot=figures.get(r.busyPatient)
    if(!spot)return []
    occupied.add(r.busyPatient)
    return [<Figure key={r.id} staff at={[spot.at[0]+28,spot.at[1]+4]} id={r.id} label={r.name+' · '+r.role}/>]
  })
  const over=hover===null?null:stations[hover]
  const manual=(factor:number)=>{setFollow(false);move(c=>zoom(c,factor))}
  return <div className={'malrad'+(paused?' frozen':'')+(night?' after-dark':'')}>
    <div className="ed-tools">
      <button aria-label="Zoom out" disabled={camera.z<=1} onClick={()=>manual(.8)}>−</button>
      <button title="Reset view" aria-label="Reset map zoom" onClick={()=>{setFollow(false);move(fit)}}>{camera.z===1?"100%":"Reset · "+Math.round(camera.z*100)+"%"}</button>
      <button aria-label="Zoom in" disabled={camera.z>=4} onClick={()=>manual(1.25)}>+</button>
      <button aria-pressed={follow} title="Focus the map when AI acts" onClick={()=>setFollow(!follow)}>Follow AI</button>
    </div>
    <svg ref={canvas} viewBox="0 0 1500 798" className={'ed-plan'+(dragging?' moving':'')} aria-label="Emergency department floor plan" role="group" tabIndex={0}
      onKeyDown={e=>{
        const direction:Record<string,Point>={ArrowLeft:[75,0],ArrowRight:[-75,0],ArrowUp:[0,75],ArrowDown:[0,-75]}
        const delta=direction[e.key]
        if(!delta||camera.z<=1)return
        e.preventDefault();setFollow(false)
        move(c=>clampCamera({...c,x:c.x+delta[0],y:c.y+delta[1]}))
      }}
      onPointerDown={e=>{
        moved.current=false
        if(e.button!==0||camera.z===1)return
        start.current={px:e.clientX,py:e.clientY,camera}
      }}
      onPointerMove={e=>{
        const origin=start.current
        if(!origin||!e.buttons)return
        const dx=e.clientX-origin.px,dy=e.clientY-origin.py
        if(Math.hypot(dx,dy)<5&&!moved.current)return
        moved.current=true
        e.currentTarget.setPointerCapture(e.pointerId)
        drag(true);setFollow(false);setHover(null);setTip('')
        const k=1500/e.currentTarget.getBoundingClientRect().width
        move(clampCamera({z:origin.camera.z,x:origin.camera.x+dx*k,y:origin.camera.y+dy*k}))
      }}
      onPointerUp={()=>{start.current=null;drag(false)}} onPointerCancel={()=>{start.current=null;drag(false)}}
      onClickCapture={e=>{if(moved.current&&e.detail){e.stopPropagation();moved.current=false}}}
      style={{touchAction:camera.z===1?'pan-y':'none',cursor:dragging?'grabbing':camera.z>1?'grab':'default'}}>
      <Fixtures/>
      <g className="ed-camera" style={{transform:'translate('+camera.x+'px,'+camera.y+'px) scale('+camera.z+')'}}>
        <Grounds/>
        {stations.map(({name,hot},i)=>{
          const [x,w,door,north]=plan[i]
          const y=north?62:490,edge=north?260:490
          const ink=marked===i?'#7342bd':hot?'#b63249':selected===i?'#275bb5':i===4||i===3?'#355a85':i===8||i===6?'#226554':'#136571'
          const toggle=()=>select(selected===i?null:i)
          const title=i===2?'Assessment · Treatment bays':i===7?'Bed holding':i===4?'Imaging · X-ray':i===3?'Laboratory':i===0?'Reception':name
          return <g key={name} role="button" tabIndex={0} aria-pressed={selected===i} aria-label={title+(hot?', bottleneck':'')}
            className="ed-zone" onClick={toggle} onMouseEnter={()=>setHover(i)} onMouseLeave={()=>setHover(null)}
            onFocus={()=>setHover(i)} onBlur={()=>setHover(null)}
            onKeyDown={e=>{if(['Enter',' '].includes(e.key)){e.preventDefault();toggle()}}}>
            <rect x={x} y={y} width={w} height={north?198:204} fill={ink} opacity={hot||marked===i?.16:.035}/>
            <Interior i={i}/>
            {Array.from({length:seatCount(i)},(_,n)=>{
              const [cx,cy]=seat(i,n)
              return <use key={n} href="#ed-chair" x={cx} y={cy}/>
            })}
            <path d={'M'+x+' '+y+'v'+(north?206:211)} stroke="#8da6b5" strokeWidth="14"/>
            <path d={'M'+(x-3)+' '+(y-11)+'v'+(north?207:213)} stroke="#fff" strokeWidth="9"/>
            <Walls x={x-7} y={edge} w={door-x-30}/>
            <Walls x={door+37} y={edge} w={x+w-door-37}/>
            <path d={'M'+(door-35)+' '+edge+'h70'} stroke={ink} strokeWidth="5" strokeDasharray="8 5"/>
            <rect x={x+12} y={north?54:676} width={w-24} height="32" rx="7" fill={ink}/>
            <text x={x+w/2} y={north?77:699} textAnchor="middle" fill="white" fontSize="20" fontWeight="750">{title}</text>
            <rect className="ed-outline" x={x+4} y={y-4} width={w-8} height={north?203:218} rx="6" fill="transparent" stroke={hot||selected===i||marked===i?ink:'transparent'} strokeWidth="5"/>
            {(hot||marked===i)&&<g transform={'translate('+(door-62)+' '+(north?267:455)+')'}><rect width="124" height="30" rx="12" fill={ink}/><text x="62" y="21" textAnchor="middle" fontSize="18" fontWeight="800" fill="white">{marked===i?'AI action':'Bottleneck'}</text></g>}
          </g>
        })}
        {people}{staff}
      </g>
    </svg>
    {!dragging&&(tip||over)&&<div className="ed-tip">{tip||over?.name+' · '+over?.waiting+' waiting · '+over?.active+' in progress'}</div>}
  </div>
}
function seatCount(i:number){
  const [x,w,d]=plan[i]
  return i===0?5:Math.min(5,Math.floor((Math.max(d-x,x+w-d)-46)/32))
}
