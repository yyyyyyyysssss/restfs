import { useEffect, useLayoutEffect, useRef, useState } from 'react'
import { useSearchParams } from 'react-router-dom'
import { Alert, App, Button, Dropdown, Empty, Select, Spin, type MenuProps } from 'antd'
import { ArrowUp, AudioLines, ChevronRight, Download, FileText, Folder, HardDrive, Play, RefreshCw, Trash2, Upload, FolderPlus, FolderUp, Ellipsis, Pencil, Info, LayoutGrid, Columns3, List, ArrowDownUp, Check } from 'lucide-react'
import { useQuery } from '@tanstack/react-query'
import { api, errorDetail, appLabel, bytes, cache, invalidate, tr, useApi, useDeletion, spaceName, type Instance, type Application, type Config } from './api'
import { SidePanel, Group, FileSummary, Properties } from './SidePanel'
import { MotionWall } from './Motion'
import { DetailButton, isMedia, MediaViewer } from './MediaViewer'

type Entry = { name: string; filename: string; directory: boolean; size: number; contentType: string; modifiedAt?: number }
type Props = { config: Config; apps: Application[]; upload: (folder?: string, directory?: boolean) => void }

function Cover({ item, url }: { item: Entry; url: string }) {
  const ref = useRef<HTMLDivElement>(null)
  const [visible, show] = useState(false)
  const [loaded, setLoaded] = useState(false)
  const [failed, fail] = useState(false)
  const video = /^video\//i.test(item.contentType)
  const image = /^image\//i.test(item.contentType) && isMedia(item.contentType)
  const Icon = video ? Play : /^audio\//i.test(item.contentType) ? AudioLines : FileText
  useEffect(() => {
    setLoaded(false)
    fail(false)
  }, [url])
  useEffect(() => {
    if (!video && !image) return
    const observer = new IntersectionObserver(entries => {
      if (entries.some(e => e.isIntersecting)) { show(true); observer.disconnect() }
    }, { rootMargin: '180px' })
    observer.observe(ref.current!)
    return () => observer.disconnect()
  }, [video, image])
  return <div ref={ref} className={'object-cover' + (video ? ' film' : '')}>
    {visible && image && !failed && <img className={loaded ? 'loaded' : undefined} src={url} alt="" decoding="async" onLoad={() => setLoaded(true)} onError={() => fail(true)} />}
    {visible && video && !failed && <video src={url} muted playsInline preload="metadata" onError={() => fail(true)} />}
    {(!image || failed) && <span><Icon size={30} strokeWidth={1.7}/></span>}
  </div>
}

export function directory(config: Config, query: URLSearchParams) {
  const id = query.get('storageId') || config.defaultStorageId || config.storageIds[0] || ''
  const buckets = config.instanceBuckets[id] || []
  const bucket = query.get('bucket') || buckets[0]
  const path = query.get('path') || ''
  const active = config.storageIds.includes(id) && buckets.includes(bucket)
  return { id, buckets, bucket, path, active }
}

