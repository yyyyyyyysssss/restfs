import { useEffect, useRef, useState } from 'react'
import { ChevronLeft, ChevronRight, Download, Info, X } from 'lucide-react'
import { Spin } from 'antd'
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
  useEffect(() => {
    if (source.url || !source.id) return
    let active = true
    sign(source.id).then(result => { if (active) setUrl(result.url) })
      .catch(e => { if (active) setError(e.message) })
    return () => { active = false }
  }, [source.id, source.url])
  function fail() { setError(tr('无法预览此格式，请下载后查看', 'Preview unavailable. Download to view.')) }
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
  const index = items.indexOf(selected)
  const source = describe(selected)
  const move = (step: number) => {
    if (index >= 0 && items[index + step]) select(items[index + step])
  }
  useEffect(() => {
    const el = dialog.current!
    el.showModal()
    return () => el.close()
  }, [])
  return <dialog ref={dialog} className="media-viewer" aria-label={source.filename}
    onCancel={() => select()} onKeyDown={e => {
      if (e.target instanceof HTMLMediaElement) return
      if (e.key === 'ArrowLeft') move(-1)
      if (e.key === 'ArrowRight') move(1)
    }}>
    <div className="media-bar">
      <b className="ellipsis">{source.filename}</b>
      {index >= 0 && <span>{index + 1} / {items.length}</span>}
      <button aria-label={tr('下载','Download')} onClick={() => download(selected)}><Download /></button>
      <button aria-label={tr('查看详情','Details')} onClick={() => { select(); details(selected) }}><Info /></button>
      <button aria-label={tr('关闭','Close')} onClick={() => select()}><X /></button>
    </div>
    <div className="media-stage" onClick={e => { if (e.target === e.currentTarget) select() }}>
      <Player key={source.url || source.id} source={source} />
    </div>
    {index > 0 && <button className="media-prev" aria-label={tr('上一个','Previous')} onClick={() => move(-1)}><ChevronLeft /></button>}
    {index >= 0 && index + 1 < items.length && <button className="media-next" aria-label={tr('下一个','Next')} onClick={() => move(1)}><ChevronRight /></button>}
  </dialog>
}
