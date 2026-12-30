import { useQuery } from '@tanstack/react-query'
import type { Session } from '@ys0921/restfs-sdk'
import { ResourceButton } from './Resources'
import { FileSummary, Group, Properties, SidePanel } from './SidePanel'
import { useRef, useState } from 'react'
import {
  App,
  Alert,
  Button,
  Checkbox,
  Dropdown,
  Empty,
  Radio,
  Segmented,
  Form,
  Input,
  InputNumber,
  Modal,
  Progress,
  Select,
  Spin,
  Switch,
  Table,
  Tag,
  Tooltip,
  Typography,
} from 'antd'
import {
  AppWindow,
  CircleOff,
  Eye,
  FilePenLine,
  Cloud,
  Globe,
  Cable,
  X,
  ArrowUpRight,
  Box,
  Copy,
  HardDrive,
  KeyRound,
  ShieldCheck,
  Plus,
  RefreshCw,
  Server,
  MoreHorizontal,
  Star,
  Terminal,
  Network,
  Power,
  Trash2,
} from 'lucide-react'
import {
  api,
  errorDetail,
  bytes,
  cache,
  invalidate,
  prefs,
  tr,
  useApi,
  type Application,
  type Placement, type Instance, mappedFolder, spaceName, useSpaces,
  type Config,
  type Overview,
  type Page, type Item,
  appLabel,
  appName,
} from './api'
import { Transfers } from './Transfer'
import { useLocation, useNavigate } from 'react-router-dom'
import dayjs from 'dayjs'

function cardClick(open: () => void) {
  return ({ target, currentTarget }: React.MouseEvent<HTMLElement>) => {
    // Dropdown menus are rendered in a portal but their clicks still bubble through React.
    if (!(target instanceof Element) || !currentTarget.contains(target) || target.closest('button, a, [role="button"]')) return
    const selection = window.getSelection()
    if (selection && !selection.isCollapsed && currentTarget.contains(selection.anchorNode)) return
    open()
  }
}

type Props = { apps: Application[]; config: Config }
export function PageHead({ title, children }: { title: string; children?: React.ReactNode }) {
  return (
    <div className="line page-head">
      <h1 className="grow">{title}</h1>
      {children}
    </div>
  )
}
const grants = ['UPLOAD', 'READ', 'GRANT', 'SIGN', 'CHECK', 'DELETE', 'PUBLIC', 'MONITOR']
type Keys = { appId: string; appSecret?: string; webdavPassword?: string }

function DavConnection({ editor, spaces, independent, reset }: {
  editor: Partial<Application>
  spaces: Placement[]
  independent: boolean
  reset: () => void
}) {
  const base = new URL('/dav/', window.location.origin).href
  const configured = editor.webdavAuth === 'INDEPENDENT' && editor.webdavPasswordSet
  const row = (label: string, value: string, copy = true) => (
    <div className="dav-row">
      <span title={label}>{label}</span>
      <Typography.Text ellipsis={{ tooltip: value }} copyable={copy ? { text: value } : false}>{value}</Typography.Text>
    </div>
  )
  return <>
    <div className="dav-auth-note">
      {independent ? configured
        ? <><span>{tr('已设置独立密码，与应用密钥分开管理。','Password set. Managed separately from AppSecret.')}</span>
            <Button type="link" size="small" icon={<RefreshCw size={13}/>} onClick={reset}>
              {tr('重置密码','Reset password')}
            </Button></>
        : tr('保存后生成 24 位独立密码，仅显示一次。','A 24-character password will be shown once after saving.')
        : configured
          ? tr('保存后，原独立密码将失效。请在客户端改用 AppSecret。','Saving revokes the current password. Use AppSecret in your client.')
          : tr('客户端使用应用密钥登录。重置 AppSecret 后也需更新客户端。','Sign in with AppSecret. Update your client whenever the key changes.')}
    </div>
    <div className="dav-connection">
      {row(tr('用户名','Username'), editor.appId || tr('保存后生成 AppId','AppId assigned on save'), !!editor.appId)}
      {row(tr('根目录','Root URL'), base)}
      {spaces.map(s => s.space).filter(Boolean).map((space, i) =>
        <div key={i}>{row(space, base + encodeURIComponent(space) + '/')}</div>)}
    </div>
  </>
}
function targetKey(row: Pick<Placement, 'storageId' | 'bucket'>) {
  return row.storageId + '/' + row.bucket
}

function defaultLocation(storageId: string, bucket: string): Placement {
  return {storageId, bucket, space:'default'}
}

function LocationEditor({ config, value = [], onChange }: {
  config: Config; value?: Placement[]; onChange?: (rows: Placement[]) => void
}) {
  const space = useSpaces()
  const {data: instances} = useApi<Instance[]>('storages')
  const primary = value.find(row => row.space === 'default')
  const rules = value.filter(row => row !== primary)
  const groups = config.storageIds.map(storageId => {
    const instance = instances?.find(row => row.storageId === storageId)
    return {
      label: instance ? instance.name + ' · ' + instance.type : storageId,
      options: (config.instanceBuckets[storageId] || []).map(bucket => ({
        value:targetKey({storageId, bucket}), label:space(storageId, bucket), storageId, bucket,
      })),
    }
  })
  function update(row: Placement, changes: Partial<Placement>) {
    onChange?.(value.map(item => item === row ? {...item, ...changes} : item))
  }
  function destination(row?: Placement) {
    return <Select aria-label={row && row !== primary ? tr('分流存储','Route destination') : tr('默认存储','Default storage')}
      placeholder={tr('选择存储实例下的目录或桶','Select a folder or bucket')}
      value={row && targetKey(row)} options={groups} onChange={key => {
        const target = groups.flatMap(group => group.options).find(item => item.value === key)
        if (!target) return
        const {storageId, bucket} = target
        if (row) update(row, {storageId, bucket})
        else onChange?.([defaultLocation(storageId, bucket), ...rules])
      }}/>
  }
  return <div className="location-list">
    <div className="default-destination">
      <strong>{tr('默认存储','Default storage')}</strong>
      {destination(primary)}
      <small>{tr('上传时不传 space 就存到这里。更换后只影响新上传的文件。','Uploads without a space go here. Changes apply to new uploads only.')}</small>
    </div>
    <details className="space-settings">
      <summary>{tr('多存储分流','Additional routes')} · {rules.length || tr('可选','Optional')}</summary>
      <small>{tr('例如，SDK 传入 space="media" 时，文件将写入对应的存储。标识不会创建目录。','Use space="media" in the SDK to select a destination. The code does not create a folder.')}</small>
      {rules.map((row, i) => <div key={i} className="space-fields">
        <Input aria-label={tr('SDK 标识','SDK code')} maxLength={64} placeholder="media" value={row.space}
          onChange={e => update(row, {space:e.target.value})}/>
        {destination(row)}
        <Button type="text" danger aria-label={tr('移除规则','Remove route')}
          onClick={() => onChange?.(value.filter(v => v !== row))} icon={<X size={16}/>}/>
      </div>)}
      {primary && value.length < 64 && <Button className="space-add" icon={<Plus size={16}/>}
        onClick={() => onChange?.([...value, {...primary, space:''}])}>{tr('添加分流规则','Add route')}</Button>}
    </details>
  </div>
}

const sizeUnits = ['B', 'KB', 'MB', 'GB', 'TB']
function sizeUnit(value: number) {
  for (let i = sizeUnits.length - 1; i > 0; i--)
    if (value >= 1024 ** i && Number.isInteger(value / 1024 ** i * 1000)) return i
  return 0
}

