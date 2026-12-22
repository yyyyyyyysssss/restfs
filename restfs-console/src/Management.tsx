import { useQuery } from '@tanstack/react-query'
import type { Session } from '@restfs/sdk'
import { FileSummary, Group, Properties, SidePanel } from './SidePanel'
import { useState } from 'react'
import {
  App,
  Alert,
  Button,
  Checkbox,
  Radio,
  Form,
  Input,
  InputNumber,
  Modal,
  Progress,
  Select,
  Switch,
  Table,
  Tag,
} from 'antd'
import {
  AppWindow,
  Cloud,
  Globe,
  Cable,
  Star,
  X,
  ArrowUpRight,
  Box,
  Copy,
  HardDrive,
  KeyRound,
  Plus,
  RefreshCw,
  Server,
} from 'lucide-react'
import {
  api,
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
  appName,
} from './api'
import { Transfers } from './Transfer'
import { useLocation, useNavigate } from 'react-router-dom'
import dayjs from 'dayjs'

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
type Keys = { appId: string; appSecret: string }
function LocationEditor({ config, value = [], onChange }: {
  config: Config; value?: Placement[]; onChange?: (rows: Placement[]) => void
}) {
  const space = useSpaces()
  const available = config.storageIds.flatMap(storageId => (config.instanceBuckets[storageId] || []).map(bucket => ({
    storageId, bucket, name: space(storageId, bucket).slice(0, 128)
  }))).filter(l => !value.some(v => v.storageId === l.storageId && v.bucket === l.bucket))
  return <div className="location-list">
    {value.map((l,i) => <div key={l.storageId + '/' + l.bucket}>
      <div className="line">
        <Input maxLength={128} value={space(l.storageId, l.bucket, l.name)} aria-label={tr('空间名称','Space name')}
          onChange={e => onChange?.(value.map(v => v === l ? {...v,name:e.target.value} : v))}/>
        <Button type="text" disabled={!i} title={tr('设为默认','Set default')}
          onClick={() => onChange?.([l, ...value.filter(v => v !== l)])}
          icon={<Star size={17} fill={i ? 'none':'#f4b843'} color={i ? undefined:'#f4b843'}/>}/>
        <Button type="text" disabled={value.length === 1} title={tr('移除','Remove')}
          onClick={() => onChange?.(value.filter(v => v !== l))} icon={<X size={16}/>}/>
      </div>
      <small>{space(l.storageId, l.bucket)}{!i && tr(' · 默认',' · Default')}
        {!config.instanceBuckets[l.storageId]?.includes(l.bucket) && tr(' · 不可用',' · Unavailable')}</small>
    </div>)}
    {!!available.length && <Select value={null} placeholder={tr('添加存储空间','Add space')}
      onChange={i => onChange?.([...value, available[Number(i)]])}
      options={available.map((l,i) => ({label:l.name, value:String(i)}))}/>}
  </div>
}

