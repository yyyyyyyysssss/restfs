import type { ReactNode } from 'react'
import { App, Button, Drawer, Input, type DrawerProps } from 'antd'
import { AudioLines, Copy, FileText, Film, Image, X, type LucideIcon } from 'lucide-react'
import { bytes, tr } from './api'

export function SidePanel({ icon: Icon, title, footer, ...props }: DrawerProps & { icon: LucideIcon }) {
  return <Drawer {...props} rootClassName="rest-panel" size="min(504px, 100vw)"
    closable={{ placement: 'end' }} closeIcon={<X size={19}/>}
    title={<div className="panel-title"><span><Icon size={20}/></span>{title}</div>}
    footer={footer && <div className="panel-actions">{footer}</div>}/>
}

export function Group({ title, children }: { title: string; children: ReactNode }) {
  return <section className="panel-group"><h3>{title}</h3>{children}</section>
}

export function FileSummary({ name, type, size, thumbnail, children }: {
  name: string; type: string; size: number; thumbnail?: string; children?: ReactNode
}) {
  const Icon = type.startsWith('video/') ? Film : type.startsWith('image/') ? Image :
    type.startsWith('audio/') ? AudioLines : FileText
  return <div className="file-summary">
    <div className="summary-icon">
      <Icon size={30} strokeWidth={1.7}/>
      {thumbnail && <img src={thumbnail} alt="" onError={e => { e.currentTarget.hidden = true }}/>}
    </div>
    <div><h3>{name}</h3><small>{bytes(size)} · {type}</small></div>
    {children}
  </div>
}

export function Properties({ rows, technical }: { rows: Record<string, string>; technical?: boolean }) {
  const { message, modal } = App.useApp()
  async function copy(value: string) {
    try {
      await navigator.clipboard.writeText(value)
      message.success(tr('已复制', 'Copied'))
    } catch {
      modal.info({content:<Input.TextArea value={value} readOnly autoSize/>})
    }
  }
  return <dl className={technical ? 'properties technical' : 'properties'}>
    {Object.entries(rows).map(([label,value]) => <div key={label}>
      <dt>{label}</dt>
      <dd>{value || '—'}</dd>
      {value && value !== '—' && <Button type="text" size="small" aria-label={tr('复制','Copy ') + label}
        icon={<Copy size={14}/>} onClick={() => copy(value)}/>}
    </div>)}
  </dl>
}
