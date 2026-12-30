import { useState } from 'react'
import { App, Button, Input, InputNumber, Segmented, Switch, Progress } from 'antd'
import { Gauge, ArrowDownToLine, ArrowUpFromLine, FolderLock, Server, HardDrive, Database, Globe } from 'lucide-react'
import { api, bytes, errorDetail, tr } from './api'
import { Group, SidePanel } from './SidePanel'
import './resources.css'

type Numeric = 'uploadKiB' | 'downloadKiB' | 'uploads' | 'downloads' | 'rps' | 'freeMiB' | 'usedPercent' | 'quotaMiB' | 'maxFiles'
type Restriction = 'denyDelete' | 'denyOverwrite' | 'denyMove' | 'denyCopy'
type Policy = Record<Numeric, number> & Record<Restriction, boolean> & { davScope: string; folder: string }
type View = { policy: Policy; usage?: { bytes: number; files: number; pendingBytes: number; pendingFiles: number } }
type Props = { kind: 'node' | 'app' | 'storage'; id?: string; label?: string }

export function ResourceButton({kind, id = '', label}: Props) {
  const { message } = App.useApp()
  const [view, setView] = useState<View>()
  const [busy, setBusy] = useState(false)
  const [tab, setTab] = useState('traffic')
  const node = kind === 'node'
  const app = kind === 'app'
  const p = view?.policy
  const usage = view?.usage
  const url = 'resources/' + kind + '?id=' + encodeURIComponent(id)
  const title = node ? tr('节点资源', 'Node limits') : app ? tr('应用资源', 'App limits') : tr('存储限速', 'Storage limits')
  const change = (patch: Partial<Policy>) => {
    if (view) setView({...view, policy: {...view.policy, ...patch}})
  }
  async function request(save: boolean) {
    setBusy(true)
    try {
      const result = await api<View>(url, save ? p : undefined, save ? 'PUT' : 'GET')
      setTab('traffic')
      setView(save ? undefined : result)
      if (save) message.success(tr('资源设置已保存', 'Limits saved'))
    } catch (e) { message.error(errorDetail(e)) }
    finally { setBusy(false) }
  }
  const field = (name: Numeric, text: string, unit = '') =>
    <label className="limit-field">{text}
      <InputNumber aria-label={text} min={0} precision={0} controls={false} suffix={unit}
        max={name === 'usedPercent' ? 100 : name.endsWith('MiB') ? 8589934591 : 2147483647}
        placeholder={tr('不限','Unlimited')} value={p?.[name] || null} onChange={value => change({[name]:value ?? 0})}/>
    </label>
  const toggle = (name: Restriction, text: string) =>
    <label className="limit-toggle">{text}<Switch aria-label={text} size="small" checked={!p?.[name]}
      onChange={checked => change({[name]: !checked})}/></label>
  const tabs = [{label:tr('流量与并发','Traffic'),value:'traffic',icon:<Gauge size={15}/>}]
  if (node) tabs.push({label:tr('磁盘保护','Disk'),value:'disk',icon:<HardDrive size={15}/>})
  if (app) tabs.push(
    {label:tr('托管配额','Quota'),value:'quota',icon:<Database size={15}/>},
    {label:'WebDAV',value:'dav',icon:<Globe size={15}/>},
  )
  return <span className="resource-entry" onClick={e => e.stopPropagation()} onKeyDown={e => e.stopPropagation()}>
    <Button type={node ? 'default' : 'text'} size={node ? 'middle' : 'small'} icon={<Gauge size={15}/>}
      aria-label={title} loading={busy && !view} onClick={() => request(false)}>
      {node ? title : app ? tr('资源','Limits') : tr('限速','Limits')}
    </Button>
    <SidePanel icon={Gauge} title={title} open={!!view} onClose={() => !busy && setView(undefined)}
      footer={<><Button disabled={busy} onClick={() => setView(undefined)}>{tr('取消','Cancel')}</Button>
        <Button type="primary" loading={busy} onClick={() => request(true)}
          disabled={p?.davScope === 'CUSTOM' && !p.folder.trim()}>{tr('保存设置','Save limits')}</Button></>}>
      {p && <div className="resource-settings">
        <div className="limit-scope"><Server size={16}/><strong>{label || tr('所有节点','All nodes')}</strong>
          <small>{tab === 'quota' ? tr('跨节点共享','Cluster-wide') : tab === 'dav' ? tr('全部空间','All spaces') : tr('每节点独立','Per node')}</small></div>
        {tabs.length > 1 && <div className="limit-tabs" role="tablist">
          {tabs.map(t => <button key={t.value} type="button" role="tab" aria-selected={tab === t.value}
            onClick={() => setTab(t.value)}>{t.icon}<span>{t.label}</span></button>)}
        </div>}
        <div key={tab} className="limit-body">
          {tab === 'traffic' && <>
            <Group title={tr('传输带宽','Shared bandwidth')}>
              <div className="limit-pair">
                <div><ArrowUpFromLine/>{field('uploadKiB',tr('上传速度','Upload'),'KiB/s')}</div>
                <div><ArrowDownToLine/>{field('downloadKiB',tr('下载速度','Download'),'KiB/s')}</div>
              </div>
              <p>{tr('同一节点上的传输共享带宽。下载受限时由 RestFS 代理。','Transfers share bandwidth on each node. Limited downloads use the RestFS proxy.')}</p>
            </Group>
            <Group title={tr('并发与频率','Concurrency & requests')}>
              <div className="limit-pair">{field('uploads',tr('同时上传','Active uploads'))}{field('downloads',tr('同时下载','Active downloads'))}</div>
              {field('rps',tr('每秒请求上限','Requests per second'),'req/s')}
              <p>{tr('每个分片占用一个传输名额。超出并发或请求上限时返回 429。','Each part takes one slot. Excess requests receive HTTP 429.')}</p>
            </Group>
          </>}
          {tab === 'disk' && <Group title={tr('本地磁盘水位','Local disk watermarks')}>
            {field('freeMiB',tr('最低可用空间','Minimum free space'),'MiB')}
            {field('usedPercent',tr('最高使用率','Maximum usage'),'%')}
            <p>{tr('检查数据、暂存与临时目录所在磁盘。触发任一条件时暂停新写入，仍可下载和清理文件。','Data, staging and temporary disks are checked. Either limit blocks uploads while reads and cleanup remain available.')}</p>
          </Group>}
          {tab === 'quota' && usage && <Group title={tr('托管文件','Managed files')}>
            <div className="limit-usage"><strong>{bytes(usage.bytes)}</strong> · {usage.files} {tr('个文件','files')}
              <Progress percent={p.quotaMiB ? Math.min(100,(usage.bytes+usage.pendingBytes)/1048576/p.quotaMiB*100) : 0}
                showInfo={false} strokeColor="var(--violet)" size="small"/>
              <small>{tr('分片预留','Reserved')}　{bytes(usage.pendingBytes)} · {usage.pendingFiles} {tr('个文件','files')}</small>
            </div>
            {field('quotaMiB',tr('容量上限','Capacity'),'MiB')}
            {field('maxFiles',tr('文件数量上限','File count'))}
            <p>{tr('所有空间共享配额，包含未完成的上传。外部引用和 WebDAV 目录中的原始文件不计入。','Includes pending uploads across spaces. External references and raw WebDAV files are excluded.')}</p>
          </Group>}
          {tab === 'dav' && <>
            <Group title={tr('可见目录','Visible directory')}>
              <Segmented block value={p.davScope} options={[
                {label:tr('整个空间','Full'),value:'FULL'}, {label:tr('应用专属','App only'),value:'APP'},
                {label:tr('指定目录','Custom'),value:'CUSTOM'}]} onChange={davScope => change({davScope})}/>
              {p.davScope === 'CUSTOM' && <Input style={{marginTop:12}} aria-label={tr('目录','Folder')} placeholder="team/files"
                value={p.folder} onChange={e => change({folder:e.target.value})}/>}
              <p><FolderLock size={14}/> {p.davScope === 'FULL' ? tr('可访问空间根目录，可能包含其他应用的文件。','The root may contain files from other apps.') :
                p.davScope === 'APP' ? tr('首次写入时创建 ','Created on first write ') + 'dav-' + id :
                tr('使用每个空间下已存在的相对目录。','Use an existing relative folder in each space.')}</p>
            </Group>
            <Group title={tr('读写模式下允许','Allowed in read/write mode')}>
              {toggle('denyOverwrite',tr('覆盖已有文件','Overwrite'))}
              {toggle('denyDelete',tr('删除','Delete'))}
              {toggle('denyMove',tr('移动与重命名','Move and rename'))}
              {toggle('denyCopy',tr('复制','Copy'))}
              <p>{tr('关闭覆盖可能影响 RaiDrive 的分段写入。','Disabling overwrite may prevent ranged writes in RaiDrive.')}</p>
            </Group>
          </>}
          {tab !== 'dav' && <p>{tr('留空或填 0 表示不限。多层限制同时生效。','Blank or zero means unlimited. All applicable limits apply.')}</p>}
        </div>
      </div>}
    </SidePanel>
  </span>
}
