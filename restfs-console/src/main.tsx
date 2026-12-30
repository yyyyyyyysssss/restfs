import { lazy, Suspense, useEffect, useMemo, useState, useRef, useLayoutEffect } from 'react'
import { signalUpload, useNavigation } from './Motion'
import { createRoot } from 'react-dom/client'
import { HashRouter, NavLink, Route, Routes, useLocation, useNavigate } from 'react-router-dom'
import { QueryClientProvider, useQuery } from '@tanstack/react-query'
import { Alert, App, Button, ConfigProvider, Dropdown, Input, Select, Spin, Tooltip, theme } from 'antd'
import zhCN from 'antd/locale/zh_CN'
import enUS from 'antd/locale/en_US'
import {
  ArrowRight,
  ArrowUpDown,
  Boxes,
  ChartNoAxesCombined,
  CloudUpload,
  FolderOpen,
  FolderSearch,
  HardDrive,
  Languages,
  LogOut,
  Moon,
  Sun,
  UserRound,
} from 'lucide-react'
import { api, errorDetail, appLabel, cache, prefs, tr, useApi, useSpaces, who, type Application, type Config, type Session } from './api'
import { Art, Brand } from './Art'
import { Explorer, directory } from './Explorer'
import { Files } from './Files'
import { Applications, Sessions, Storage } from './Management'
import { Transfers } from './Transfer'
import { add, clearQueue, queue, restore, showQueue, type Target, type Conflict } from './queue'
import './style.css'
import './motion.css'
const Overview = lazy(() => import('./Overview'))

function Preferences() {
  const { en, dark } = prefs()
  function toggleTheme(e: React.MouseEvent<HTMLElement>) {
    const next = !dark
    const apply = () => {
      localStorage.theme = next ? 'dark' : 'light'
      document.documentElement.dataset.theme = next ? 'dark' : 'light'
      prefs.setState({ dark: next })
    }
    const start = (document as Document & { startViewTransition?: (cb: () => void) => { ready: Promise<void> } })
      .startViewTransition
    if (!start || window.matchMedia('(prefers-reduced-motion: reduce)').matches) {
      apply()
      return
    }
    const rect = e.currentTarget.getBoundingClientRect()
    const x = e.clientX || rect.left + rect.width / 2
    const y = e.clientY || rect.top + rect.height / 2
    const r = Math.hypot(Math.max(x, innerWidth - x), Math.max(y, innerHeight - y))
    const transition = start.call(document, apply)
    transition.ready.then(() => {
      document.documentElement.animate(
        { clipPath: [`circle(0px at ${x}px ${y}px)`, `circle(${r}px at ${x}px ${y}px)`] },
        { duration: 420, easing: 'cubic-bezier(0.22, 1, 0.36, 1)', pseudoElement: '::view-transition-new(root)' },
      )
    }).catch(() => {})
  }
  return (
    <>
      <Tooltip title={en ? '切换为中文' : 'English'}>
        <Button
          type="text"
          aria-label="language"
          icon={<Languages size={18} />}
          onClick={() => {
            localStorage.lang = en ? 'zh' : 'en'
            prefs.setState({ en: !en })
          }}
        />
      </Tooltip>
      <Tooltip title={tr('切换主题', 'Theme')}>
        <Button
          className="theme-btn"
          type="text"
          aria-label="theme"
          icon={dark ? <Sun size={18} /> : <Moon size={18} />}
          onClick={toggleTheme}
        />
      </Tooltip>
    </>
  )
}
function Login() {
  const [token, setToken] = useState(''),
    [busy, setBusy] = useState(false),
    [error, setError] = useState<React.ReactNode>('')
  async function submit() {
    setBusy(true)
    setError('')
    try {
      const data = await api<Session>('auth/login', { token: token.trim() })
      cache.setQueryData(who, data)
    } catch (e) {
      setError(errorDetail(e))
    } finally {
      setBusy(false)
    }
  }
  return (
    <div className="gate">
      <div className="scene">
        <Brand />
        <Art />
        <div className="scene-copy">
          <div className="kicker">
            <span />
            RESTFS &nbsp; / &nbsp; CONSOLE
          </div>
          <h1>{tr('文件，各归其位。', 'A place for every file.')}</h1>
          <p>
            {tr('在同一个空间里，浏览、传输和分享文件。', 'Browse, transfer and share across your storage.')}
          </p>
        </div>
      </div>
      <div className="login">
        <div className="prefs">
          <Preferences />
        </div>
        <form
          onSubmit={(e) => {
            e.preventDefault()
            submit()
          }}
        >
          <div className="small-brand">
            <Brand />
          </div>
          <div className="kicker">ADMIN &nbsp; / &nbsp; 01</div>
          <h1>{tr('登录控制台', 'Sign in')}</h1>
          <p>{tr('使用管理令牌进入 RestFS 文件空间', 'Use your admin token to enter RestFS.')}</p>
          <label>
            {tr('管理令牌', 'Admin token')}
            <Input.Password
              autoComplete="current-password"
              placeholder="RESTFS_ADMIN_TOKEN"
              size="large"
              value={token}
              onChange={(e) => setToken(e.target.value)}
            />
          </label>
          {error && <Alert title={error} type="error" showIcon />}
          <Button htmlType="submit" type="primary" loading={busy} size="large" block disabled={!token.trim()}>
            {tr('进入工作区', 'Open workspace')} <ArrowRight size={18} />
          </Button>
        </form>
        <small>RestFS &nbsp; · &nbsp; Console</small>
      </div>
    </div>
  )
}
async function readDrop(entries: FileSystemEntry[]) {
  const files: File[] = []
  const folders = new Map<File,string>()
  async function visit(entry: FileSystemEntry, parent: string) {
    if (entry.isFile) {
      const file = await new Promise<File>((ok, fail) => (entry as FileSystemFileEntry).file(ok,fail))
      files.push(file)
      if (parent) folders.set(file,parent)
    } else if (entry.isDirectory) {
      const reader = (entry as FileSystemDirectoryEntry).createReader()
      const path = [parent,entry.name].filter(Boolean).join('/')
      while (true) {
        const batch = await new Promise<FileSystemEntry[]>((ok,fail) => reader.readEntries(ok,fail))
        if (!batch.length) break
        for (const child of batch) await visit(child,path)
      }
    }
  }
  for (const entry of entries) await visit(entry,'')
  return { files, folders }
}