export function Explorer({ config, apps, upload }: Props) {
  const [query, navigate] = useSearchParams()
  const { data: instances } = useApi<Instance[]>('storages')
  const { id, buckets, bucket, path, active } = directory(config, query)
  const instance = instances?.find(row => row.storageId === id)
  const space = spaceName(instance, bucket)
  const offsets = useRef(new Map<string,number>()).current
  const lastPath = useRef(path)
  const returning = lastPath.current.startsWith(path ? path + '/' : '') && lastPath.current !== path
  const trail = useRef<HTMLDivElement>(null)
  useLayoutEffect(() => {
    lastPath.current = path
    if (trail.current) trail.current.scrollLeft = trail.current.scrollWidth
  }, [id, bucket, path])
  const segments = path ? path.split('/') : []
  const go = (storageId: string, bucketName: string, folder = '') =>
    navigate({ storageId, bucket: bucketName, path: folder })
  return <>
    <div className="line wrap page-head explorer-head">
      <h1 className="grow">{tr('存储浏览器','Storage explorer')}</h1>
      <Select aria-label={tr('存储实例','Storage instance')} value={id} suffixIcon={<HardDrive size={16}/>}
        onChange={v => go(v, config.instanceBuckets[v][0])}
        options={config.storageIds.map(value => {
          const row = instances?.find(i => i.storageId === value)
          return { value, label: row ? row.name + ' · ' + row.type : value }
        })}/>
      {(buckets.length > 1 || !active) && <Select aria-label={tr('存储空间','Storage space')} value={bucket}
        options={buckets.map(value => ({ value, label: spaceName(instance, value) }))}
        onChange={v => go(id, v)}/>}
    </div>
    {!active ? <Alert type="warning" message={tr('请重新选择可用的实例和存储空间','Choose an enabled storage and space')} /> : <>
      <div className="line explorer-path">
        <Button aria-label={tr('上级目录','Up')} icon={<ArrowUp size={17}/>} disabled={!path}
          onClick={() => go(id, bucket, segments.slice(0,-1).join('/'))}/>
        <div ref={trail} className="line trail">
          {[space, ...segments].map((name, i) => <span key={i}>
            {i > 0 && <ChevronRight size={15}/>}
            <button aria-current={i === segments.length ? 'page' : undefined}
              onClick={() => go(id, bucket, segments.slice(0,i).join('/'))}>{name}</button>
          </span>)}
        </div>
      </div>
      <Directory key={JSON.stringify([id,bucket,path])} {...{id,bucket,space,path,apps,upload,offsets,returning}}
        enter={folder => go(id,bucket,folder)} />
    </>}
  </>
}