function FileLimit({ value, limit, onChange, id }: {
  value?: number; limit: number; onChange?: (size?: number) => void; id?: string
}) {
  const [unit, setUnit] = useState(() => sizeUnit(value ?? limit))
  // Keep fractional input intact while editing. Round once when submitting bytes.
  const amount = value == null ? null : value / 1024 ** unit
  const presets = [10 * 1024 ** 2, 100 * 1024 ** 2, 1024 ** 3, 5 * 1024 ** 3]
    .filter(size => size < limit)
  return <div className="file-limit">
    <div className="limit-presets">
      {[...presets, limit].map(size =>
        <button key={size} type="button" aria-pressed={size === value}
          onClick={() => { setUnit(sizeUnit(size)); onChange?.(size) }}>
          {size === limit ? tr('系统上限', 'Server limit') : bytes(size)}
        </button>)}
    </div>
    <div className="limit-input">
      <InputNumber id={id} value={amount} controls={false} placeholder={tr('输入大小', 'Enter size')}
        onChange={n => onChange?.(n == null ? undefined : n * 1024 ** unit)}/>
      <Select aria-label={tr('大小单位','Size unit')} value={unit}
        options={sizeUnits.map((label, value) => ({label, value}))}
        onChange={next => {
          setUnit(next)
          if (amount != null) onChange?.(amount * 1024 ** next)
        }}/>
    </div>
  </div>
}