function UploadIndicator() {
  const progress = queue(({jobs}) => {
    let sent = 0, total = 0, active = false
    for (const job of jobs) {
      if (!['PREPARING','UPLOADING','CHECKING','MERGING','WAITING'].includes(job.phase)) continue
      active = true
      sent += job.progress?.uploadedBytes || 0
      total += job.progress?.totalBytes || job.file?.size || 0
    }
    return active ? Math.min(100, Math.floor(100 * sent / (total || 1))) : -1
  })
  return <>
    <CloudUpload size={20} />
    {progress >= 0 && <svg className="upload-ring" viewBox="0 0 36 36" aria-hidden="true">
      <circle cx="18" cy="18" r="16" pathLength="100" strokeDasharray={progress+' 100'}/>
    </svg>}
  </>
}

function Workspace() {
  const { data: apps, error } = useApi<Application[]>('apps')
  const space = useSpaces()
  const { data: config, error: configError } = useApi<Config>('storage-config')
  const location = useLocation(),
    navigate = useNavigate()
  const { message, modal } = App.useApp()
  const { app } = prefs()
  const [drag, setDrag] = useState(false)
  const [conflict, setConflict] = useState<Conflict>(() =>
    ['rename','ask'].includes(localStorage.conflict) ? localStorage.conflict as Conflict : 'skip')
  const [deduplicate, setDeduplicate] = useState(localStorage.deduplicate === 'true')
  function policy(value: Conflict) {
    const apply = () => {
      setConflict(value)
      localStorage.conflict = value === 'replace' ? 'skip' : value
    }
    if (value === 'replace') modal.confirm({title:tr('本次会话自动覆盖同名文件？','Overwrite existing files this session?'),
      content:tr('仅影响存储浏览器。原文件将被替换，刷新后恢复跳过。','Explorer only. Originals will be replaced. Reload to reset.'),
      okButtonProps:{danger:true},onOk:apply})
    else apply()
  }
  const [override, choose] = useState('')
  const picker = useRef<HTMLInputElement>(null)
  const navigation = useNavigation(location.pathname, !!apps && !!config && !error && !configError)
  const open = queue(s => s.open)
  const count = queue(s => s.jobs.filter(j => !['COMPLETED','CANCELED','SKIPPED'].includes(j.phase)).length)
  const managed = ['/', '/transfers'].includes(location.pathname)
  const current = apps?.find(a => a.appId === app)
  const locations = current?.locations || []
  const primary = locations.find(l => l.space === 'default')
  const dest = locations.find(l => l.space === override) || primary
  const folder = config && location.pathname === '/explorer' ? directory(config, new URLSearchParams(location.search)) : undefined
  const enabled = !!dest && config?.instanceBuckets[dest.storageId]?.includes(dest.bucket)
  const target: Target | undefined = folder?.active
    ? { mode:'DIRECT', conflict, storageId:folder.id, bucket:folder.bucket, path:folder.path }
    : managed && current?.status === 'ACTIVE' && enabled && current.permissions.includes('UPLOAD') && current.permissions.includes('GRANT')
      ? { mode:'MANAGED', appId:current.appId, space:dest.space,
          label:space(dest.storageId,dest.bucket), visibility:current.defaultVisibility, deduplicate:deduplicate && current.permissions.includes('CHECK') }
      : undefined
  const hint = !current ? tr('请先选择应用','Select a workspace first') :
    !enabled ? tr('存储空间不可用，请选择其他空间','Location unavailable. Select another location.') :
    tr('当前应用未启用上传或授权直传','This workspace cannot upload')
  const chosenTarget = useRef<Target | undefined>(undefined)
  function pick(path?: string, directory = false) {
    if (!target || !picker.current) return message.warning(hint)
    chosenTarget.current = target.mode === 'DIRECT' && path !== undefined ? {...target, path} : target
    picker.current.toggleAttribute('webkitdirectory',directory)
    picker.current.click()
  }
  const upload = () => pick()
  function submit(files: File[], folders?: Map<File,string>, destination = target, origin?: {x:number; y:number}) {
    const target = destination
    if (!target || !config) return
    const max = target.mode === 'DIRECT' ? config.limits.maxFileSize : Math.min(current!.maxSize, config.limits.maxFileSize)
    const accepted = files.filter(f => f.size <= max)
    if (accepted.length < files.length) message.warning(tr('已跳过超出大小限制的文件','Skipped oversized files'))
    if (accepted.length) {
      add(accepted, target, folders)
      signalUpload(origin)
    }
  }
  useEffect(() => {
    if (!apps) return
    if (app && !current) prefs.setState({ app: apps.find(a => a.status === 'ACTIVE')?.appId || '' })
    for (const a of apps) void restore(a.appId)
  }, [apps])
  useEffect(() => { choose('') }, [app, primary?.storageId, primary?.bucket])
  useEffect(() => {
    const route = window.location.hash
    const blocked = () => route !== window.location.hash || !!document.querySelector('dialog[open], .ant-modal-wrap:not([style*="display: none"]), .ant-drawer-open')
    function over(e: DragEvent) {
      if (!e.dataTransfer?.types.includes('Files')) return
      e.preventDefault()
      const allowed = !!target && !blocked()
      e.dataTransfer.dropEffect = allowed ? 'copy' : 'none'
      setDrag(allowed)
    }
    function leave(e: DragEvent) { if (!e.relatedTarget) setDrag(false) }
    function drop(e: DragEvent) {
      if (!e.dataTransfer?.types.includes('Files')) return
      e.preventDefault()
      setDrag(false)
      if (!target || blocked()) return
      const origin = {x:e.clientX, y:e.clientY}
      const entries = Array.from(e.dataTransfer.items || [], i => i.webkitGetAsEntry?.()).filter((v): v is FileSystemEntry => !!v)
      if (entries.some(entry => entry.isDirectory)) {
        void readDrop(entries).then(({files,folders}) => {
          if (!files.length) return message.info(tr('目录中没有文件','No files in folder'))
          submit(files,folders,target,origin)
        }).catch(() => message.error(tr('无法读取目录','Cannot read folder')))
      } else submit(Array.from(e.dataTransfer.files),undefined,target,origin)
    }
    function paste(e: ClipboardEvent) {
      if (!target || blocked() || !e.clipboardData?.files.length ||
          (e.target instanceof Element && e.target.closest('input, textarea, [contenteditable=true]'))) return
      e.preventDefault()
      submit(Array.from(e.clipboardData.files))
    }
    window.addEventListener('dragover', over)
    window.addEventListener('dragleave', leave)
    window.addEventListener('drop', drop)
    window.addEventListener('paste', paste)
    return () => {
      window.removeEventListener('dragover', over)
      window.removeEventListener('dragleave', leave)
      window.removeEventListener('drop', drop)
      window.removeEventListener('paste', paste)
    }
  })
  async function logout() {
    if (queue.getState().jobs.some(j => j.task || j.request || ['WAITING','PREPARING'].includes(j.phase)))
      return message.warning(tr('请先完成或取消传输', 'Finish or cancel transfers first'))
    await api('auth/logout', {})
    window.dispatchEvent(new Event('restfs-logout'))
  }
  if (error || configError) return <Alert type="error" title={errorDetail(error || configError)} />
  if (!apps || !config)
    return (
      <div className="center">
        <Spin />
      </div>
    )
  const nav = [
    ['/', tr('文件', 'Files'), FolderOpen],
    ['/transfers', tr('传输', 'Transfers'), ArrowUpDown],
    ['/apps', tr('应用', 'Apps'), Boxes],
    ['/explorer', tr('浏览器', 'Explorer'), FolderSearch],
    ['/storage', tr('存储', 'Storage'), HardDrive],
    ['/overview', tr('概览', 'Overview'), ChartNoAxesCombined],
  ] as const
  return (
    <>
      <header>
        <div className="top">
          <Brand />
          <nav ref={navigation}>
            {nav.map(([to, title, I]) => (
              <NavLink to={to} key={to} end onClick={() => showQueue(false)}>
                <I size={17} />
                {title}
              </NavLink>
            ))}
          </nav>
          <div className="line actions">
            <Select className="workspace-switch" aria-label={tr('切换应用','Workspace')} variant="borderless"
              value={app} popupMatchSelectWidth={220} onChange={v => prefs.setState({app:v})}
              options={[...apps.map(a => ({value:a.appId,label:appLabel(a)})),
                {value:'',label:tr('全部应用','All apps')}]}/>
            <Preferences />
            <Button
              className="bell"
              type="text"
              aria-label="queue"
              onClick={() => showQueue(!open)}
              icon={<UploadIndicator />}
            />
            {count > 0 && <small key={count} className="badge">{count}</small>}
            <Dropdown
              trigger={['click']}
              menu={{
                items: [
                  { key: 'id', label: 'Administrator', disabled: true },
                  { key:'duplicate', label:tr('目录重名处理','Name conflicts'), children:
                    (['skip','rename','ask','replace'] as const).map((v,i) => ({
                      key:v, label:(conflict === v ? '✓ ' : '') +
                        tr(['跳过','自动重命名','每次询问','覆盖'][i],['Skip','Rename','Ask','Overwrite'][i]),
                      onClick:() => policy(v)
                    })) },
                  { key:'check', label:(deduplicate ? '✓ ' : '') + tr('托管上传查重','Deduplicate managed uploads'),
                    onClick:() => {localStorage.deduplicate = String(!deduplicate);setDeduplicate(!deduplicate)} },
                  {
                    key: 'out',
                    icon: <LogOut size={15} />,
                    label: tr('退出登录', 'Sign out'),
                    onClick: () => modal.confirm({ title: tr('退出控制台？', 'Sign out?'), onOk: logout }),
                  },
                ],
              }}
            >
              <button className="avatar" aria-label="admin">
                <UserRound size={17} />
              </button>
            </Dropdown>
          </div>
        </div>
      </header>
      <main className={folder ? 'explorer-layout' : undefined}>
        <div className="line crumb">
          <span className="dot" />
          <span>{managed ? tr('上传空间', 'Upload to') : tr('我的工作区','Workspace')}</span>
          <span>/</span>
          {managed && current ? locations.length > 1 ?
            <Select variant="borderless" aria-label={tr('上传空间','Upload to')} value={dest?.space}
              popupMatchSelectWidth={250} onChange={choose} options={locations.map(l => ({
                value:l.space, label:space(l.storageId,l.bucket) + (l.space === 'default' ? tr(' · 应用默认',' · App default') : ' · ' + l.space),
                disabled:!config.instanceBuckets[l.storageId]?.includes(l.bucket)
              }))}/> : <b className="ellipsis" title={dest && space(dest.storageId,dest.bucket)}>{dest && space(dest.storageId,dest.bucket)}</b>
            : <b>{managed ? tr('全部应用','All apps') : nav.find(([route]) => route === location.pathname)?.[1]}</b>}
          {managed && current && !enabled && <small className="danger">{tr('不可用','Unavailable')}</small>}
          {location.pathname === '/' && current && !!config.defaultStorageId && (primary?.storageId !== config.defaultStorageId ||
            primary?.bucket !== config.defaultBucket) &&
            <Button size="small" type="link" title={space(config.defaultStorageId, config.defaultBucket)}
              onClick={() => navigate('/apps', {state:{useSystemDefault:current.appId}})}>
              {tr('使用系统默认','Use system default')}
            </Button>}
          {managed && current?.defaultVisibility === 'PUBLIC' && <small>{tr('公开','Public')}</small>}
          <div className="grow" />
          {location.pathname === '/transfers' && target &&
            <Button type="primary" icon={<CloudUpload size={16}/>} onClick={upload}>{tr('上传','Upload')}</Button>}
        </div>
        <input hidden type="file" multiple ref={picker} id="page-upload" disabled={!target} onChange={e => {
          const files = Array.from(e.currentTarget.files || [])
          e.currentTarget.value = ''
          const folders = new Map<File,string>()
          for (const file of files) {
            const relative = file.webkitRelativePath
            if (relative) folders.set(file,relative.slice(0,relative.lastIndexOf('/')))
          }
          submit(files, folders, chosenTarget.current)
          chosenTarget.current = undefined
        }}/>
        <div className="enter" key={location.pathname + (managed ? app : '')}>
          <Suspense fallback={<Spin />}>
            <Routes>
              <Route path="/" element={<Files apps={apps} config={config} upload={target ? upload : undefined} />} />
              <Route path="/apps" element={<Applications apps={apps} config={config} />} />
              <Route path="/explorer" element={<Explorer upload={pick} apps={apps} config={config} />} />
              <Route path="/storage" element={<Storage apps={apps} config={config} />} />
              <Route path="/transfers" element={<Sessions apps={apps} />} />
              <Route path="/overview" element={<Overview apps={apps} />} />
              <Route path="*" element={<Button onClick={() => navigate('/')}>RestFS</Button>} />
            </Routes>
          </Suspense>
        </div>
      </main>
      {open && location.pathname !== '/transfers' && <Transfers panel apps={apps} />}
      {drag && target && (
        <div className="drop">
          <CloudUpload size={58} />
          {target.mode === 'DIRECT' ? tr('松开上传到此处','Drop into this folder') : tr('松开即可上传','Drop to upload')}
          <small>{target.mode === 'DIRECT' ? [space(target.storageId,target.bucket),target.path].filter(Boolean).join(' / ')
            : (current && appLabel(current)) + ' / ' + target.label}</small>
          {target.mode === 'MANAGED' && <small>{tr('拖入目录时仅上传文件','Dropped folders are flattened')}</small>}
        </div>
      )}
    </>
  )
}
function Root() {
  const { dark, en } = prefs()
  const { data, isLoading } = useQuery({
    queryKey: who,
    queryFn: () => api<Session>('auth/me'),
    retry: false,
    staleTime: Infinity,
  })
  useEffect(() => {
    document.documentElement.dataset.theme = dark ? 'dark' : 'light'
    document.documentElement.lang = en ? 'en' : 'zh-CN'
    document.title = tr('RestFS · 文件空间', 'RestFS · File space')
  }, [dark, en])
  useEffect(() => {
    const out = () => {
      clearQueue()
      cache.removeQueries({ predicate: (q) => q.queryKey[0] !== 'session' })
      cache.setQueryData(who, null)
    }
    window.addEventListener('restfs-logout', out)
    const timer = data ? setTimeout(out, Math.max(0, data.expiresAt * 1000 - Date.now())) : undefined
    return () => {
      window.removeEventListener('restfs-logout', out)
      clearTimeout(timer)
    }
  }, [data])
  const themeConfig = useMemo(
    () => ({
      algorithm: dark ? theme.darkAlgorithm : theme.defaultAlgorithm,
      token: {
        colorPrimary: '#6456ec',
        borderRadius: 12,
        colorBorder: dark ? '#383749' : '#e6e6ee',
        controlHeight: 36,
        fontFamily: 'Inter, "Segoe UI", "Microsoft YaHei", sans-serif',
        colorBgContainer: dark ? '#232432' : '#fff',
      },
    }),
    [dark],
  )
  return (
    <ConfigProvider
      wave={{ disabled: true }}
      button={{ autoInsertSpace: false }}
      locale={en ? enUS : zhCN}
      theme={themeConfig}
    >
      <App>
        {isLoading ? (
          <div className="center">
            <Spin />
          </div>
        ) : data ? (
          <Workspace />
        ) : (
          <Login />
        )}
      </App>
    </ConfigProvider>
  )
}

createRoot(document.getElementById('root')!).render(
  <QueryClientProvider client={cache}>
    <HashRouter>
      <Root />
    </HashRouter>
  </QueryClientProvider>,
)
