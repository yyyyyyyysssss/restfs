import { useEffect, useRef, useState } from 'react'
import { ChevronLeft, ChevronRight, Download, Info, X } from 'lucide-react'
import { Spin } from 'antd'
import { reduced } from './Motion'
import { sign, tr } from './api'

export function isMedia(type: string) {
  return /^(image\/(jpeg|png|webp|gif|avif|bmp)$|video\/|audio\/)/i.test(type.split(';')[0].trim())
}

export function DetailButton({ open }: { open: () => void }) {
  const title = tr('查看详情', 'Details')
  return <button className="media-info" type="button" title={title} aria-label={title}
    onClick={e => { e.stopPropagation(); open() }}><Info size={17} /></button>
}

type Source = { filename: string; type: string; url?: string; id?: string }

function Player({ source }: { source: Source }) {
  const [url, setUrl] = useState(source.url)
  const [error, setError] = useState('')
  const retried = useRef(false)
  useEffect(() => {
    if (source.url || !source.id) return
    let active = true
    sign(source.id).then(result => { if (active) setUrl(result.url) })
      .catch(e => { if (active) setError(e.message) })
    return () => { active = false }
  }, [source.id, source.url])
  async function fail(event: React.SyntheticEvent<HTMLMediaElement | HTMLImageElement>) {
    const element = event.currentTarget
    const code = element instanceof HTMLMediaElement ? element.error?.code : undefined
    if (code === 1) return
    if (code === 3) {
      setError(tr('媒体解码失败，请检查文件或浏览器的编码支持', 'Decoding failed. Check the file and browser codec support.'))
      return
    }
    // MediaError hides HTTP status. Probe the same console route only on failure.
    if (source.url?.startsWith('/api/v1/admin/') && element instanceof HTMLMediaElement) {
      try {
        const response = await fetch(source.url, { headers: { Range: 'bytes=0-0' }, signal: AbortSignal.timeout(8000) })
        void response.body?.cancel()
        if (!response.ok) {
          setError(tr('媒体读取失败', 'Media request failed') + ' (HTTP ' + response.status + ')')
          return
        }
        if (response.status !== 206 || !response.headers.get('Content-Range')?.startsWith('bytes 0-0/')) {
          setError(tr('服务器未正确返回分段数据', 'Invalid byte range response'))
          return
        }
        if (!retried.current && element.isConnected && element.currentTime === 0) {
          retried.current = true
          element.load()
          return
        }
      } catch {
        setError(tr('媒体请求失败或超时，请稍后重试', 'Media request failed or timed out. Try again.'))
        return
      }
    }
    setError(code === 2 ? tr('媒体传输中断，请重试', 'Media transfer interrupted. Try again.')
      : tr('无法加载媒体，请重试或下载后查看', 'Unable to load media. Retry or download to view.'))
  }
  if (error) return <p>{error}</p>
  if (!url) return <Spin size="large" />
  if (/^video\//i.test(source.type)) return <video controls playsInline autoPlay src={url} onError={fail} />
  if (/^audio\//i.test(source.type)) return <audio controls autoPlay src={url} onError={fail} />
  return <img alt={source.filename} src={url} onError={fail} />
}

export function MediaViewer<T>({ items, selected, describe, select, details, download }: {
  items: T[]; selected: T; describe: (item: T) => Source; select: (item?: T) => void
  details: (item: T) => void; download: (item: T) => void
}) {
  const dialog = useRef<HTMLDialogElement>(null)
  const closing = useRef(false)
  function dismiss() {
    const el = dialog.current
    if (!el || reduced()) return select()
    if (closing.current) return
    closing.current = true
    const exit = el.animate([{ opacity: 1, scale: '1' }, { opacity: 0, scale: '.92' }],
      {duration: 145, easing: 'ease-in', fill: 'forwards'})
    exit.onfinish = () => { if (el.open) select() }
  }
  const index = items.indexOf(selected)
  const source = describe(selected)
  const move = (step: number) => {
    if (index >= 0 && items[index + step]) select(items[index + step])
  }
  useEffect(() => {
    const el = dialog.current!
    const origin = document.activeElement?.closest('.file, .object-card')?.getBoundingClientRect()
    if (origin) el.style.transformOrigin = (origin.left+origin.width/2)+'px '+(origin.top+origin.height/2)+'px'
    el.showModal()
    return () => el.close()
  }, [])
  return <dialog ref={dialog} className="media-viewer" aria-label={source.filename}
    onCancel={e => {e.preventDefault(); dismiss()}} onKeyDown={e => {
      if (e.target instanceof HTMLMediaElement) return
      if (e.key === 'ArrowLeft') move(-1)
      if (e.key === 'ArrowRight') move(1)
    }}>
    <div className="media-bar">
      <b className="ellipsis">{source.filename}</b>
      {index >= 0 && <span>{index + 1} / {items.length}</span>}
      <button aria-label={tr('下载','Download')} onClick={() => download(selected)}><Download /></button>
      <button aria-label={tr('查看详情','Details')} onClick={() => { select(); details(selected) }}><Info /></button>
      <button aria-label={tr('关闭','Close')} onClick={dismiss}><X /></button>
    </div>
    <div className="media-stage" onClick={e => { if (e.target === e.currentTarget) dismiss() }}>
      <Player key={source.url || source.id} source={source} />
    </div>
    {index > 0 && <button className="media-prev" aria-label={tr('上一个','Previous')} onClick={() => move(-1)}><ChevronLeft /></button>}
    {index >= 0 && index + 1 < items.length && <button className="media-next" aria-label={tr('下一个','Next')} onClick={() => move(1)}><ChevronRight /></button>}
  </dialog>
}