export function Applications({ apps, config }: Props) {
  const space = useSpaces()
  const { data: overview } = useApi<Overview>('overview', 60000)
  const { state } = useLocation()
  const source = apps.find(a => a.appId === state?.useSystemDefault)
  const [editor, setEditor] = useState<Partial<Application> | undefined>(() => {
    if (!source) return
    const { defaultStorageId: storageId, defaultBucket: bucket } = config
    return { ...source, locations: [
      defaultLocation(storageId, bucket), ...source.locations.filter(l => l.space !== 'default'),
    ] }
  })
  const [keys, setKeys] = useState<Keys>()
  const [busy, setBusy] = useState(false)
  const { message, modal } = App.useApp()
  const navigate = useNavigate()
  const usageByApp = new Map<string, { files: number; bytes: number }>()
  for (const g of overview?.groups ?? []) {
    const prev = usageByApp.get(g.app_id) ?? { files: 0, bytes: 0 }
    prev.files += Number(g.files)
    prev.bytes += Number(g.bytes)
    usageByApp.set(g.app_id, prev)
  }
  async function save(input: Application & { active: boolean }) {
    setBusy(true)
    try {
      const id = editor?.appId
      const { active, ...body } = input
      body.maxSize = Math.round(body.maxSize)
      const res = await api<Keys>(
        id ? 'apps/' + id + '?status=' + (active ? 'ACTIVE' : 'DISABLED') : 'apps',
        body,
        id ? 'PATCH' : 'POST',
      )
      await cache.invalidateQueries({queryKey:['apps']})
      setEditor(undefined)
      if (source && !res) navigate('/', {replace:true})
      if (res) setKeys(res)
      else message.success(tr('配置已更新', 'Settings saved'))
    } catch (e) {
      message.error(errorDetail(e))
    } finally {
      setBusy(false)
    }
  }
  function rotate(a: Application) {
    modal.confirm({
      title: tr('重置应用密钥？', 'Reset secret?'),
      content: tr(
        '现有凭证与签名链接将在缓存失效后不可用。',
        'Existing tokens and links will expire when caches refresh.',
      ),
      okButtonProps: { danger: true },
      onOk: async () => setKeys(await api('apps/' + a.appId + '/reset-secret', {})),
    })
  }
  function resetDav(id: string) {
    modal.confirm({
      title: tr('重置 WebDAV 独立密码？', 'Reset WebDAV password?'),
      content: tr('原密码将失效，已挂载的客户端需要重新登录。AppSecret 不受影响。',
        'Clients will need the new password. AppSecret will stay the same.'),
      okText: tr('重置密码', 'Reset password'),
      cancelText: tr('取消','Cancel'),
      okButtonProps: { danger: true },
      onOk: async () => {
        try { setKeys(await api<Keys>('apps/' + id + '/reset-webdav-password', {})) }
        catch (e) { message.error(errorDetail(e)) }
      },
    })
  }
  function dismissKeys() {
    setKeys(undefined)
    if (source && !editor) navigate('/', {replace:true})
  }
  return (
    <>
      <PageHead title={tr('应用空间', 'Applications')}>
        <Button type="primary" icon={<Plus size={16} />} onClick={() => setEditor({})}>
          {tr('创建应用', 'New app')}
        </Button>
      </PageHead>
      <div className="cards resource-cards">
        {apps.map((a, i) => {
          const active = a.status === 'ACTIVE'
          const enterFiles = () => {
            prefs.setState({ app: a.appId })
            navigate('/')
          }
          const usage = usageByApp.get(a.appId)
          return (
            <section
              className={'surface lift res-card' + (active ? '' : ' is-disabled')}
              key={a.appId}
              onClick={cardClick(enterFiles)}
              style={{ animationDelay: Math.min(i, 6) * 25 + 'ms' }}
            >
              <div className="res-head">
                <span className="res-icon">
                  <AppWindow size={19} strokeWidth={1.8} />
                </span>
                <div className="res-title grow">
                  <div className="line">
                    <h3 className="ellipsis grow" title={appLabel(a)}>{appLabel(a)}</h3>
                    <span className={'res-status ' + (active ? 'is-on' : 'is-off')}>
                      <i />
                      {active ? tr('运行中', 'Active') : tr('已停用', 'Disabled')}
                    </span>
                  </div>
                  <div className="res-sub">
                    <button
                      type="button"
                      className="res-copy"
                      title={tr('点击复制 AppId', 'Copy AppId')}
                      onClick={() =>
                        navigator.clipboard.writeText(a.appId).then(() => message.success(tr('已复制', 'Copied')))
                      }
                    >
                      <code className="ellipsis">{a.appId}</code>
                      <Copy size={12} />
                    </button>
                  </div>
                </div>
              </div>

              <div className="res-metrics">
                <div>
                  <small>{tr('已用容量', 'Storage')}</small>
                  <strong>{overview ? bytes(usage?.bytes ?? 0) : '—'}</strong>
                </div>
                <div>
                  <small>{tr('文件数量', 'Files')}</small>
                  <strong>{overview ? (usage?.files ?? 0).toLocaleString() : '—'}</strong>
                </div>
                <div>
                  <small>{tr('单文件上限', 'Max size')}</small>
                  <strong>{bytes(a.maxSize)}</strong>
                </div>
              </div>

              <div className="res-info">
                <div className="res-tags">
                  {a.permissions.slice(0, 3).map((p) => (
                    <span key={p}>{p}</span>
                  ))}
                  {a.permissions.length > 3 && (
                    <Tooltip title={a.permissions.join(' · ')}>
                      <span className="more">+{a.permissions.length - 3}</span>
                    </Tooltip>
                  )}
                </div>
              </div>

              <div className="res-foot">
                <div className="line">
                  <Button type="text" size="small" onClick={() => setEditor(a)}>
                    {tr('编辑', 'Edit')}
                  </Button>
                  <ResourceButton kind="app" id={a.appId} label={appLabel(a)} />
                  <Button type="text" size="small" icon={<KeyRound size={13} />} onClick={() => rotate(a)}>
                    {tr('重置密钥', 'Reset key')}
                  </Button>
                </div>
                <Button
                  type="link"
                  size="small"
                  className="res-go"
                  onClick={enterFiles}
                >
                  {tr('进入文件', 'Files')}
                  <ArrowUpRight size={14} />
                </Button>
              </div>
            </section>
          )
        })}
      </div>
      {!apps.length && (
        <div className="blank surface">
          <AppWindow size={44} />
          <p>{tr('创建应用后，即可开始上传文件。', 'Create an app to start uploading.')}</p>
        </div>
      )}
      <SidePanel icon={AppWindow} size="min(584px, 100vw)"
        footer={<>
          <Button onClick={() => source ? navigate('/', {replace:true}) : setEditor(undefined)}>{tr('取消','Cancel')}</Button>
          <Button loading={busy} form="application-editor" htmlType="submit" type="primary">{tr('保存','Save')}</Button>
        </>}
        open={!!editor}
        destroyOnHidden
        onClose={() => source ? navigate('/', {replace:true}) : setEditor(undefined)}
        title={editor?.appId ? tr('编辑应用', 'Edit app') : tr('创建应用', 'New app')}
      >
        {editor && (
          <Form
            layout="vertical"
            id="application-editor"
            key={editor.appId || 'create'}
            initialValues={{
              permissions: grants.slice(0, 5),
              maxSize: config.limits.maxFileSize,
              webdavMode: 'OFF',
              webdavAuth: 'INDEPENDENT',
              locations: config.defaultStorageId ? [defaultLocation(config.defaultStorageId, config.defaultBucket)] : [],
              defaultVisibility:'PRIVATE',
              active: editor.status !== 'DISABLED',
              ...editor,
            }}
            onFinish={save}
          >
            <Group title={tr('应用信息','Application')}>
            <Form.Item
              name="appName"
              label={tr('应用名称', 'Name')}
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={128} placeholder="Atlas" />
            </Form.Item>
            </Group>
            <Group title={tr('存储空间','Storage spaces')}>
            {source && <Alert type="info" showIcon message={tr(
              '保存后，应用将使用当前系统默认存储，其他分流规则保持不变。',
              'Use the current system default for new uploads. Other routes stay unchanged.'
            )}/>}
            <Form.Item name="locations" rules={[{
              validator: async (_, rows: Placement[]) => {
                if (!rows.some(row => row.space === 'default'))
                  throw Error(tr('请选择默认存储','Select default storage'))
                if (rows.some(row => !config.instanceBuckets[row.storageId]?.includes(row.bucket)))
                  throw Error(tr('请选择可用的存储目标','Choose an available destination'))
                if (rows.some(row => !/^[a-z][a-z0-9_-]{0,63}$/.test(row.space)))
                  throw Error(tr('SDK 标识须以小写字母开头，仅允许小写字母、数字、_ 和 -','Start the SDK code with a lowercase letter. Use a-z, 0-9, _ and -.'))
                if (new Set(rows.map(row => row.space)).size !== rows.length)
                  throw Error(tr('SDK 标识不能重复，default 为保留标识','Use unique SDK codes. The code default is reserved.'))
              }
            }]}>
              <LocationEditor config={config}/>
            </Form.Item>
            </Group>
            <Group title="WebDAV">
              <Form.Item name="webdavMode">
                <Radio.Group className="dav-modes" aria-label="WebDAV" optionType="button" options={[
                  { value: 'OFF', label: <><CircleOff size={18} aria-hidden />{tr('关闭', 'Off')}</> },
                  { value: 'READ_ONLY', label: <><Eye size={18} aria-hidden />{tr('只读', 'Read only')}</> },
                  { value: 'READ_WRITE', label: <><FilePenLine size={18} aria-hidden />{tr('读写', 'Read & write')}</> },
                ]}/>
              </Form.Item>
              <Form.Item noStyle shouldUpdate>
                {({getFieldValue}) => {
                  const mode = getFieldValue('webdavMode')
                  if (!mode || mode === 'OFF') return null
                  const write = mode === 'READ_WRITE'
                  const spaces: Placement[] = getFieldValue('locations') ?? []
                  return <>
                    <Alert showIcon type={write ? 'warning' : 'info'} title={write
                      ? tr('可覆盖、移动和递归删除所有绑定目录中的文件，包括其他应用共享的内容。','Allows overwrites, moves and recursive deletion in all bound folders, including shared files.')
                      : tr('可浏览并下载所有绑定目录中的文件。','Allows listing and downloading files in all bound folders.')}/>
                    <Form.Item name="webdavAuth" className="dav-auth" label={tr('登录密码','Sign-in password')}>
                      <Segmented block options={[
                        {value:'INDEPENDENT', icon:<ShieldCheck size={16}/>, label:tr('独立密码','Dedicated')},
                        {value:'APP_SECRET', icon:<KeyRound size={16}/>, label:'AppSecret'},
                      ]}/>
                    </Form.Item>
                    <DavConnection editor={editor} spaces={spaces} independent={getFieldValue('webdavAuth') === 'INDEPENDENT'}
                      reset={() => editor.appId && resetDav(editor.appId)}/>
                  </>
                }}
              </Form.Item>
            </Group>
            <Group title={tr('访问与限制','Access and limits')}>
            <Form.Item name="defaultVisibility" label={tr('默认访问权限','Default visibility')}>
              <Select options={[{value:'PRIVATE', label:tr('私有','Private')},
                {value:'PUBLIC',label:tr('公开（需 PUBLIC 权限）','Public (requires PUBLIC)')}]}/>
            </Form.Item>
            <Form.Item
              name="maxSize"
              label={tr('单文件上限', 'Maximum file size')}
              extra={tr('系统上限为 ', 'Server limit is ') + bytes(config.limits.maxFileSize)}
              rules={[{type:'number', required:true, min:1, max:config.limits.maxFileSize,
                message:tr('请输入大于零且不超过系统上限的大小','Enter a positive size within the server limit')}]}
            >
              <FileLimit limit={config.limits.maxFileSize}/>
            </Form.Item>
            <Form.Item name="permissions" label={tr('操作权限', 'Permissions')} rules={[{ required: true }]}>
              <Checkbox.Group
                className="permissions"
                options={grants.map((value, i) => ({
                  value,
                  label:
                    value +
                    ' ' +
                    tr(['上传', '读取', '授权直传', '签名', '查重', '删除', '公开', '监控'][i], ''),
                }))}
              />
            </Form.Item>
            {editor.appId && (
              <Form.Item name="active" valuePropName="checked" label={tr('启用应用', 'Enabled')}>
                <Switch />
              </Form.Item>
            )}
            </Group>
          </Form>
        )}
      </SidePanel>
      <Modal
        open={!!keys}
        title={keys?.webdavPassword && !keys.appSecret ? tr('保存 WebDAV 密码','Save WebDAV password') : tr('保存应用凭证', 'Save credentials')}
        onCancel={dismissKeys}
        destroyOnHidden
        mask={{ closable: false }}
        footer={
          <Button type="primary" onClick={dismissKeys}>
            {tr('已安全保存', 'Saved')}
          </Button>
        }
      >
        <Alert
          type="warning"
          showIcon
          title={tr('凭证仅显示一次，请妥善保存。', 'Credentials are shown only once. Store them securely.')}
        />
        {keys &&
          Object.entries(keys).filter(([,v]) => !!v).map(([k, v]) => (
            <div key={k} className={k === 'webdavPassword' ? 'dav-password-result' : undefined}>
              <p>{k === 'webdavPassword' ? tr('WebDAV 独立密码','WebDAV password') : k}</p>
              <Input
                readOnly
                value={v}
                suffix={
                  <Button
                    size="small"
                    type="text"
                    aria-label={tr('复制 ', 'Copy ') + k}
                    icon={<Copy size={15} />}
                    onClick={() =>
                      navigator.clipboard.writeText(v).then(() => message.success(tr('已复制', 'Copied')))
                    }
                  />
                }
              />
            </div>
          ))}
      </Modal>
    </>
  )
}
function sessionStatus(status: string) {
  const labels: Record<string, string> = {
    PENDING: tr('等待上传', 'Pending'), UPLOADING: tr('上传中', 'Uploading'),
    MERGING: tr('合并中', 'Merging'), RECOVERING: tr('恢复中', 'Recovering'),
    FAILED: tr('失败', 'Failed'), COMPLETED: tr('已完成', 'Completed'),
    EXPIRED: tr('已过期', 'Expired'), EXPIRING: tr('清理中', 'Expiring'),
    ABORTED: tr('已取消', 'Canceled'), ABORTING: tr('取消中', 'Canceling'),
  }
  return labels[status] ?? status
}

