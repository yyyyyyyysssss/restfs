import { useLocation, useNavigate } from 'react-router-dom'
import { MotionWall } from './Motion'
import { useState, useEffect, useRef, type CSSProperties } from 'react'
import {
  App,
  Button,
  Checkbox,
  Dropdown,
  Empty,
  Input,
  Modal,
  Segmented,
  Select,
  Spin,
  Tooltip,
} from 'antd'
import {
  ArrowDownToLine,
  ArrowUpRight,
  AudioLines,
  ChevronLeft,
  ChevronRight,
  Copy,
  Ellipsis,
  File,
  FileArchive,
  FileCode,
  FileText,
  Film,
  FolderOpen,
  Globe2,
  Image,
  LayoutGrid,
  Link2,
  List,
  LockKeyhole,
  RefreshCw,
  Search,
  SlidersHorizontal,
  Trash2,
  UploadCloud,
  X,
} from 'lucide-react'
import dayjs from 'dayjs'
import {
  api,
  errorDetail,
  appName,
  bytes,
  download,
  kindNames,
  prefs,
  sign,
  tr,
  useApi, useSpaces, useDeletion,
  type Item,
  type Page,
  type Application,
  type Config,
} from './api'
import { DetailButton, isMedia, MediaViewer } from './MediaViewer'
import { SidePanel, Group, FileSummary, Properties } from './SidePanel'
import { Art } from './Art'

function date(s: string) {
  return dayjs(s).format('YYYY-MM-DD HH:mm')
}
function Thumb({ file: f }: { file: Item }) {
  const [broken, setBroken] = useState(false)
  const [loaded, setLoaded] = useState(false)
  useEffect(() => {
    setBroken(false)
    setLoaded(false)
  }, [f.thumbnail])
  if (f.thumbnail && !broken)
    return (
      <img
        className={'thumb' + (loaded ? ' loaded' : '')}
        alt=""
        src={f.thumbnail}
        loading="lazy"
        onLoad={() => setLoaded(true)}
        onError={() => setBroken(true)}
      />
    )
  const type = f.content_type.toLowerCase()
  const [Icon, color] = type.startsWith('image/')
    ? [Image, '#2688f5']
    : type.startsWith('video/')
      ? [Film, '#9860ed']
      : type.startsWith('audio/')
        ? [AudioLines, '#eb6299']
        : type.includes('pdf')
          ? [FileText, '#fa6558']
          : type.includes('zip')
            ? [FileArchive, '#ed9f33']
            : type.includes('json')
              ? [FileCode, '#18ab84']
              : type.startsWith('text/')
                ? [FileText, '#3588fa']
                : [File, '#7f8ba8']
  return (
    <div className="file-icon" style={{ '--file': color } as CSSProperties}>
      <Icon />
      <em>{f.filename.split('.').at(-1)?.slice(0, 5).toUpperCase()}</em>
    </div>
  )
}
function Preview({ file: f }: { file: Item }) {
  const [url, setUrl] = useState(''),
    [text, setText] = useState<string>(),
    [error, setError] = useState('')
  const type = f.content_type.split(';')[0].toLowerCase()
  const picture = /^image\/(jpeg|png|webp|gif|avif|bmp)$/.test(type)
  const plain = type.startsWith('text/') || type === 'application/json'
  const supported = picture || plain || type === 'application/pdf' || /^(audio|video)\//.test(type)
  useEffect(() => {
    const ac = new AbortController()
    async function load() {
      if (!supported) return
      const path = f.visibility === 'PUBLIC' ? '/api/v1/files/' + f.id + '/content' : (await sign(f.id)).url
      if (plain && f.size) {
        const r = await fetch(path, { headers: { Range: 'bytes=0-65535' }, signal: ac.signal })
        if (!r.ok || Number(r.headers.get('Content-Length')) > 65536) throw Error('Preview unavailable')
        setText(await r.text())
      }
      if (!ac.signal.aborted) setUrl(path)
    }
    load().catch((e) => {
      if (!ac.signal.aborted) setError(e.message)
    })
    return () => ac.abort()
  }, [f.id])
  if (error || !supported || !f.size)
    return (
      <div className="blank">
        <Thumb file={f} />
        <p>{error || tr('请下载后查看', 'Download to view')}</p>
      </div>
    )
  if (!url) return <Spin />
  if (picture) return <img src={url} className="preview-image" alt={f.filename} />
  if (type.startsWith('video/')) return <video controls preload="metadata" src={url} />
  if (type.startsWith('audio/')) return <audio controls src={url} />
  if (plain)
    return (
      <pre>
        {text}
        {f.size > 65536 ? '…' : ''}
      </pre>
    )
  return <iframe title={f.filename} src={url} sandbox="" />
}

