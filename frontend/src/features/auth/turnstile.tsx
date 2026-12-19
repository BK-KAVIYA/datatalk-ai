import { useEffect, useRef } from 'react'

interface TurnstileApi {
  render: (container: HTMLElement, options: { sitekey: string; callback: (token: string) => void; 'expired-callback'?: () => void; 'error-callback'?: () => void }) => string
  remove: (id: string) => void
}

declare global {
  interface Window { turnstile?: TurnstileApi }
}

const scriptUrl = 'https://challenges.cloudflare.com/turnstile/v0/api.js?render=explicit'
let loading: Promise<void> | undefined

function loadScript() {
  if (window.turnstile) return Promise.resolve()
  loading ??= new Promise<void>((resolve, reject) => {
    const existing = document.querySelector<HTMLScriptElement>(`script[src="${scriptUrl}"]`)
    const script = existing ?? Object.assign(document.createElement('script'), { src: scriptUrl, async: true })
    script.addEventListener('load', () => resolve())
    script.addEventListener('error', () => { loading = undefined; script.remove(); reject(new Error('Turnstile failed to load.')) })
    if (!existing) document.head.appendChild(script)
  })
  return loading
}

export function Turnstile({ siteKey, onToken }: { siteKey: string; onToken: (token: string | null) => void }) {
  const container = useRef<HTMLDivElement>(null)
  const callback = useRef(onToken)
  useEffect(() => { callback.current = onToken })
  useEffect(() => {
    let cancelled = false
    let widget: string | undefined
    loadScript().then(() => {
      if (cancelled || !container.current || !window.turnstile) return
      widget = window.turnstile.render(container.current, {
        sitekey: siteKey,
        callback: (token) => callback.current(token),
        'expired-callback': () => callback.current(null),
        'error-callback': () => callback.current(null),
      })
    }).catch(() => callback.current(null))
    return () => {
      cancelled = true
      if (widget !== undefined) window.turnstile?.remove(widget)
    }
  }, [siteKey])
  return <div ref={container} className="turnstile" />
}