function Directory({ id, bucket, space, path, apps, enter, upload, offsets, returning }: {
  offsets: Map<string,number>; returning: boolean
  upload: (folder?: string, directory?: boolean) => void
  id: string; bucket: string; space: string; path: string; apps: Application[]; enter: (folder: string) => void
}) {
  const { message, modal } = App.useApp()
  const startDeletion = useDeletion()
  const [history, pages] = useState<string[]>([])
  const [detail, details] = useState<Entry>()
  const [media, select] = useState<Entry>()
  const [appId, selectApp] = useState<string>()
  const base = 'storages/' + id + '/objects'
  const params = new URLSearchParams({ bucket, path })
  if (history.length) params.set('cursor', history[history.length - 1])
  const listing = base + '?' + params
  const forceRefresh = useRef(false)
  const { data, isFetching, error, refetch } = useQuery({
    queryKey: [base, listing],
    staleTime: 0,
    queryFn: () => {
      const refresh = forceRefresh.current
      forceRefresh.current = false
      return api<{ items: Entry[]; next?: string; actions:string[] }>(listing + (refresh ? '&refresh=true' : ''))
    },
  })
  const scroll = useRef<HTMLDivElement>(null)
  const [back] = useState(returning)
  const loaded = !!data
  useLayoutEffect(() => {
    const node = scroll.current
    if (!node || !loaded) return
    node.scrollTop = offsets.get(listing) || 0
    return () => { offsets.set(listing,node.scrollTop) }
  }, [listing,loaded,offsets])
  function refreshDirectory() {
    if (isFetching) return
    void cache.invalidateQueries({ queryKey: [base], refetchType: 'none' })
    forceRefresh.current = true
    void refetch()
  }
  const preferenceKey = 'explorer:' + JSON.stringify([id,bucket,path])
  const [prefs, changePrefs] = useState<{view:string; sort:string; desc:boolean; first:boolean}>(() => {
    const defaults = {view:'masonry',sort:'name',desc:false,first:true}
    try { return {...defaults,...JSON.parse(localStorage.getItem(preferenceKey) || '{}')} }
    catch { return defaults }
  })
  function update(next: Partial<typeof prefs>) {
    const value = {...prefs,...next}
    changePrefs(value)
    localStorage.setItem(preferenceKey,JSON.stringify(value))
  }
  const compare = new Intl.Collator(undefined,{numeric:true,sensitivity:'base'}).compare
  const items = [...(data?.items || [])].sort((a,b) => {
    if (prefs.first && a.directory !== b.directory) return a.directory ? -1 : 1
    const diff = prefs.sort === 'size' ? a.size-b.size : prefs.sort === 'time' ? (a.modifiedAt||0)-(b.modifiedAt||0)
      : prefs.sort === 'type' ? compare(a.contentType||'',b.contentType||'') : 0
    return (diff || compare(a.filename,b.filename)) * (prefs.desc ? -1 : 1)
  })
  const files = items.filter(i => !i.directory)
  const [editor, edit] = useState<{item?:Entry; name:string; error?:string}>()
  const input = useRef<HTMLInputElement>(null)
  const saving = useRef(false)
  const composing = useRef(false)
  const supports = (action:string) => data?.actions.includes(action)
  const canRename = supports('RENAME')
  const canDelete = (item:Entry) => !item.directory || supports('RMDIR')
  const targets = apps.filter(a => a.status === 'ACTIVE' && a.locations.some(l => l.storageId === id && l.bucket === bucket) && ['UPLOAD','READ'].every(p => a.permissions.includes(p)))
  const target = targets.find(a => a.appId === appId) || targets[0]
  const full = (item: Entry) => path ? path + '/' + item.name : item.name
  const url = (item: Entry) => '/api/v1/admin/' + base + '/content?' + new URLSearchParams({ bucket, path:full(item) })
  function download(item: Entry) {
    const a = document.createElement('a')
    a.href = url(item) + '&download=true'
    a.download = item.filename
    a.click()
  }
  function remove(item: Entry) {
    const query = new URLSearchParams(params)
    query.set('path', full(item))
    query.set('size', String(item.size))
    modal.confirm({
      title: tr('永久删除文件？', 'Permanently delete file?'),
      content: <div style={{ overflowWrap:'anywhere' }}>
        <b>{item.filename}</b>
        <p>{id} · {space} · {full(item)}</p>
        {tr('将永久删除存储中的原件。文件记录会保留，依赖此文件的应用可能无法再读取它。','This permanently deletes the physical file. File records remain, and apps may lose access to the file.')}
      </div>,
      okText: tr('永久删除','Delete permanently'), okButtonProps: { danger:true },
      cancelText: tr('取消','Cancel'),
      onOk: () => {
        details(undefined)
        const key = JSON.stringify([id, bucket, full(item)])
        startDeletion([key], async () => {
          await api(base + '?' + query, undefined, 'DELETE')
          if (data?.items.length === 1 && !data.next && history.length)
            pages(current => current === history ? history.slice(0,-1) : current)
          message.success(tr('文件已删除','File deleted'))
        }, [base])
      },
    })
  }
  function link(item: Entry) {
    modal.confirm({
      title: tr('引用导入到 ', 'Reference in ') + appLabel(target),
      content: tr('文件保留在原位置，外部修改会影响读取。解除引用不会删除原件。', 'The original stays in place. External changes affect reads. Removing this reference keeps the original.'),
      onOk: async () => {
        try {
          await api(base + '/import', { appId: target.appId, bucket, path: full(item) })
          message.success(tr('已导入', 'Imported'))
          invalidate('files', 'overview')
          details(undefined)
        } catch (e) { message.error(errorDetail(e)) }
      },
    })
  }
  function begin(item?:Entry) {
    if (saving.current) return
    const root = tr('新建文件夹','New folder')
    let name = root
    let n = 2
    while (items.some(i => i.name === name)) name = root + ' (' + n++ + ')'
    edit({item, name:item?.name || name})
  }
  useEffect(() => {
    if (!editor || !input.current) return
    const el = input.current
    el.focus()
    const dot = el.value.lastIndexOf('.')
    el.setSelectionRange(0,editor.item && !editor.item.directory && dot > 0 ? dot : el.value.length)
    el.scrollIntoView({block:'nearest'})
  },[editor])
  useEffect(() => {
    function keys(e:KeyboardEvent) {
      if (editor || detail || media || document.querySelector('.ant-modal-wrap:not([style*="display: none"])') ||
          (e.target instanceof Element && e.target.closest('input,textarea,[contenteditable=true]'))) return
      if ((e.ctrlKey || e.metaKey) && e.shiftKey && e.key.toLowerCase() === 'n' && supports('MKDIR')) {
        e.preventDefault()
        begin()
      }
    }
    window.addEventListener('keydown',keys)
    return () => window.removeEventListener('keydown',keys)
  })
  async function commit() {
    if (!editor || saving.current || composing.current || !input.current) return
    const name = input.current.value.trim()
    const item = editor.item
    if (item?.name === name) return edit(undefined)
    saving.current = true
    try {
      if (!name || /[\\/:]/.test(name) || ['.','..'].includes(name)) throw Error(tr('名称无效','Invalid name'))
      if (items.some(i => i.name === name)) throw Error('Name already exists')
      await api(base+'/change',{bucket,path,action:item?'RENAME':'MKDIR',directory:item?.directory ?? true,
        name:item?.name || name,newName:item ? name : undefined})
      edit(undefined)
      invalidate(base)
    } catch (err) {
      const reason = (err as Error).message
      edit({item,name,error:reason === 'Name already exists' ? tr('名称已存在','Name already exists') : reason})
    } finally { saving.current = false }
  }
  const field = editor && <div className="inline-name">
    <input ref={input} defaultValue={editor.name} aria-label={tr('名称','Name')}
      onCompositionStart={() => composing.current=true} onCompositionEnd={() => composing.current=false}
      onBlur={() => void commit()} onKeyDown={e => {
        e.stopPropagation()
        if (e.nativeEvent.isComposing || composing.current) return
        if (e.key === 'Escape') { e.preventDefault(); edit(undefined) }
        if (e.key === 'Enter') { e.preventDefault(); void commit() }
      }}/>
    {editor.error && <small className="danger">{editor.error}</small>}
  </div>
  function open(item:Entry) {
    if (item.directory) enter(full(item))
    else if (isMedia(item.contentType)) select(item)
    else details(item)
  }
  function discard(item:Entry) {
    if (!item.directory) return remove(item)
    modal.confirm({title:tr('删除空文件夹？','Delete empty folder?'), content:full(item),okButtonProps:{danger:true},
      onOk:async () => {
        try {
          await api(base+'/change',{bucket,path,name:item.name,directory:true,action:'RMDIR'})
          if (items.length === 1 && history.length) pages(history.slice(0,-1))
          invalidate(base)
        } catch (e) {
          const reason = (e as Error).message
          message.error(reason === 'Folder is not empty' ? tr('文件夹不为空','Folder is not empty') : reason)
        }
      }})
  }
  const views = [
    {key:'masonry',label:tr('瀑布流','Masonry'),icon:<Columns3 size={16}/>},
    {key:'grid',label:tr('网格','Grid'),icon:<LayoutGrid size={16}/>},
    {key:'list',label:tr('列表','List'),icon:<List size={16}/>},
  ].map(v => ({...v,onClick:()=>update({view:v.key})}))
  const sort: MenuProps['items'] = [
    ...['name','size','time','type'].map((key,i) => ({key,label:tr(['名称','大小','修改时间','类型'][i],['Name','Size','Modified','Type'][i]),
      icon:prefs.sort===key?<Check size={15}/>:undefined,onClick:()=>update({sort:key})})),
    {type:'divider'},
    {key:'desc',label:tr('降序','Descending'),icon:prefs.desc?<Check size={15}/>:undefined,onClick:()=>update({desc:!prefs.desc})},
    {key:'first',label:tr('文件夹优先','Folders first'),icon:prefs.first?<Check size={15}/>:undefined,onClick:()=>update({first:!prefs.first})}
  ]
  function uploads(folder:string) {
    return [
      {key:'upload',icon:<Upload size={16}/>,label:tr('上传文件','Upload files'),onClick:()=>upload(folder)},
      {key:'folder',icon:<FolderUp size={16}/>,label:tr('上传文件夹','Upload folder'),onClick:()=>upload(folder,true)}
    ]
  }
  const blank:MenuProps['items'] = [
    {key:'create',icon:<FolderPlus size={16}/>,label:tr('新建文件夹','New folder'),disabled:!supports('MKDIR'),onClick:()=>begin()},
    ...uploads(path),{type:'divider'},
    {key:'view',label:tr('视图','View'),children:views},
    {key:'sort',label:tr('排序','Sort'),children:sort},
    {key:'refresh',icon:<RefreshCw size={16}/>,label:tr('刷新','Refresh'),onClick:refreshDirectory}
  ]
  function card(item:Entry) {
    const menu:MenuProps['items'] = [
      {key:'open',label:tr('打开','Open'),onClick:()=>open(item)},
      ...(item.directory ? uploads(full(item)) : [
        {key:'download',label:tr('下载','Download'),icon:<Download size={16}/>,onClick:()=>download(item)},
        {key:'info',label:tr('详情','Details'),icon:<Info size={16}/>,onClick:()=>details(item)}]),
      {type:'divider'},
      {key:'rename',label:tr('重命名','Rename'),icon:<Pencil size={16}/>,disabled:!canRename,onClick:()=>begin(item)},
      ...(canDelete(item) ? [{key:'delete',danger:true,label:item.directory?tr('删除空文件夹','Delete empty folder'):tr('删除','Delete'),
        icon:<Trash2 size={16}/>,onClick:()=>discard(item)}] : [])
    ]
    const folder = item.directory
    const caption = folder ? tr('文件夹','Folder') : bytes(item.size) + ' · ' + item.contentType.split('/').pop()?.split(';')[0].toUpperCase()
    return <div className="entry-shell" key={String(folder)+item.name} onContextMenu={e=>e.stopPropagation()}>
      <Dropdown trigger={['contextMenu']} menu={{items:menu}}>
        <article className={'object-card'+(folder?' directory-card':'')} onKeyDown={e=>{
          if (e.key==='F2' && canRename) {e.preventDefault();begin(item)}
          if (e.key==='Delete' && canDelete(item)) {e.preventDefault();discard(item)}
        }}>
          {editor?.item === item || (editor?.item && full(editor.item) === full(item)) ?
            <div className="edit-row">{folder?<Folder/>:<FileText/>}{field}</div> :
            <button className="object-main" onClick={()=>open(item)}>
              {folder ? <div className="object-cover"><Folder size={36} fill="currentColor"/></div> :
                <Cover item={item} url={url(item)}/>}
              <div className="object-caption">
                <b className="ellipsis" title={item.filename}>{item.filename}</b>
                <small>{caption}</small>
              </div>
              {prefs.view==='list' && <small className="mtime">{item.modifiedAt ? new Date(item.modifiedAt).toLocaleString() : '—'}</small>}
            </button>}
          <Dropdown trigger={['click']} menu={{items:menu}}>
            <button className="entry-more" aria-label={tr('更多操作','More actions')}><Ellipsis size={17}/></button>
          </Dropdown>
          {!folder && isMedia(item.contentType) && <DetailButton open={() => details(item)} />}
        </article>
      </Dropdown>
    </div>
  }
  return <>
    <div className="line explorer-summary wrap">
      <small className="grow">{items.length-files.length} {tr('个文件夹','folders')} · {files.length} {tr('个文件','files')}</small>
      <Dropdown trigger={['click']} menu={{items:sort}}><Button type="text" title={tr('排序','Sort')} icon={<ArrowDownUp size={17}/>}/></Dropdown>
      <Dropdown trigger={['click']} menu={{items:views,selectable:true,selectedKeys:[prefs.view]}}>
        <Button type="text" title={tr('视图','View')} icon={views.find(v=>v.key===prefs.view)?.icon}/>
      </Dropdown>
      <Button type="text" title={tr('新建文件夹','New folder')} disabled={!supports('MKDIR')} icon={<FolderPlus size={18}/>} onClick={()=>begin()}/>
      <Button type="primary" icon={<Upload size={16}/>} onClick={()=>upload()}>{tr('上传到此处','Upload here')}</Button>
      <Button type="text" aria-label={tr('刷新','Refresh')} loading={isFetching} icon={<RefreshCw size={16}/>} onClick={refreshDirectory}/>
    </div>
    <div ref={scroll} className={back ? 'directory-scroll returning' : 'directory-scroll'} key={listing} role="region" aria-label={tr('目录内容','Directory contents')} tabIndex={0}>
      <Dropdown trigger={['contextMenu']} menu={{items:blank}}>
        <div className="directory-space">
          {error ? <Alert type="error" message={errorDetail(error)}/> : !data ? <Spin/> : <>
            <MotionWall group={listing} order={JSON.stringify(items.map(item=>item.name))} className={'object-wall view-'+prefs.view}>
              {editor && !editor.item && <div className="object-card edit-row"><Folder fill="currentColor"/>{field}</div>}
              {items.map(card)}
            </MotionWall>
            {!items.length && !editor && <Empty description={tr('此目录没有可显示的内容','No items to display')} />}
          </>}
        </div>
      </Dropdown>
      {data && <>
        {(history.length > 0 || data.next) && <div className="line section">
          <Button disabled={!history.length} onClick={() => pages(history.slice(0,-1))}>{tr('上一页','Previous')}</Button>
          <Button disabled={!data.next} onClick={() => data.next && pages([...history,data.next])}>{tr('下一页','Next')}</Button>
        </div>}
      </>}
    </div>
    {media && <MediaViewer items={files.filter(i => isMedia(i.contentType))} selected={media}
      describe={i => ({ filename:i.filename, type:i.contentType, url:url(i) })} {...{select,details,download}}/>}
    <SidePanel icon={FileText} title={tr('文件详情','File details')} open={!!detail} onClose={() => details(undefined)} destroyOnHidden
      footer={detail && <>
        <Button danger type="text" icon={<Trash2 size={16}/>} onClick={() => remove(detail)}>{tr('删除','Delete')}</Button>
        <span className="grow"/>
        {isMedia(detail.contentType) && <Button icon={<Play size={15}/>} onClick={() => { select(detail); details(undefined) }}>{tr('预览','Preview')}</Button>}
        {['application/pdf','text/plain'].includes(detail.contentType) && <Button href={url(detail)} target="_blank">{tr('预览','Preview')}</Button>}
        <Button type="primary" onClick={() => download(detail)} icon={<Download size={16}/>}>{tr('下载','Download')}</Button>
      </>}>
      {detail && <>
        <FileSummary name={detail.filename} type={detail.contentType} size={detail.size}/>
        <Group title={tr('存储空间','Storage space')}>
          <Properties rows={{[tr('存储实例','Storage')]:id, [tr('空间','Space')]:space}}/>
          <Properties technical rows={{
            [tr('实际路径','Path')]:full(detail),
          }}/>
        </Group>
        <Group title={tr('引用导入','Import by reference')}>
          <div className="line">
            <Select className="grow" value={target?.appId} onChange={selectApp}
              placeholder={tr('暂无可导入的应用','No eligible app')}
              options={targets.map(a => ({ value:a.appId, label:appLabel(a) }))}/>
            <Button disabled={!target} onClick={() => link(detail)}>{tr('导入','Import')}</Button>
          </div>
        </Group>
      </>}
    </SidePanel>
  </>
}