function SessionDetails({ row, apps }: { row: Item; apps: Application[] }) {
  const space = useSpaces()
  const { data, error, refetch, isFetching } = useQuery({
    queryKey: ['uploads', row.id],
    queryFn: () => api<Session & { contentType: string }>('uploads/' + row.id),
    staleTime: 0,
    refetchInterval: query => ['PENDING','UPLOADING','MERGING','RECOVERING','ABORTING','EXPIRING']
      .includes(query.state.data?.status ?? row.status) ? 3000 : false,
  })
  const status = data?.status ?? row.status
  const sent = data?.uploadedBytes ?? row.uploaded_bytes
  const size = data?.totalSize ?? row.size
  const count = data?.uploadedParts.length ?? row.uploaded_parts
  const total = data?.totalParts ?? row.total_parts
  const percent = size ? Math.floor(100 * sent / size) : 0
  const completed = status === 'COMPLETED'
  return <>
    <FileSummary name={row.filename} type={data?.contentType || 'application/octet-stream'} size={size}/>
    <Group title={tr('传输进度', 'Progress')}>
      <div className="line">
        <Tag color={completed ? 'success' : status === 'FAILED' ? 'error' : 'default'}>{sessionStatus(status)}</Tag>
        <span className="grow">{bytes(sent)} / {bytes(size)}</span>
        <b>{percent}%</b>
        <Button type="text" size="small" loading={isFetching} onClick={() => refetch()}
          aria-label={tr('刷新进度','Refresh progress')} icon={<RefreshCw size={15}/>}/>
      </div>
      <Progress percent={percent} showInfo={false} status={status === 'FAILED' ? 'exception' : completed ? 'success' : 'normal'}/>
      <small>{tr('已确认分片', 'Confirmed parts')} · {count} / {total}
        {data && <> · {bytes(data.partSize)} / {tr('片','part')}</>}</small>
      {!!count && data && <details className="session-parts">
        <summary>{tr('查看分片编号','View part numbers')}</summary>
        <div>{data.uploadedParts.join(', ')}</div>
      </details>}
    </Group>
    <Group title={tr('传输信息', 'Transfer information')}>
      {error && <Alert type="error" showIcon title={errorDetail(error)}/>}
      {data?.errorCode && <Alert type="warning" showIcon title={data.errorCode}/>}
      {completed && data && !data.file && <Alert showIcon type="info"
        title={tr('原文件已删除或正在删除，上传记录已保留。','File deleted or being deleted. Upload history is retained.')}/>}
      <Properties rows={{
        [tr('应用','Application')]: appName(apps, row.app_id),
        [tr('存储位置','Location')]: space(row.storage_id, row.bucket),
        [tr('创建时间','Created')]: dayjs(row.created_at).format('YYYY-MM-DD HH:mm:ss'),
        ...(!completed && { [tr('到期时间','Expires')]: dayjs(data?.expiresAt ?? row.expires_at).format('YYYY-MM-DD HH:mm:ss') }),
      }}/>
      <Properties technical rows={{
        [tr('会话 ID','Session ID')]: row.id,
        ...(data?.file && { [tr('文件 ID','File ID')]: data.file.id }),
        ...(data?.file?.checksum && { 'SHA-256': data.file.checksum }),
      }}/>
    </Group>
  </>
}

function sessionTagColor(status: string) {
  if (status === 'COMPLETED') return 'success'
  if (status === 'FAILED') return 'error'
  if (['UPLOADING', 'MERGING', 'RECOVERING'].includes(status)) return 'processing'
  return 'default'
}

export function Sessions({ apps }: { apps: Application[] }) {
  const [detail, setDetail] = useState<Item>()
  const [stack, setStack] = useState<number[]>([]),
    [state, setState] = useState('')
  const app = prefs((s) => s.app)
  const { data, error, refetch, isFetching } = useApi<Page>(
    'uploads?appId=' + app + '&status=' + state + (stack.length ? '&cursor=' + stack.at(-1) : ''),
    15000,
  )
  const { modal } = App.useApp()
  const cancelSession = (r: Item) =>
    modal.confirm({
      title: tr('取消上传？', 'Cancel upload?'),
      onOk: async () => {
        await api('uploads/' + r.id, undefined, 'DELETE')
        refetch()
      },
    })
  return (
    <>
      <PageHead title={tr('传输中心', 'Transfers')} />
      <Transfers apps={apps} />
      <SidePanel icon={Server} title={tr('传输详情', 'Transfer details')} open={!!detail} onClose={() => setDetail(undefined)}>
        {detail && <SessionDetails row={detail} apps={apps}/>}
      </SidePanel>
      <section className="surface section">
        <div className="line spaced wrap">
          <h3 className="grow">{tr('服务端会话', 'Server sessions')}</h3>
          <Select
            style={{ minWidth: 140 }}
            value={state}
            onChange={(v) => {
              setState(v)
              setStack([])
            }}
            options={[
              '',
              'PENDING',
              'UPLOADING',
              'MERGING',
              'RECOVERING',
              'FAILED',
              'COMPLETED',
              'EXPIRED',
              'ABORTED',
              'ABORTING',
              'EXPIRING',
            ].map((value) => ({ value, label: sessionStatus(value) || tr('全部状态', 'All statuses') }))}
          />
          <Button icon={<RefreshCw size={14} />} onClick={() => refetch()} />
        </div>
        {error && <Alert type="error" title={errorDetail(error)} />}
        <div className="sessions-table">
          <Table
            size="small"
            scroll={{ x: 850 }}
            loading={isFetching}
            dataSource={data?.items}
            rowKey="id"
            pagination={false}
            columns={[
              {
                title: tr('文件', 'File'),
                dataIndex: 'filename',
                ellipsis: true,
                render: (name, row) => (
                  <>
                    <b>{name}</b>
                    <br />
                    <small>{row.id}</small>
                  </>
                ),
              },
              { title: tr('应用', 'App'), dataIndex: 'app_id', render: (id) => appName(apps, id) },
              {
                title: tr('分片', 'Parts'),
                width: 155,
                render: (_, r) => (
                  <>
                    {r.uploaded_parts} / {r.total_parts}
                    <Progress size="small" showInfo={false} percent={(100 * r.uploaded_bytes) / r.size} />
                  </>
                ),
              },
              {
                title: tr('状态', 'Status'),
                dataIndex: 'status',
                render: (s) => <Tag color={sessionTagColor(s)}>{sessionStatus(s)}</Tag>,
              },
              {
                title: tr('到期时间', 'Expires'),
                dataIndex: 'expires_at',
                render: (d) => dayjs(d).format('MM-DD HH:mm'),
              },
              {
                title: '',
                width: 150,
                render: (_, r) => (
                  <>
                    <Button
                      size="small"
                      type="link"
                      onClick={() => setDetail(r)}
                    >
                      {tr('详情', 'Details')}
                    </Button>
                    {['UPLOADING', 'PENDING', 'FAILED'].includes(r.status) && (
                      <Button
                        type="link"
                        size="small"
                        danger
                        onClick={() => cancelSession(r)}
                      >
                        {tr('取消', 'Cancel')}
                      </Button>
                    )}
                  </>
                ),
              },
            ]}
          />
        </div>
        <div className="sessions-mobile">
          {isFetching && !data?.items?.length ? (
            <div className="blank"><Spin /></div>
          ) : !data?.items?.length ? (
            <Empty image={Empty.PRESENTED_IMAGE_SIMPLE} />
          ) : (
            data.items.map((r) => {
              const percent = r.size ? Math.min(100, Math.round((100 * r.uploaded_bytes) / r.size)) : 0
              const canCancel = ['UPLOADING', 'PENDING', 'FAILED'].includes(r.status)
              return (
                <article key={r.id} className="session-card" onClick={() => setDetail(r)}>
                  <div className="session-card-head">
                    <b className="ellipsis" title={r.filename}>{r.filename}</b>
                    <Tag color={sessionTagColor(r.status)}>{sessionStatus(r.status)}</Tag>
                  </div>
                  <Progress
                    size="small"
                    showInfo={false}
                    percent={percent}
                    status={r.status === 'FAILED' ? 'exception' : r.status === 'COMPLETED' ? 'success' : 'normal'}
                  />
                  <div className="session-card-meta">
                    <span className="ellipsis">{appName(apps, r.app_id)}</span>
                    <span>{r.uploaded_parts}/{r.total_parts} · {bytes(r.uploaded_bytes)}/{bytes(r.size)}</span>
                    <span>{dayjs(r.expires_at).format('MM-DD HH:mm')}</span>
                  </div>
                  <div className="session-card-foot">
                    <code className="ellipsis">{r.id}</code>
                    <div className="session-card-actions" onClick={(e) => e.stopPropagation()}>
                      <Button size="small" type="link" onClick={() => setDetail(r)}>
                        {tr('详情', 'Details')}
                      </Button>
                      {canCancel && (
                        <Button size="small" type="link" danger onClick={() => cancelSession(r)}>
                          {tr('取消', 'Cancel')}
                        </Button>
                      )}
                    </div>
                  </div>
                </article>
              )
            })
          )}
        </div>
        <div className="pager line">
          <Button disabled={!stack.length} onClick={() => setStack(stack.slice(0, -1))}>
            ‹
          </Button>
          {stack.length + 1}
          <Button disabled={!data?.next} onClick={() => setStack([...stack, data!.next!])}>
            ›
          </Button>
        </div>
      </section>
    </>
  )
}