export function Applications({ apps, config }: Props) {
  const space = useSpaces()
  const { state } = useLocation()
  const source = apps.find(a => a.appId === state?.useSystemDefault)
  const [editor, setEditor] = useState<Partial<Application> | undefined>(() => {
    if (!source) return
    const { defaultStorageId: storageId, defaultBucket: bucket } = config
    const existing = source.locations.find(l => l.storageId === storageId && l.bucket === bucket)
    return { ...source, locations: [
      existing ?? { storageId, bucket, name: space(storageId, bucket).slice(0, 128) },
      ...source.locations.filter(l => l !== existing),
    ] }
  })
  const [keys, setKeys] = useState<Keys>()
  const [busy, setBusy] = useState(false)
  const { message, modal } = App.useApp()
  const navigate = useNavigate()
  async function save(input: Application & { active: boolean }) {
    setBusy(true)
    try {
      const id = editor?.appId
      const { active, ...body } = input
      const res = await api<Keys>(
        id ? 'apps/' + id + '?status=' + (active ? 'ACTIVE' : 'DISABLED') : 'apps',
        body,
        id ? 'PATCH' : 'POST',
      )
      await cache.invalidateQueries({queryKey:['apps']})
      setEditor(undefined)
      if (source) navigate('/', {replace:true})
      if (res) setKeys(res)
      else message.success(tr('配置已更新', 'Settings saved'))
    } catch (e) {
      message.error((e as Error).message)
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
  return (
    <>
      <PageHead title={tr('应用空间', 'Applications')}>
        <Button type="primary" icon={<Plus size={16} />} onClick={() => setEditor({})}>
          {tr('创建应用', 'New app')}
        </Button>
      </PageHead>
      <div className="cards">
        {apps.map((a, i) => (
          <section className="surface lift" key={a.appId} style={{ animationDelay: i * 35 + 'ms' }}>
            <div className="line">
              <span className="symbol">
                <AppWindow />
              </span>
              <b className="grow ellipsis">{a.appName}</b>
              <Tag color={a.status === 'ACTIVE' ? 'green' : 'default'}>{a.status}</Tag>
            </div>
            <p className="line">
              <code className="ellipsis">{a.appId}</code>
              <Button
                type="text"
                size="small"
                icon={<Copy size={14} />}
                onClick={() =>
                  navigator.clipboard.writeText(a.appId).then(() => message.success(tr('已复制', 'Copied')))
                }
              />
            </p>
            <p>
              {a.locations.map(l => space(l.storageId, l.bucket, l.name)).join(', ')} · {bytes(a.maxSize)}
            </p>
            <div className="line wrap">
              {a.permissions.map((p) => (
                <Tag key={p}>{p}</Tag>
              ))}
            </div>
            <div className="line bottom">
              <Button type="text" onClick={() => setEditor(a)}>
                {tr('编辑', 'Edit')}
              </Button>
              <Button type="text" icon={<KeyRound size={14} />} onClick={() => rotate(a)}>
                {tr('重置密钥', 'Reset key')}
              </Button>
              <Button
                type="link"
                onClick={() => {
                  prefs.setState({ app: a.appId })
                  navigate('/')
                }}
              >
                {tr('文件', 'Files')}
                <ArrowUpRight size={14} />
              </Button>
            </div>
          </section>
        ))}
      </div>
      {!apps.length && (
        <div className="blank surface">
          <AppWindow size={44} />
          <p>{tr('创建应用后，即可开始上传文件。', 'Create an app to start uploading.')}</p>
        </div>
      )}
      <SidePanel icon={AppWindow}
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
              locations: [{storageId:config.defaultStorageId, bucket:config.defaultBucket,
                name:space(config.defaultStorageId, config.defaultBucket).slice(0,128)}],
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
              '已将系统默认空间排到首位。保存后，应用将获得列表中各空间的访问权限，后续上传默认使用首项。已有文件不会迁移。',
              'The system default is listed first. Saving grants access to the listed locations and uses the first for future uploads. Existing files stay in place.'
            )}/>}
            <Form.Item name="locations" rules={[{
              validator: (_, rows: Placement[]) => rows.length && rows.every(r => r.name.trim())
                ? Promise.resolve() : Promise.reject(Error(tr('请填写空间名称','Name each space')))
            }]}>
              <LocationEditor config={config}/>
            </Form.Item>
            </Group>
            <Group title={tr('访问与限制','Access and limits')}>
            <Form.Item name="defaultVisibility" label={tr('默认访问权限','Default visibility')}>
              <Select options={[{value:'PRIVATE', label:tr('私有','Private')},
                {value:'PUBLIC',label:tr('公开（需 PUBLIC 权限）','Public (requires PUBLIC)')}]}/>
            </Form.Item>
            <Form.Item
              name="maxSize"
              label={tr('文件上限（字节）', 'Max size (bytes)')}
              rules={[{ required: true }]}
            >
              <InputNumber precision={0} style={{ width: '100%' }} min={1} max={config.limits.maxFileSize} />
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
        title={tr('保存应用凭证', 'Save credentials')}
        onCancel={() => setKeys(undefined)}
        destroyOnHidden
        mask={{ closable: false }}
        footer={
          <Button type="primary" onClick={() => setKeys(undefined)}>
            {tr('已安全保存', 'Saved')}
          </Button>
        }
      >
        <Alert
          type="warning"
          showIcon
          title={tr('密钥仅显示一次，请保存到可信后端。', 'Shown once. Store on a trusted server.')}
        />
        {keys &&
          Object.entries(keys).map(([k, v]) => (
            <div key={k}>
              <p>{k}</p>
              <Input
                readOnly
                value={v}
                suffix={
                  <Button
                    size="small"
                    type="text"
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
      {error && <Alert type="error" showIcon title={error.message}/>}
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
        {error && <Alert type="error" title={error.message} />}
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
            { title: tr('状态', 'Status'), dataIndex: 'status', render: (s) => <Tag>{sessionStatus(s)}</Tag> },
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
                      onClick={() =>
                        modal.confirm({
                          title: tr('取消上传？', 'Cancel upload?'),
                          onOk: async () => {
                            await api('uploads/' + r.id, undefined, 'DELETE')
                            refetch()
                          },
                        })
                      }
                    >
                      {tr('取消', 'Cancel')}
                    </Button>
                  )}
                </>
              ),
            },
          ]}
        />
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
  const root = type === 'SFTP' ? (config.root || '').replace(/\/+$/, '')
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