export function Files({ apps, config, upload }: { apps: Application[]; config: Config; upload?: () => void }) {
  const { message, modal } = App.useApp()
  const startDeletion = useDeletion()
  const app = prefs((s) => s.app)
  const [view, setView] = useState(localStorage.view || 'grid')
  const [q, setQ] = useState(''),
    [search, setSearch] = useState('')
  const [kind, setKind] = useState(''),
    [filters, setFilters] = useState(false)
  const space = useSpaces()
  const [params, setParams] = useState<Record<string, string>>({})
  const [pages, setPages] = useState<number[]>([]),
    [selected, select] = useState<Item[]>([])
  const [media, setMedia] = useState<Item>()
  const openFile = (file: Item) => isMedia(file.content_type) ? setMedia(file) : setDetail(file)
  const [detail, setDetail] = useState<Item>(),
    [share, setShare] = useState<Item>(),
    [link, setLink] = useState('')
  const route = useLocation()
  const navigate = useNavigate()
  useEffect(() => {
    if (!route.state?.fileId || route.state.appId !== app) return
    navigate('/', {replace:true,state:null})
    void api<Item>('files/' + route.state.fileId).then(file => {
      if (file.app_id === prefs.getState().app) setDetail(file)
    }).catch(e => message.error(errorDetail(e)))
  }, [route.key])
  const [ttl, setTtl] = useState(1800),
    [size, setSize] = useState(''),
    [format, setFormat] = useState(''),
    [attach, setAttach] = useState(false)
  const input = useRef<React.ComponentRef<typeof Input>>(null)
  useEffect(() => {
    const timer = setTimeout(() => {
      setSearch(q.trim())
      setPages([])
    }, 300)
    return () => clearTimeout(timer)
  }, [q])
  useEffect(() => {
    const key = (e: KeyboardEvent) => {
      if ((e.ctrlKey || e.metaKey) && e.key === 'k') {
        e.preventDefault()
        input.current?.focus()
      }
    }
    window.addEventListener('keydown', key)
    return () => window.removeEventListener('keydown', key)
  }, [])
  const query = new URLSearchParams({
    ...params,
    appId: app,
    kind,
    q: search,
    ...(pages.length ? { cursor: String(pages.at(-1)) } : {}),
  })
  const { data, isFetching, error, refetch } = useApi<Page>('files?' + query)
  const rows = data?.items || []
  const hero = useRef<HTMLElement>(null)
  const [compact, setCompact] = useState(false)
  useEffect(() => {
    const observer = new IntersectionObserver(([entry]) => setCompact(entry.boundingClientRect.bottom <= 76),
      {rootMargin:'-76px 0px 0px'})
    observer.observe(hero.current!)
    return () => observer.disconnect()
  }, [])
  useEffect(() => {
    select([])
  }, [query.toString()])
  const copy = async (value: string) => {
    try {
      await navigator.clipboard.writeText(value)
      message.success(tr('已复制', 'Copied'))
    } catch {
      modal.info({ content: <Input.TextArea value={value} readOnly autoSize /> })
    }
  }
  function remove(items: Item[]) {
    modal.confirm({
      title: items.every(f => f.external_path) ? tr('解除文件引用？', 'Remove references?') : tr('永久删除 ' + items.length + ' 个文件？', 'Permanently delete ' + items.length + ' files?'),
      content: items.some(f => f.external_path) ? tr('引用文件只移除记录，保留原件。其他文件将永久删除。', 'Referenced originals are kept. Other files are permanently deleted.') : tr(
        '原文件和缩略图都将删除，操作无法撤销。',
        'Files and thumbnails will be removed. This cannot be undone.',
      ),
      okButtonProps: { danger: true },
      onOk: () => {
        setDetail(undefined)
        select([])
        setPages([])
        const ids = items.map(f => f.id)
        startDeletion(ids, async () => {
          const { failed } = await api<{ failed: string[] }>('files/batch-delete', { ids })
          if (failed.length) message.error(tr('删除失败或待重试', 'Pending or failed') + ' · ' + failed.length)
          else message.success(tr('文件已删除', 'Files deleted'))
        }, items.map(f => 'storages/' + f.storage_id + '/objects'))
      },
    })
  }
  const toggle = (f: Item) =>
    select((s) => (s.some((x) => x.id === f.id) ? s.filter((x) => x.id !== f.id) : s.concat(f)))
  const shareFile = (f: Item) => {
    setShare(f)
    setLink('')
    setSize('')
    setFormat('')
    setAttach(false)
  }
  const save = (f: Item) => download(f).catch((e) => message.error(errorDetail(e)))
  function menu(f: Item) {
    return (
      <Dropdown
        trigger={['click']}
        menu={{
          items: [
            {
              key: 'open',
              label: tr('预览与详情', 'Preview & details'),
              icon: <FolderOpen size={15} />,
              onClick: () => setDetail(f),
            },
            {
              key: 'download',
              label: tr('下载', 'Download'),
              icon: <ArrowDownToLine size={15} />,
              onClick: () => save(f),
            },
            {
              key: 'share',
              label: tr('生成分享链接', 'Share link'),
              icon: <Link2 size={15} />,
              onClick: () => shareFile(f),
            },
            {
              key: 'copy',
              label: tr('复制文件 ID', 'Copy ID'),
              icon: <Copy size={15} />,
              onClick: () => copy(f.id),
            },
            {
              key: 'url',
              label: tr('复制内容地址', 'Copy content URL'),
              icon: <ArrowUpRight size={15} />,
              onClick: () => copy(location.origin + '/api/v1/files/' + f.id + '/content'),
            },
            {
              key: 'delete',
              label: tr('删除', 'Delete'),
              danger: true,
              icon: <Trash2 size={15} />,
              onClick: () => remove([f]),
            },
          ],
        }}
      >
        <Button size="small" type="text" aria-label="more" icon={<Ellipsis size={18} />} />
      </Dropdown>
    )
  }
  const list = view === 'list'
  const filter = (name: string, placeholder: string, values: string[]) => (
    <Select
      allowClear
      placeholder={placeholder}
      value={params[name] || undefined}
      options={values.map((value) => ({ value }))}
      onChange={(v) => {
        setPages([])
        setParams((p) => ({ ...p, ...(name === 'storageId' ? {bucket:''} : {}), [name]: v || '' }))
      }}
    />
  )
  return (
    <>
      <section
        ref={hero}
        className="hero"
        onClick={(e) => {
          if (e.target === e.currentTarget) upload?.()
        }}
      >
        <Art />
        <div className="hero-copy">
          <div className="kicker">
            <span />
            RESTFS &nbsp; / &nbsp; {app ? appName(apps, app) : 'WORKSPACE'}
          </div>
          <h1>{tr('文件空间', 'File space')}</h1>
          <p>{upload ? tr('拖入文件即可上传，或从设备中选择。','Drop files here or select from your device.') :
            app ? tr('当前应用或存储空间不可上传','Uploads unavailable') : tr('在右上角选择应用后即可上传。','Select a workspace to upload.')}</p>
          <Button disabled={!upload} type="primary" size="large" icon={<UploadCloud size={18} />} onClick={upload}>
            {tr('上传文件', 'Upload files')}
          </Button>
        </div>
      </section>
      <div className={compact ? 'toolbar compact' : 'toolbar'}>
        <div className="tabs">
          {Object.entries({ '': tr('全部文件', 'All files'), ...kindNames() }).map(([v, k]) => (
            <button
              key={v}
              className={kind === v ? 'chosen' : ''}
              onClick={() => {
                setKind(v)
                setPages([])
              }}
            >
              {k}
            </button>
          ))}
        </div>
        <div className="line tools">
          {upload && <Button className="quick-upload" type="primary" icon={<UploadCloud size={17}/>}
            title={tr('上传文件','Upload files')} onClick={upload}/>}
          <Input
            ref={input}
            value={q}
            onChange={(e) => setQ(e.target.value)}
            allowClear
            prefix={<Search size={16} />}
            placeholder={tr('文件名前缀或 ID', 'Name prefix or ID')}
            suffix={!q && <kbd>⌘ K</kbd>}
          />
          <Button
            aria-label="filter"
            type={filters || Object.values(params).some(Boolean) ? 'primary' : 'default'}
            icon={<SlidersHorizontal size={16} />}
            onClick={() => setFilters(!filters)}
          />
          <Button
            aria-label="refresh"
            icon={<RefreshCw size={15} className={isFetching ? 'spin' : ''} />}
            onClick={() => refetch()}
          />
          <Segmented
            className="file-view-switch"
            aria-label={tr('文件视图', 'File view')}
            value={view}
            options={[
              { value: 'grid', title: tr('网格视图','Grid view'), icon: <LayoutGrid aria-label={tr('网格视图','Grid view')} size={17} /> },
              { value: 'list', title: tr('列表视图','List view'), icon: <List aria-label={tr('列表视图','List view')} size={17} /> },
            ]}
            onChange={(v) => {
              setView(v)
              localStorage.view = v
            }}
          />
        </div>
      </div>
      {filters && (
        <div className="filters line">
          {filter('storageId', tr('存储', 'Storage'), config.storageIds)}
          <Select allowClear placeholder={tr('存储空间', 'Storage space')}
            value={params.bucket ? params.storageId + '/' + params.bucket : undefined}
            options={(params.storageId ? [params.storageId] : config.storageIds).flatMap(id =>
              (config.instanceBuckets[id] || []).map(bucket => ({value:id + '/' + bucket, label:space(id,bucket)})))}
            onChange={value => {
              const [storageId, bucket] = value?.split('/') || [params.storageId, '']
              setPages([])
              setParams(p => ({...p, storageId, bucket}))
            }} />
          {filter('visibility', tr('可见性', 'Visibility'), ['PRIVATE', 'PUBLIC'])}
          <Select
            value={params.order || 'desc'}
            onChange={(order) => {
              setPages([])
              setParams({ ...params, order })
            }}
            options={[
              { value: 'desc', label: tr('最新上传', 'Newest') },
              { value: 'asc', label: tr('最早上传', 'Oldest') },
            ]}
          />
          <Button
            type="text"
            onClick={() => {
              setPages([])
              setParams({})
              setQ('')
              setKind('')
            }}
          >
            {tr('清空', 'Clear')}
          </Button>
        </div>
      )}
      {rows.length > 0 && (
        <div className="line count">
          <Checkbox
            checked={selected.length === rows.length}
            indeterminate={selected.length > 0 && selected.length < rows.length}
            onChange={(e) => select(e.target.checked ? rows : [])}
          />
          {rows.length} {tr('个文件', 'files')} · {bytes(rows.reduce((n, f) => n + Number(f.size), 0))}{' '}
          {data?.next ? tr('（本页）', '(this page)') : ''}
        </div>
      )}
      {!rows.length &&
        (isFetching ? (
          <div className="blank">
            <Spin />
          </div>
        ) : (
          <div className="blank surface">
            <Empty
              image={Empty.PRESENTED_IMAGE_SIMPLE}
              description={
                (error && errorDetail(error)) ||
                (q || kind || Object.values(params).some(Boolean)
                  ? tr('没有匹配的文件', 'No matches')
                  : tr('这里还没有文件', 'No files yet'))
              }
            />
            <Button disabled={!error && !upload} onClick={error ? () => refetch() : upload}>
              {error
                ? tr('重试', 'Retry')
                : apps.length
                  ? tr('选择文件', 'Choose files')
                  : tr('创建第一个应用', 'Create first app')}
            </Button>
          </div>
        ))}
      <MotionWall group={query.toString()} order={JSON.stringify(rows.map(f => f.id))} className={list ? 'file-list' : 'file-grid'}>
        {rows.map((f, i) => {
          const chosen = selected.some((x) => x.id === f.id)
          return (
            <article
              key={f.id}
              style={{ animationDelay: Math.min(i, 6) * 22 + 'ms' }}
              className={'file ' + (chosen ? 'picked-file' : '')}
              onClick={() => openFile(f)}
              tabIndex={0}
              onKeyDown={(e) => {
                if (e.key === 'Enter' && e.target === e.currentTarget) openFile(f)
              }}
            >
              <div className="tick" onClick={(e) => e.stopPropagation()}>
                <Checkbox checked={chosen} onChange={() => toggle(f)} />
              </div>
              <div className="tile">
                <Thumb file={f} />
              </div>
              <div className="file-body">
                <b title={f.filename} className="ellipsis">
                  {f.filename}
                </b>
                <small>
                  {bytes(f.size)} · {space(f.storage_id, f.bucket)}
                </small>
              </div>
              {list && (
                <>
                  <span className="meta">{appName(apps, f.app_id)}</span>
                  <span className="meta">{date(f.created_at)}</span>
                </>
              )}
              <Tooltip title={f.visibility}>
                <span className="privacy">
                  {f.visibility === 'PRIVATE' ? <LockKeyhole size={13} /> : <Globe2 size={14} />}
                </span>
              </Tooltip>
              <span className="file-actions" onClick={(e) => e.stopPropagation()}>
                {menu(f)}
                {isMedia(f.content_type) && <DetailButton open={() => setDetail(f)} />}
              </span>
            </article>
          )
        })}
      </MotionWall>
      {(pages.length > 0 || data?.next) && (
        <div className="pager line">
          <Button
            disabled={!pages.length}
            onClick={() => setPages(pages.slice(0, -1))}
            icon={<ChevronLeft size={15} />}
          />
          {pages.length + 1}
          <Button
            disabled={!data?.next}
            onClick={() => setPages([...pages, data!.next!])}
            icon={<ChevronRight size={15} />}
          />
        </div>
      )}
      {!!selected.length && (
        <div className="selection line">
          {tr('已选择', 'Selected')} {selected.length}
          <Button
            type="text"
            onClick={async () => {
              for (const f of selected) await save(f)
            }}
            icon={<ArrowDownToLine size={17} />}
          >
            {tr('下载', 'Download')}
          </Button>
          <Button danger type="text" icon={<Trash2 size={16} />} onClick={() => remove(selected)}>
            {tr('删除', 'Delete')}
          </Button>
          <Button type="text" icon={<X size={15} />} onClick={() => select([])} />
        </div>
      )}
      {media && <MediaViewer selected={media} items={rows.filter(f => isMedia(f.content_type))}
        describe={f => ({ filename: f.filename, type: f.content_type, id: f.id,
          url: f.visibility === 'PUBLIC' ? '/api/v1/files/' + f.id + '/content' : undefined })}
        select={setMedia} details={setDetail} download={save} />}
      <SidePanel icon={FileText} title={tr('文件详情','File details')} open={!!detail}
        onClose={() => setDetail(undefined)} destroyOnHidden
        footer={detail && <>
          <Button danger type="text" icon={<Trash2 size={16}/>} onClick={() => remove([detail])}>
            {detail.external_path ? tr('解除引用','Unlink') : tr('删除','Delete')}
          </Button>
          <span className="grow"/>
          <Button icon={<Link2 size={16}/>} onClick={() => shareFile(detail)}>{tr('分享','Share')}</Button>
          <Button type="primary" icon={<ArrowDownToLine size={16}/>} onClick={() => save(detail)}>{tr('下载','Download')}</Button>
        </>}>
        {detail && <>
          <FileSummary name={detail.filename} type={detail.content_type} size={detail.size} thumbnail={detail.thumbnail}>
            {isMedia(detail.content_type) && <Button icon={<ArrowUpRight size={16}/>}
              onClick={() => { setDetail(undefined); setMedia(detail) }}>{tr('打开预览','Open preview')}</Button>}
          </FileSummary>
          {!isMedia(detail.content_type) && /^(text\/|application\/(json|pdf)\b)/i.test(detail.content_type) &&
            <div className="preview"><Preview key={detail.id} file={detail}/></div>}
          <Group title={tr('基本信息','Overview')}>
            <Properties rows={{
              [tr('所属应用','App')]: appName(apps, detail.app_id),
              [tr('上传分流','Upload route')]: detail.space_code === 'default' ? tr('默认存储','Default storage') : detail.space_code ?? '—',
              [tr('实际存储','Stored in')]: space(detail.storage_id, detail.bucket),
              [tr('上传人','Subject')]: detail.subject || '—',
              [tr('上传时间','Uploaded')]: date(detail.created_at),
              [tr('可见性','Visibility')]: detail.visibility === 'PUBLIC' ? tr('公开','Public') : tr('私有','Private'),
              [tr('状态','Status')]: detail.status,
            }}/>
          </Group>
          <Group title={tr('标识与校验','Identifiers and integrity')}>
            <Properties technical rows={{
              'File ID': detail.id,
              URL: location.origin + '/api/v1/files/' + detail.id + '/content',
              ...(detail.external_path ? {[tr('外部引用','External reference')]: detail.external_path} : {}),
              ETag: detail.etag,
              'SHA-256': detail.checksum || (detail.external_path ? '—' : tr('计算中','Pending')),
            }}/>
          </Group>
        </>}
      </SidePanel>
      <Modal
        title={tr('分享文件', 'Share file')}
        open={!!share}
        onCancel={() => setShare(undefined)}
        footer={null}
      >
        <p className="ellipsis">{share?.filename}</p>
        <div className="form-grid" onClick={() => setLink('')}>
          <Select
            value={ttl}
            onChange={(v) => {
              setTtl(v)
              setLink('')
            }}
            options={[300, 1800, 3600, 86400, 604800].map((value, i) => ({
              value,
              label: ['5 min', '30 min', '1 h', '24 h', '7 d'][i],
            }))}
          />
          <Checkbox checked={attach} onChange={(e) => setAttach(e.target.checked)}>
            {tr('作为附件下载', 'Download')}
          </Checkbox>
          {share?.content_type.startsWith('image/') && !share.external_path && (
            <>
              <Select
                value={size}
                onChange={(v) => {
                  setSize(v)
                  setLink('')
                }}
                options={['', 'small', 'medium', 'large'].map((value) => ({
                  value,
                  label: value || tr('原图', 'Original'),
                }))}
              />
              <Select
                disabled={!size}
                value={format}
                onChange={(v) => {
                  setFormat(v)
                  setLink('')
                }}
                options={['', 'jpg', 'png'].map((value) => ({
                  value,
                  label: value || tr('默认格式', 'Auto'),
                }))}
              />
            </>
          )}
        </div>
        {link ? (
          <div className="line">
            <Input aria-label="signed-url" value={link} readOnly />
            <Button onClick={() => copy(link)}>{tr('复制', 'Copy')}</Button>
          </div>
        ) : (
          <Button
            block
            type="primary"
            onClick={async () => {
              try {
                const res = await sign(share!.id, {
                  expiresIn: ttl,
                  thumbnail: size || null,
                  format: (size && format) || null,
                  download: attach,
                })
                setLink(location.origin + res.url)
              } catch (e) {
                message.error(errorDetail(e))
              }
            }}
          >
            {tr('生成临时链接', 'Create temporary link')}
          </Button>
        )}
      </Modal>
    </>
  )
}