function storagePath(instance: Instance, bucket: string) {
  const { type, config, storageId } = instance
  if (type === 'S3') return bucket
  if (type === 'SMB' && !config.share)
    return ['//' + config.host, mappedFolder(config, bucket), config.root?.replace(/^\/+|\/+$/g, '')].filter(Boolean).join('/')
  const root = type === 'SMB' ? ['//' + config.host, config.share, config.root?.replace(/^\/+|\/+$/g, '')].filter(Boolean).join('/')
    : type === 'WEBDAV' ? (config.endpoint || '').replace(/\/+$/, '')
    : type === 'SFTP' ? (config.root || '').replace(/\/+$/, '')
    : tr('数据目录', 'Data directory') + (storageId === 'LOCAL' ? '' : '/.instances/' + storageId)
  return root + '/' + mappedFolder(config, bucket)
}

// Keep existing API identifiers stable when directories are reordered.
function directorySettings(names: string[], previous?: Instance['config']) {
  const folders: Record<string,string> = {}
  const buckets = names.map(name => {
    const existing = previous?.buckets.find(key => (mappedFolder(previous, key)) === name)
    if (!existing && !name && !previous?.buckets.includes('restfs')) {
      folders.restfs = ''
      return 'restfs'
    }
    let key = existing || name
    if (!existing && (!/^[a-z0-9][a-z0-9.-]{1,61}[a-z0-9]$/.test(name) ||
      /\.\.|^\d+(?:\.\d+){3}$/.test(name) || previous?.buckets.includes(name))) {
      key = 'dir-' + Array.from(crypto.getRandomValues(new Uint8Array(10)), n => n.toString(16).padStart(2,'0')).join('')
    }
    if (name !== key) folders[key] = name
    return key
  })
  return { buckets, folders }
}

type DirectProbe = {id:string; url:string; payload:string}

async function verifyDirectDownload(probe: DirectProbe) {
  const url = new URL(probe.url)
  if (url.protocol !== 'https:' && !(url.protocol === 'http:' && location.protocol === 'http:'))
    throw Error(tr('直连地址不安全，请使用 HTTPS','Use HTTPS for direct downloads'))
  const started = performance.now()
  let response: Response
  try {
    response = await fetch(url, {headers:{Range:'bytes=1-8'}, credentials:'omit', redirect:'error',
      referrerPolicy:'no-referrer', cache:'no-store', signal:AbortSignal.timeout(15000)})
  } catch {
    throw Error(tr('浏览器直连失败，请检查公网地址、证书、重定向及桶 CORS',
      'Browser request failed. Check endpoint, TLS, redirects and bucket CORS.'))
  }
  try {
    if (response.status !== 206)
      throw Error(tr('直连未返回 206，请检查签名和 Range 支持','Expected 206. Check signature and Range support') + ' (HTTP ' + response.status + ')')
    if (response.headers.get('Content-Range') !== 'bytes 1-8/' + probe.payload.length || !response.headers.get('ETag'))
      throw Error(tr('检查 Content-Range，并在桶 CORS 中暴露 Content-Range 和 ETag',
        'Check Content-Range and expose Content-Range and ETag via bucket CORS'))
    if (response.headers.get('Content-Length') !== '8' || await response.text() !== probe.payload.slice(1,9))
      throw Error(tr('直连返回的字节长度或内容不符','Unexpected length or bytes from storage'))
    return Math.round(performance.now() - started)
  } finally {
    if (!response.bodyUsed) await response.body?.cancel()
  }
}