export function Storage({ config, apps }: Props) {
  const { data } = useApi<Overview>('overview')
  const { data: instances, error } = useApi<Instance[]>('storages')
  const { message, modal } = App.useApp()
  const navigate = useNavigate()
  const [editor, edit] = useState<Partial<Instance>>()
  const [busy, setBusy] = useState(false)
  const [form] = Form.useForm()
  const protocol = Form.useWatch('type', form)
  const editing = !!editor?.version
  const values = Form.useWatch([], form) ?? {}
  const previous = editor?.config
  const changed = (...fields: string[]) => editing && fields.some(key => (values[key] ?? null) !== (previous?.[key] ?? null))
  const credentialsChanged = protocol === 'S3' ? changed('endpoint')
    : protocol === 'WEBDAV' ? changed('endpoint', 'username')
    : protocol === 'SFTP' && changed('host', 'port', 'fingerprint', 'username')
  const keepSecrets = editing && !credentialsChanged
  const locationChanged = credentialsChanged || (protocol === 'SFTP' && changed('root'))
    || (protocol === 'S3' && changed('region', 'pathStyle'))
  const directoryMode = protocol === 'LOCAL' || protocol === 'SFTP'
  const useRoot = directoryMode && values.useRoot && editor?.storageId !== 'LOCAL'
  const webDavFolder = editing ? previous?.buckets[0] : 'restfs'
  const removed = editing && previous?.buckets.some(key => {
    if (protocol === 'S3') return !values.buckets?.includes(key)
    if (!directoryMode) return false
    const folder = mappedFolder(previous, key)
    return useRoot ? folder !== '' : !values.directories?.includes(folder)
  })
  const required = [{ required: true }]
  const refresh = () => invalidate('storages', 'storage-config', 'overview')
  function open(row: Partial<Instance>) {
    form.resetFields()
    const settings = row.config
    const names = settings ? settings.buckets.map(key => mappedFolder(settings, key)) : []
    form.setFieldsValue({ ...row, ...row.config, directories: row.version ? names.filter(Boolean) : [],
      useRoot: !row.version || names[0] === '' })
    edit(row)
  }
  async function submit(test: boolean) {
    try {
      const { name, storageId, type, directories, useRoot: rootOnly, ...config } = await form.validateFields()
      if (type === 'WEBDAV') config.buckets = [webDavFolder]
      if (type === 'SFTP' || type === 'LOCAL') {
        Object.assign(config, directorySettings(rootOnly ? [''] : directories, editing ? previous : undefined))
      }
      const body = { storageId, name, type, config, version: editor?.version ?? 0 }
      setBusy(true)
      if (test) {
        const result = await api<{ latency: number }>('storages/test', body)
        message.success(tr('连接成功', 'Connected') + ' · ' + result.latency + ' ms')
      } else {
        await api('storages', body)
        invalidate('storages/' + storageId + '/objects')
        edit(undefined)
        refresh()
        message.success(tr('存储配置已生效', 'Storage saved'))
      }
    } catch (e) { if (e instanceof Error) message.error(e.message) }
    finally { setBusy(false) }
  }
  async function change(row: Instance, action: string) {
    try {
      await api('storages/' + row.storageId + '/' + action + '?version=' + row.version, {})
      refresh()
      if (action === 'default') message.success(tr('系统默认存储已更新。已有应用保留各自的上传空间。', 'System default updated. Existing apps keep their upload locations.'))
    } catch (e) { message.error((e as Error).message) }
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
          buckets: ['restfs'], pathStyle: true, region: 'us-east-1', port: 22, root: '/upload',
        } })}>{tr('新增存储', 'Add storage')}</Button>
      </PageHead>
      {error && <Alert type="error" message={error.message} />}
      <div className="cards">
        {instances?.map((row) => (
          <section className="surface" key={row.storageId}>
            <div className="line wrap">
              <span className="symbol">{row.type === 'LOCAL' ? <HardDrive /> : <Server />}</span>
              <h2 className="grow">{row.name}</h2>
              {row.primary && <Tag color="blue">{tr('系统默认', 'System default')}</Tag>}
              <Tag color={row.enabled ? 'green' : 'default'}>{row.enabled ? tr('启用中', 'Enabled') : tr('已禁用', 'Disabled')}</Tag>
            </div>
            <p style={{ overflowWrap: 'anywhere' }}>{row.type} · <code>{row.storageId}</code></p>
            <small style={{ overflowWrap: 'anywhere' }}>{row.config.endpoint || row.config.host || tr('本地数据目录', 'Local volume')}</small>
            <p style={{ overflowWrap: 'anywhere' }}>{row.type === 'WEBDAV'
              ? tr('托管上传目录', 'Managed uploads') + ' /' + row.config.buckets[0]
              : row.config.buckets.map(bucket => storagePath(row, bucket)).join(' · ')}</p>
            <div className="line wrap">
              {row.enabled && <Button type="primary" onClick={() => navigate('/explorer?storageId=' + row.storageId)}>{tr('浏览', 'Browse')}</Button>}
              <Button onClick={() => open(row)}>{tr('配置与测试', 'Edit & test')}</Button>
              {!row.primary && row.enabled && <Button onClick={() => change(row, 'default')}>{tr('设为系统默认', 'Set system default')}</Button>}
              {!row.primary && <Button type="text" onClick={() => row.enabled ? confirm(row, 'disable') : change(row, 'enable')}>
                {row.enabled ? tr('禁用', 'Disable') : tr('启用', 'Enable')}</Button>}
              {!row.enabled && row.storageId !== 'LOCAL' && <Button danger type="text" onClick={() => confirm(row, 'delete')}>{tr('删除', 'Delete')}</Button>}
            </div>
          </section>
        ))}
      </div>
      <SidePanel icon={HardDrive} open={!!editor} forceRender onClose={() => edit(undefined)}
        title={editing ? tr('存储配置', 'Edit storage') : tr('新增存储', 'Add storage')}
        footer={<><Button icon={<Cable size={16}/>} loading={busy} onClick={() => submit(true)}>{tr('测试连接', 'Test connection')}</Button>
          <Button loading={busy} type="primary" onClick={() => submit(false)}>{tr('验证并保存', 'Verify & save')}</Button></>}>
        <Form form={form} layout="vertical" preserve={false}>
          <Group title={tr('存储类型','Protocol')}>
            <Form.Item name="type" rules={required}>
              <Radio.Group className="protocols" disabled={editing} aria-label={tr('存储类型','Protocol')}>
                {[
                  {value:'S3', label:'S3', Icon:Cloud},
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
          <div className="panel-pair">
          <Form.Item name="name" label={tr('实例名称', 'Name')} rules={required}><Input maxLength={128}/></Form.Item>
          <Form.Item name="storageId" label={tr('实例编码', 'Storage ID')}
            rules={[{ required:true, pattern: /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/ }]}>
            <Input disabled={editing} placeholder="home-nas" />
          </Form.Item>
          </div>
          {protocol === 'S3' && <Form.Item name="buckets" preserve label={tr('存储桶（首项为默认）', 'Buckets (first is default)')} rules={required}>
            <Select mode="tags" tokenSeparators={[',']} />
          </Form.Item>}
          </Group>
          {protocol && protocol !== 'LOCAL' && <Group title={tr('连接设置','Connection')}>
          {(protocol === 'S3' || protocol === 'WEBDAV') && <Form.Item name="endpoint" extra={protocol === 'WEBDAV' ? tr('从此地址浏览，托管上传写入子目录 /','Browse from this URL. Managed uploads go to /') + webDavFolder : undefined}
            label={protocol === 'WEBDAV' ? tr('WebDAV 根目录 URL', 'WebDAV root URL') : 'Endpoint'} rules={required}>
            <Input placeholder={protocol === 'WEBDAV' ? 'https://nas.example.com/dav/' : 'https://s3.example.com'} />
          </Form.Item>}
          {protocol === 'S3' && <>
            <Form.Item name="region" label="Region"><Input placeholder="us-east-1" /></Form.Item>
            <div className="panel-flags">
              <Form.Item name="pathStyle" valuePropName="checked"><Checkbox>Path Style</Checkbox></Form.Item>
              <Form.Item name="useProxy" valuePropName="checked"><Checkbox>{tr('使用系统代理', 'Use system proxy')}</Checkbox></Form.Item>
            </div>
          </>}
          {protocol === 'SFTP' && <>
            <div className="panel-pair host-port">
            <Form.Item name="host" label={tr('主机', 'Host')} rules={required}><Input /></Form.Item>
            <Form.Item name="port" label={tr('端口', 'Port')}><InputNumber min={1} max={65535} placeholder="22"/></Form.Item>
            </div>
            <Form.Item name="fingerprint" label={tr('主机指纹', 'Host fingerprint')} rules={required}><Input placeholder="SHA256:..."/></Form.Item>
            <Form.Item name="root" preserve label={tr('根目录', 'Root folder')} rules={required}><Input /></Form.Item>
          </>}
          </Group>}
          {directoryMode && <Group title={tr('存储空间','Storage spaces')}>
            {editor?.storageId !== 'LOCAL' && <Form.Item name="useRoot" preserve valuePropName="checked">
              <Checkbox>{tr('直接使用根目录','Use root directory directly')}</Checkbox>
            </Form.Item>}
            {!useRoot && <Form.Item name="directories" preserve label={protocol === 'SFTP' ? tr('远程子目录','Remote folders') : tr('本地子目录','Local folders')}
              extra={tr('输入目录名后按回车，首项为默认空间。支持中文和空格。','Press Enter after each name. The first folder is the default.')}
              rules={[{validator: (_, names: string[]) => names?.length && names.length <= 32 &&
                names.every(n => n.trim() && !n.startsWith('.') && !/[/:\\%<>"|?*]/.test(n) && !/[. ]$/.test(n))
                ? Promise.resolve() : Promise.reject(Error(tr('请填写 1 至 32 个有效子目录名','Enter 1 to 32 valid folder names')))}]}>
              <Select mode="tags" placeholder={tr('例如：家庭相册','e.g. Family photos')} />
            </Form.Item>}
            {useRoot && <small>{protocol === 'SFTP' ? values.root : tr('当前实例的独立数据目录','This instance’s own data directory')}</small>}
          </Group>}
          {protocol && protocol !== 'LOCAL' && <Group title={tr('身份验证','Authentication')}>
          {protocol === 'S3' && <>
            {secret('accessKey', 'Access Key')}{secret('secretKey','Secret Key')}{secret('sessionToken','Session Token',true)}
          </>}
          {(protocol === 'SFTP' || protocol === 'WEBDAV') && <>
            <Form.Item name="username" label={tr('用户名', 'Username')} rules={required}><Input /></Form.Item>
            {secret('password',tr('密码','Password'))}
          </>}
          </Group>}
          {removed && <Alert type="info" showIcon message={tr(
            '只能移除未被应用、文件或上传任务引用的空间。原目录和文件会保留。',
            'Only unused spaces can be removed. Existing directories and files are kept.'
          )} />}
          {locationChanged && <Alert type="warning" showIcon
            message={tr('修改位置不会迁移文件，原有文件和上传任务可能无法访问。', 'Changing the location does not move files. Existing files and uploads may become inaccessible.')}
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
                  .map((a) => a.appName)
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
