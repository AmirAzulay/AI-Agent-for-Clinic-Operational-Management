import { useRef, useState } from 'react'

export default function ProjectFilm() {
  const player = useRef<HTMLVideoElement>(null)
  const [english, setEnglish] = useState(() => {
    try { return localStorage.getItem('ediq.filmLanguage') !== 'he' }
    catch { return true }
  })
  const resume = useRef<{time:number; playing:boolean} | null>(null)

  function switchFilm(next:boolean) {
    const video = player.current
    if (!video || next === english) return
    resume.current ??= {
      time: video.ended ? 0 : video.currentTime,
      playing: !video.paused && !video.ended
    }
    video.pause()
    setEnglish(next)
    try { localStorage.setItem('ediq.filmLanguage', next ? 'en' : 'he') }
    catch { /* Keep the choice in memory when storage is disabled. */ }
  }

  function restorePosition() {
    const video = player.current
    const saved = resume.current
    if (!video || !saved) return
    resume.current = null
    if (saved.time) video.currentTime = saved.time
    if (saved.playing) void video.play().catch(() => { /* Native controls allow manual playback. */ })
  }

  function showTeam() {
    const reduced = window.matchMedia('(prefers-reduced-motion: reduce)').matches
    document.getElementById('team')?.scrollIntoView({behavior: reduced ? 'instant' : 'smooth'})
  }

  return <figure className="project-film">
    <video ref={player} controls playsInline preload="metadata" poster={english ? '/ediq-en.jpg' : '/ediq-cover.jpg'}
      onEnded={()=>{
        if (!document.hidden && !document.fullscreenElement && (player.current?.getBoundingClientRect().bottom ?? 0)>0) showTeam()
      }}
      onLoadedMetadata={restorePosition} src={english ? '/ediq-en.mp4' : '/ediq.mp4'}
      aria-label={english ? 'EDIQ film with English narration' : 'EDIQ film with Hebrew narration'} />
    <figcaption><span>Project film · 1:30</span>
      <div role="group" aria-label="Film language" className="film-language">
        <button type="button" lang="he" aria-pressed={!english} onClick={()=>switchFilm(false)}>🇮🇱 עברית</button>
        <button type="button" lang="en" aria-pressed={english} onClick={()=>switchFilm(true)}>🇺🇸 English</button>
      </div>
    </figcaption>
    <button type="button" className="team-jump" onClick={showTeam} aria-controls="team">Meet the Team ↓</button>
  </figure>
}