export function Storage({ config, apps }: Props) {
  const { data } = useApi<Overview>('overview')
  const { data: instances, error } = useApi<Instance[]>('storages')
  const { message, modal } = App.useApp()
  const navigate = useNavigate()
  const [editor, edit] = useState<Partial<Instance>>()
  const [busy, setBusy] = useState(false)
  const [form] = Form.useForm()
  const [shares, setShares] = useState<string[]>([])
  const discovery = useRef(0)
  const protocol = Form.useWatch('type', form)
  const editing = !!editor?.version
  const values = Form.useWatch([], form) ?? {}
  const previous = editor?.config
  const changed = (...fields: string[]) => editing && fields.some(key => (values[key] ?? null) !== (previous?.[key] ?? null))
  const remoteDirectory = protocol === 'SFTP' || protocol === 'SMB'
  const credentialsChanged = protocol === 'S3' ? changed('endpoint')
    : protocol === 'WEBDAV' ? changed('endpoint', 'username')
    : protocol === 'SMB' ? changed('host', 'port', 'domain', 'username')
    : protocol === 'SFTP' && changed('host', 'port', 'fingerprint', 'username')
  const keepSecrets = editing && !credentialsChanged
  const locationChanged = credentialsChanged || (remoteDirectory && changed('root', 'share'))
    || (protocol === 'S3' && changed('region', 'pathStyle'))
  const discoverMode = protocol === 'SMB' && !values.share?.trim()
  const directoryMode = protocol === 'LOCAL' || remoteDirectory || protocol === 'WEBDAV'
  const useRoot = directoryMode && values.useRoot && editor?.storageId !== 'LOCAL'
  const removed = editing && previous?.buckets.some(key => {
    if (protocol === 'S3') return !values.buckets?.includes(key)
    if (!directoryMode) return false
    const folder = mappedFolder(previous, key)
    if (discoverMode) return !values.selectedShares?.includes(folder)
    return useRoot ? folder !== '' : !values.directories?.includes(folder)
  })
  const required = [{ required: true }]
  const refresh = () => invalidate('storages', 'storage-config', 'overview')
  function open(row: Partial<Instance>) {
    discovery.current++
    setShares([])
    form.resetFields()
    const settings = row.config
    const names = settings ? settings.buckets.map(key => mappedFolder(settings, key)) : []
    if (row.type === 'SMB' && !settings?.share) setShares(names)
    form.setFieldsValue({ ...row, ...row.config, downloadMode: settings?.downloadMode ?? 'PROXY',
      selectedShares: row.type === 'SMB' && !settings?.share ? names : [],
      directories: row.version && (row.type !== 'SMB' || settings?.share) ? names.filter(Boolean) : [],
      useRoot: !row.version || names[0] === '' })
    edit(row)
  }
  async function discoverShares() {
    const request = ++discovery.current
    try {
      const config = await form.validateFields(['host','port','username','password','domain','signingRequired'])
      if (request !== discovery.current) return
      setBusy(true)
      const names = await api<string[]>('storages/smb-shares', {
        type:'SMB', storageId:editor?.storageId, name:editor?.name, version:editor?.version ?? 0, config
      })
      if (request !== discovery.current) return
      setShares(Array.from(new Set<string>([...(form.getFieldValue('selectedShares') ?? []), ...names])))
      if (!names.length) {
        message.warning(tr('未发现可见的磁盘共享，请手动填写共享名','No visible disk shares. Enter a share name manually.'))
        return
      }
      if (!form.getFieldValue('selectedShares')?.length && names.length === 1)
        form.setFieldValue('selectedShares', names)
      message.success(tr('已获取共享列表，请确认要接入的共享','Shares discovered. Confirm the shares to use.'))
      form.scrollToField('selectedShares', {block:'center'})
    } catch (e) {
      if (request === discovery.current && e instanceof Error)
        message.error(tr('无法枚举共享，请检查连接和权限，或手动填写共享名。','Unable to list shares. Check access or enter a share manually. ') + e.message)
    } finally { setBusy(false) }
  }
  async function submit(test: boolean | 'direct') {
    try {
      if (discoverMode && !form.getFieldValue('selectedShares')?.length) {
        if (!shares.length) await discoverShares()
        else message.warning(tr('请先选择至少一个共享','Select at least one share'))
        return
      }
      const { name, type, directories, selectedShares, useRoot: rootOnly, ...config } = await form.validateFields()
      if (directoryMode) {
        if (discoverMode && selectedShares.length > 32) throw Error(tr('最多选择 32 个共享','Select at most 32 shares'))
        const names = discoverMode ? selectedShares : rootOnly ? [''] : directories
        if (discoverMode) delete config.share
        Object.assign(config, directorySettings(names, editing ? previous : undefined))
      }
      const body = { storageId:editor?.storageId, name, type, config, version: editor?.version ?? 0 }
      setBusy(true)
      if (test === 'direct') {
        const probe = await api<DirectProbe>('storages/test-direct', body)
        let latency: number
        try {
          latency = await verifyDirectDownload(probe)
        } finally {
          try { await api('storages/test-direct/' + probe.id + '/finish', {}) }
          catch { message.warning(tr('测试对象清理失败，请检查删除权限','Probe cleanup failed. Check delete permission.')) }
        }
        message.success(tr('直连成功，Range 与内容校验通过','Direct download verified') + ' · ' + latency + ' ms')
      } else if (test) {
        const result = await api<{ latency: number }>('storages/test', body)
        message.success(tr('连接成功', 'Connected') + ' · ' + result.latency + ' ms')
      } else {
        const { storageId } = await api<{storageId:string}>('storages', body)
        invalidate('storages/' + storageId + '/objects')
        edit(undefined)
        refresh()
        message.success(tr('存储配置已生效', 'Storage saved'))
      }
    } catch (e) { if (e instanceof Error) message.error(errorDetail(e)) }
    finally { setBusy(false) }
  }
  async function change(row: Instance, action: string) {
    try {
      await api('storages/' + row.storageId + '/' + action + '?version=' + row.version, {})
      refresh()
      if (action === 'default') message.success(tr('系统默认存储已更新。已有应用保留各自的上传空间。', 'System default updated. Existing apps keep their upload locations.'))
    } catch (e) { message.error(errorDetail(e)) }
  }
  function confirm(row: Instance, action: string) {
    modal.confirm({
      title: (action === 'delete' ? tr('删除实例', 'Delete instance') : tr('禁用实例', 'Disable instance')) + ' · ' + row.name,
      content: action === 'delete' ? tr('仅移除配置，保留存储中的文件。', 'Only the configuration will be removed.')
        : tr('该实例的文件和上传任务将暂时无法访问。', 'Files and uploads will be unavailable until re-enabled.'),
      okButtonProps: { danger: true }, onOk: () => change(row, action),
    })
  }
  const secret = (key: string, label: string, optional = false) => (
    <Form.Item name={key} label={label} rules={keepSecrets || optional ? [] : required}>
      <Input.Password autoComplete="new-password" placeholder={keepSecrets ? tr('留空保留原值', 'Leave blank to keep') : ''} />
    </Form.Item>
  )
  return (
    <>
      <PageHead title={tr('存储实例', 'Storage instances')}>
        <Button type="primary" icon={<Plus size={16} />} onClick={() => open({ type: 'S3', config: {
          buckets: ['restfs'], pathStyle: true, region: 'us-east-1',
        } })}>{tr('新增存储', 'Add storage')}</Button>
      </PageHead>
      {error && <Alert type="error" message={errorDetail(error)} />}
      <div className="cards resource-cards">
        {instances?.map((row, i) => {
          const groups = data?.groups.filter((r) => r.storage_id === row.storageId) ?? []
          const totalFiles = groups.reduce((n, x) => n + Number(x.files), 0)
          const totalBytes = groups.reduce((n, x) => n + Number(x.bytes), 0)
          const boundApps = apps.filter((a) => a.locations.some((l) => l.storageId === row.storageId))
          const Icon = row.type === 'S3' ? Cloud
            : row.type === 'WEBDAV' ? Globe
            : row.type === 'SFTP' ? Terminal
            : row.type === 'SMB' ? Network
            : HardDrive
          const endpointText = row.config.endpoint || row.config.host || tr('本地数据目录', 'Local volume')
          const shownBuckets = row.config.buckets.slice(0, 4)
          const hiddenBuckets = row.config.buckets.slice(4)
          const menuItems = [
            ...(row.enabled ? [{
              key: 'default',
              icon: <Star size={14} />,
              label: row.primary ? tr('取消系统默认', 'Clear system default') : tr('设为系统默认', 'Set system default'),
              onClick: () => change(row, row.primary ? 'clear-default' : 'default'),
            }] : []),
            {
              key: 'toggle',
              icon: <Power size={14} />,
              label: row.enabled ? tr('禁用实例', 'Disable') : tr('启用实例', 'Enable'),
              danger: row.enabled,
              onClick: () => row.enabled ? confirm(row, 'disable') : change(row, 'enable'),
            },
            ...(!row.enabled && row.storageId !== 'LOCAL' ? [{
              key: 'delete',
              icon: <Trash2 size={14} />,
              label: tr('删除实例', 'Delete'),
              danger: true,
              onClick: () => confirm(row, 'delete'),
            }] : []),
          ]
          const browse = () => navigate('/explorer?storageId=' + row.storageId)
          return (
            <section
              className={'surface lift res-card' + (row.primary ? ' is-primary' : '') + (row.enabled ? '' : ' is-disabled')}
              onClick={row.enabled ? cardClick(browse) : undefined}
              key={row.storageId}
              style={{ animationDelay: Math.min(i, 6) * 25 + 'ms' }}
            >
              <div className="res-head">
                <span className="res-icon">
                  <Icon size={19} strokeWidth={1.8} />
                </span>
                <div className="res-title grow">
                  <div className="line">
                    <h3 className="ellipsis grow" title={row.name}>{row.name}</h3>
                    {row.primary && (
                      <span className="res-pill accent">{tr('系统默认', 'Default')}</span>
                    )}
                    <span className={'res-status ' + (row.enabled ? 'is-on' : 'is-off')}>
                      <i />
                      {row.enabled ? tr('启用中', 'Enabled') : tr('已禁用', 'Disabled')}
                    </span>
                  </div>
                  <div className="res-sub">
                    <span>{row.type}</span>
                    {row.type === 'S3' && (
                      <>
                        <span className="res-sep">·</span>
                        <span>{row.config.downloadMode === 'REDIRECT' ? tr('302 直连', '302 Direct') : tr('代理', 'Proxy')}</span>
                      </>
                    )}
                    <span className="res-sep">·</span>
                    <code className="ellipsis" title={endpointText}>{endpointText}</code>
                  </div>
                </div>
              </div>

              <div className="res-metrics">
                <div>
                  <small>{tr('已用容量', 'Storage')}</small>
                  <strong>{data ? bytes(totalBytes) : '—'}</strong>
                </div>
                <div>
                  <small>{tr('文件数量', 'Files')}</small>
                  <strong>{data ? totalFiles.toLocaleString() : '—'}</strong>
                </div>
                <Tooltip title={boundApps.length ? boundApps.map(appLabel).join(' · ') : tr('暂无关联应用', 'No apps bound')}>
                  <div>
                    <small>{tr('接入应用', 'Apps')}</small>
                    <strong>{boundApps.length}</strong>
                  </div>
                </Tooltip>
              </div>

              <div className="res-info">
                <div className="res-tags">
                  {shownBuckets.map((bucket) => (
                    <Tooltip key={bucket} title={storagePath(row, bucket)}>
                      <span className="bucket-pill">
                        <Box size={12} />
                        <span className="ellipsis">{spaceName(row, bucket)}</span>
                      </span>
                    </Tooltip>
                  ))}
                  {!!hiddenBuckets.length && (
                    <Tooltip title={hiddenBuckets.map((b) => storagePath(row, b)).join('\n')}>
                      <span className="more">+{hiddenBuckets.length}</span>
                    </Tooltip>
                  )}
                </div>
              </div>

              <div className="res-foot">
                <div className="line">
                  <Button type="text" size="small" onClick={() => open(row)}>
                    {tr('配置与测试', 'Configure')}
                  </Button>
                  <ResourceButton kind="storage" id={row.storageId} label={row.name} />
                  <Dropdown menu={{ items: menuItems }} trigger={['click']} placement="bottomLeft">
                    <Button
                      type="text"
                      size="small"
                      className="res-more"
                      aria-label={tr('更多操作', 'More actions')}
                      icon={<MoreHorizontal size={15} />}
                    />
                  </Dropdown>
                </div>
                {row.enabled && (
                  <Button
                    type="link"
                    size="small"
                    className="res-go"
                    onClick={browse}
                  >
                    {tr('浏览空间', 'Browse')}
                    <ArrowUpRight size={14} />
                  </Button>
                )}
              </div>
            </section>
          )
        })}
      </div>
      <SidePanel icon={HardDrive} open={!!editor} forceRender onClose={() => { discovery.current++; edit(undefined) }}
        title={editing ? tr('存储配置', 'Edit storage') : tr('新增存储', 'Add storage')}
        footer={<><Button icon={<Cable size={16}/>} loading={busy} onClick={() => submit(true)}>{tr('测试连接', 'Test connection')}</Button>
          <Button loading={busy} type="primary" onClick={() => submit(false)}>{tr('验证并保存', 'Verify & save')}</Button></>}>
        <Form form={form} layout="vertical" preserve={false} onValuesChange={delta => {
          if (Object.keys(delta).some(k => ['type','host','port','username','password','domain','signingRequired','share'].includes(k))) {
            discovery.current++
            setShares(editing ? form.getFieldValue('selectedShares') ?? [] : [])
            if (!editing) form.setFieldValue('selectedShares', [])
          }
        }}>
          <Group title={tr('存储类型','Protocol')}>
            <Form.Item name="type" rules={required}>
              <Radio.Group className="protocols" disabled={editing}
                onChange={event => {
                  const smb = event.target.value === 'SMB'
                  form.setFieldsValue({ port: smb ? 445 : 22, root: smb ? '/' : '/upload' })
                }} aria-label={tr('存储类型','Protocol')}>
                {[
                  {value:'S3', label:'S3', Icon:Cloud},
                  {value:'SMB', label:'SMB', Icon:HardDrive},
                  {value:'SFTP', label:'SFTP', Icon:Server},
                  {value:'WEBDAV', label:'WebDAV', Icon:Globe},
                  {value:'LOCAL', label:tr('本地','Local'), Icon:HardDrive},
                ].map(({value,label,Icon}) => <Radio.Button key={value} value={value}>
                  <Icon size={21} strokeWidth={1.7}/>{label}
                </Radio.Button>)}
              </Radio.Group>
            </Form.Item>
          </Group>
          <Group title={tr('实例信息','Instance')}>
            <Form.Item name="name" label={tr('实例名称', 'Name')}
              rules={[{required:true, whitespace:true, message:tr('请输入实例名称','Enter a name')}]}>
              <Input maxLength={128} placeholder={tr('例如：家庭 NAS','e.g. Home NAS')}/>
            </Form.Item>
          {protocol === 'S3' && <Form.Item name="buckets" preserve label={tr('存储桶（首项为默认）', 'Buckets (first is default)')} rules={required}>
            <Select mode="tags" tokenSeparators={[',']} />
          </Form.Item>}
          </Group>
          {protocol && protocol !== 'LOCAL' && <Group title={tr('连接设置','Connection')}>
          {(protocol === 'S3' || protocol === 'WEBDAV') && <Form.Item name="endpoint" extra={protocol === 'WEBDAV' ? tr('可选择根目录或多个子目录，托管文件位于各目录的 .restfs 下','Select the root or subfolders. Managed files use .restfs in each folder.') : undefined}
            label={protocol === 'WEBDAV' ? tr('WebDAV 根目录 URL', 'WebDAV root URL') : 'Endpoint'} rules={required}>
            <Input placeholder={protocol === 'WEBDAV' ? 'https://nas.example.com/dav/' : 'https://s3.example.com'} />
          </Form.Item>}
          {protocol === 'S3' && <>
            <Form.Item name="region" label="Region"><Input placeholder="us-east-1" /></Form.Item>
            <div className="panel-flags">
              <Form.Item name="pathStyle" valuePropName="checked"><Checkbox>Path Style</Checkbox></Form.Item>
              <Form.Item name="useProxy" valuePropName="checked"><Checkbox>{tr('使用系统代理', 'Use system proxy')}</Checkbox></Form.Item>
            </div>
            <Form.Item name="downloadMode" label={tr('下载方式','Downloads')}>
              <Select options={[
                {value:'PROXY', label:tr('RestFS 代理','RestFS proxy')},
                {value:'REDIRECT', label:tr('302 直连对象存储','302 redirect to storage')},
              ]}/>
            </Form.Item>
            {values.downloadMode === 'REDIRECT' && <>
              <Form.Item extra={tr('在首个桶临时写入 32 字节，浏览器直读并核对 Range，随后删除。无需保存配置。',
                'Writes 32 temporary bytes to the first bucket, checks a browser Range GET, then deletes the object. No save required.')}>
                <Button icon={<Cable size={16}/>} loading={busy} onClick={() => submit('direct')}>{tr('测试直连','Test direct download')}</Button>
              </Form.Item>
              <Form.Item name="publicEndpoint" label={tr('公网 Endpoint','Public endpoint')}
                extra={tr('留空使用上方 Endpoint。请确认客户端可访问，浏览器跨域读取还需配置 CORS。',
                  'Defaults to the endpoint above. Clients must reach it. Configure CORS for cross-origin reads.')}>
                <Input placeholder="https://s3.example.com"/>
              </Form.Item>
              <Form.Item name="presignExpireSeconds" label={tr('预签名有效期（秒）','Presigned URL lifetime (seconds)')}>
                <InputNumber min={1} max={604800} precision={0} placeholder="900"/>
              </Form.Item>
              <Form.Item name="previewCacheSeconds" label={tr('预览缓存（秒）','Preview cache (seconds)')}
                extra={tr('0 禁用。仅浏览器私有缓存，最长不超过预签名有效期。','0 disables caching. Private cache expires with the signed URL or sooner.')}>
                <InputNumber min={0} max={604800} precision={0} placeholder="0"/>
              </Form.Item>
            </>}
          </>}
          {remoteDirectory && <>
            <div className="panel-pair host-port">
            <Form.Item name="host" label={tr('主机', 'Host')} rules={required}><Input /></Form.Item>
            <Form.Item name="port" label={tr('端口', 'Port')}><InputNumber min={1} max={65535} placeholder={protocol === 'SMB' ? '445' : '22'}/></Form.Item>
            </div>
            {protocol === 'SMB' ? <>
              <Form.Item name="share" label={tr('共享名（可选）','Share name (optional)')}>
                <Input allowClear placeholder={tr('留空自动获取共享，或手动填写','Leave blank to discover or enter manually')}/>
              </Form.Item>
              <Form.Item name="signingRequired" valuePropName="checked"
                extra={tr('未勾选时按服务端要求协商。建议在不受信任的网络中强制签名。','Otherwise negotiate with the server. Require signing on untrusted networks.')}>
                <Checkbox>{tr('强制 SMB 签名','Require SMB signing')}</Checkbox>
              </Form.Item>
              <Form.Item name="domain" label={tr('域（可选）','Domain (optional)')}><Input/></Form.Item>
            </> : <Form.Item name="fingerprint" label={tr('主机指纹', 'Host fingerprint')} rules={required}><Input placeholder="SHA256:..."/></Form.Item>}
            <Form.Item name="root" preserve extra={protocol === 'SMB' ? tr('共享内已有的目录，/ 表示共享根目录','Existing path within the share, or / for its root') : undefined} label={tr('根目录', 'Root folder')} rules={required}><Input /></Form.Item>
          </>}
          </Group>}
          {directoryMode && !discoverMode && <Group title={tr('存储空间','Storage spaces')}>
            {editor?.storageId !== 'LOCAL' && <Form.Item name="useRoot" preserve valuePropName="checked">
              <Checkbox>{tr('直接使用根目录','Use root directory directly')}</Checkbox>
            </Form.Item>}
            {!useRoot && <Form.Item name="directories" preserve label={protocol !== 'LOCAL' ? tr('远程子目录','Remote folders') : tr('本地子目录','Local folders')}
              extra={tr('输入目录名后按回车，首项为默认空间。支持中文和空格。','Press Enter after each name. The first folder is the default.')}
              rules={[{validator: (_, names: string[]) => names?.length && names.length <= 32 &&
                names.every(n => n.trim() && !n.startsWith('.') && !/[/:\\%<>"|?*]/.test(n) && !/[. ]$/.test(n))
                ? Promise.resolve() : Promise.reject(Error(tr('请填写 1 至 32 个有效子目录名','Enter 1 to 32 valid folder names')))}]}>
              <Select mode="tags" placeholder={tr('例如：家庭相册','e.g. Family photos')} />
            </Form.Item>}
            {useRoot && <small>{protocol === 'WEBDAV' ? values.endpoint : remoteDirectory ? values.root : tr('当前实例的独立数据目录','This instance’s own data directory')}</small>}
          </Group>}
          {protocol && protocol !== 'LOCAL' && <Group title={tr('身份验证','Authentication')}>
          {protocol === 'S3' && <>
            {secret('accessKey', 'Access Key')}{secret('secretKey','Secret Key')}{secret('sessionToken','Session Token',true)}
          </>}
          {(remoteDirectory || protocol === 'WEBDAV') && <>
            <Form.Item name="username" label={tr('用户名', 'Username')} rules={required}><Input /></Form.Item>
            {secret('password',tr('密码','Password'))}
          </>}
          </Group>}
          {discoverMode && <Group title={tr('共享与存储空间','Shares and storage spaces')}>
            <Button icon={<Cable size={16}/>} loading={busy} onClick={discoverShares}>
              {tr('获取共享列表','List shares')}
            </Button>
            <Form.Item name="selectedShares" label={tr('选择共享（可多选）','Select shares')}
              extra={tr('每个共享对应一个存储空间，首项为默认。无法枚举时可在上方手动填写共享名。',
                'Each share becomes a space. The first is the default. If listing fails, enter a share name above.')}>
              <Checkbox.Group options={shares}/>
            </Form.Item>
          </Group>}
          {removed && <Alert type="info" showIcon message={tr(
            '只能移除未被应用、文件或上传任务引用的空间。原目录和文件会保留。',
            'Only unused spaces can be removed. Existing directories and files are kept.'
          )} />}
          {locationChanged && <Alert type="warning" showIcon
            message={tr('更换存储位置需新建实例，或先禁用无引用的实例。', 'Use a new instance or disable an unused instance before changing location.')}
            description={credentialsChanged ? tr('连接信息已变更，请重新填写凭据。', 'Enter credentials again for the new connection.') : undefined} />}
        </Form>
      </SidePanel>
      <section className="surface section">
        <h3>{tr('存储空间','Storage spaces')}</h3>
        {instances?.filter(row => row.enabled).flatMap(row => row.config.buckets.map(name => {
          const g = data?.groups.filter((r) => r.storage_id === row.storageId && r.bucket_name === name) || []
          return (
            <div key={row.storageId + "/" + name} className="line bucket wrap">
              <Box size={18} />
              <b>{row.name} / {spaceName(row, name)}</b>
              {config.defaultStorageId === row.storageId && config.defaultBucket === name && <Tag>{tr('默认', 'Default')}</Tag>}
              <small className="grow">
                {apps
                  .filter((a) => a.locations.some(l => l.storageId === row.storageId && l.bucket === name))
                  .map(appLabel)
                  .join(' · ')}
              </small>
              <span>
                {g.reduce((n, x) => n + Number(x.files), 0)} {tr('个文件', 'files')}
              </span>
              <b>{bytes(g.reduce((n, x) => n + Number(x.bytes), 0))}</b>
            </div>
          )
        }))}
      </section>
      <section className="surface section">
        <h3>{tr('服务端上传限制', 'Upload limits')}</h3>
        <dl>
          {[
            [tr('最大文件', 'Max file'), bytes(config.limits.maxFileSize)],
            [tr('普通上传', 'Simple'), bytes(config.limits.maxSimpleUploadSize)],
            [tr('最大分片', 'Max part'), bytes(config.limits.maxPartSize)],
            [tr('分片数量', 'Max parts'), config.limits.maxParts],
          ].map(([name, v]) => (
            <div key={name}>
              <dt>{name}</dt>
              <dd>{v}</dd>
            </div>
          ))}
        </dl>
      </section>
    </>
  )
}
