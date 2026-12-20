import { useState } from 'react'
import {
  App,
  Alert,
  Button,
  Checkbox,
  Drawer,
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
  invalidate,
  prefs,
  tr,
  useApi,
  type Application,
  type Placement,
  type Config,
  type Overview,
  type Page,
  appName,
} from './api'
import { Transfers } from './Transfer'
import { useNavigate } from 'react-router-dom'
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
  const {data: instances} = useApi<Instance[]>('storages')
  const available = config.storageIds.flatMap(storageId => (config.instanceBuckets[storageId] || []).map(bucket => ({
    storageId, bucket, name: (instances?.find(i => i.storageId === storageId)?.name || storageId) + ' / ' + bucket
  }))).filter(l => !value.some(v => v.storageId === l.storageId && v.bucket === l.bucket))
  return <div className="location-list">
    {value.map((l,i) => <div key={l.storageId + '/' + l.bucket}>
      <div className="line">
        <Input maxLength={128} value={l.name} aria-label={tr('位置名称','Location name')}
          onChange={e => onChange?.(value.map(v => v === l ? {...v,name:e.target.value} : v))}/>
        <Button type="text" disabled={!i} title={tr('设为默认','Set default')}
          onClick={() => onChange?.([l, ...value.filter(v => v !== l)])}
          icon={<Star size={17} fill={i ? 'none':'#f4b843'} color={i ? undefined:'#f4b843'}/>}/>
        <Button type="text" disabled={value.length === 1} title={tr('移除','Remove')}
          onClick={() => onChange?.(value.filter(v => v !== l))} icon={<X size={16}/>}/>
      </div>
      <small>{l.storageId} / {l.bucket}{!i && tr(' · 默认',' · Default')}
        {!config.instanceBuckets[l.storageId]?.includes(l.bucket) && tr(' · 不可用',' · Unavailable')}</small>
    </div>)}
    {!!available.length && <Select value={null} placeholder={tr('添加存储位置','Add location')}
      onChange={i => onChange?.([...value, available[Number(i)]])}
      options={available.map((l,i) => ({label:l.name, value:String(i)}))}/>}
  </div>
}

export function Applications({ apps, config }: Props) {
  const [editor, setEditor] = useState<Partial<Application>>()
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
      setEditor(undefined)
      invalidate('apps')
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
              {a.locations.map(l => l.name).join(', ')} · {bytes(a.maxSize)}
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
      <Drawer
        open={!!editor}
        destroyOnHidden
        onClose={() => setEditor(undefined)}
        size={460}
        title={editor?.appId ? tr('编辑应用', 'Edit app') : tr('创建应用', 'New app')}
      >
        {editor && (
          <Form
            layout="vertical"
            key={editor.appId || 'create'}
            initialValues={{
              permissions: grants.slice(0, 5),
              maxSize: config.limits.maxFileSize,
              locations: [{storageId:config.defaultStorageId, bucket:config.defaultBucket,
                name:config.defaultStorageId + ' / ' + config.defaultBucket}],
              defaultVisibility:'PRIVATE',
              active: editor.status !== 'DISABLED',
              ...editor,
            }}
            onFinish={save}
          >
            <Form.Item
              name="appName"
              label={tr('应用名称', 'Name')}
              rules={[{ required: true, whitespace: true }]}
            >
              <Input maxLength={128} placeholder="Atlas" />
            </Form.Item>
            <Form.Item name="locations" label={tr('存储位置','Locations')} rules={[{
              validator: (_, rows: Placement[]) => rows.length && rows.every(r => r.name.trim())
                ? Promise.resolve() : Promise.reject(Error(tr('请填写位置名称','Name each location')))
            }]}>
              <LocationEditor config={config}/>
            </Form.Item>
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
            <Button block loading={busy} htmlType="submit" type="primary">
              {tr('保存', 'Save')}
            </Button>
          </Form>
        )}
      </Drawer>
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
export function Sessions({ apps }: { apps: Application[] }) {
  const [stack, setStack] = useState<number[]>([]),
    [state, setState] = useState('')
  const app = prefs((s) => s.app)
  const { data, error, refetch, isFetching } = useApi<Page>(
    'uploads?appId=' + app + '&status=' + state + (stack.length ? '&cursor=' + stack.at(-1) : ''),
    15000,
  )
  const { modal, message } = App.useApp()
  return (
    <>
      <PageHead title={tr('传输中心', 'Transfers')} />
      <Transfers apps={apps} />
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
            ].map((value) => ({ value, label: value || tr('全部状态', 'All statuses') }))}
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
            { title: tr('状态', 'Status'), dataIndex: 'status', render: (s) => <Tag>{s}</Tag> },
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
                    onClick={async () => {
                      try {
                        const v = await api<{ uploadedParts: number[]; errorCode: string }>('uploads/' + r.id)
                        modal.info({
                          title: r.filename,
                          content: (
                            <>
                              <p>{r.id}</p>
                              <p>
                                {r.storage_id} / {r.bucket}
                              </p>
                              <p>
                                {bytes(r.uploaded_bytes)} / {bytes(r.size)}
                              </p>
                              {v.errorCode}
                              <pre>{v.uploadedParts.join(', ')}</pre>
                            </>
                          ),
                        })
                      } catch (e) {
                        message.error((e as Error).message)
                      }
                    }}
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

type Instance = {
  storageId: string
  type: string
  name: string
  version: number
  enabled: boolean
  primary: boolean
  config: { buckets: string[]; endpoint?: string; host?: string; [key: string]: unknown }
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
  const locked = !!editor?.version
  const required = [{ required: true }]
  const refresh = () => invalidate('storages', 'storage-config', 'overview')
  function open(row: Partial<Instance>) {
    form.resetFields()
    form.setFieldsValue({ ...row, ...row.config })
    edit(row)
  }
  async function submit(test: boolean) {
    try {
      const { name, storageId, type, ...config } = await form.validateFields()
      const body = { storageId, name, type, config, version: editor?.version ?? 0 }
      setBusy(true)
      if (test) {
        const result = await api<{ latency: number }>('storages/test', body)
        message.success(tr('连接成功', 'Connected') + ' · ' + result.latency + ' ms')
      } else {
        await api('storages', body)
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
    <Form.Item name={key} label={label} rules={locked || optional ? [] : required}>
      <Input.Password autoComplete="new-password" placeholder={locked ? tr('留空保留原值', 'Leave blank to keep') : ''} />
    </Form.Item>
  )
  return (
    <>
      <PageHead title={tr('存储实例', 'Storage instances')}>
        <Button type="primary" icon={<Plus size={16} />} onClick={() => open({ type: 'S3', config: {
          buckets: [config.defaultBucket], pathStyle: true, region: 'us-east-1', port: 22, root: '/upload',
        } })}>{tr('新增存储', 'Add storage')}</Button>
      </PageHead>
      {error && <Alert type="error" message={error.message} />}
      <div className="cards">
        {instances?.map((row) => (
          <section className="surface" key={row.storageId}>
            <div className="line wrap">
              <span className="symbol">{row.type === 'LOCAL' ? <HardDrive /> : <Server />}</span>
              <h2 className="grow">{row.name}</h2>
              {row.primary && <Tag color="blue">{tr('默认', 'Default')}</Tag>}
              <Tag color={row.enabled ? 'green' : 'default'}>{row.enabled ? tr('启用中', 'Enabled') : tr('已禁用', 'Disabled')}</Tag>
            </div>
            <p style={{ overflowWrap: 'anywhere' }}>{row.type} · <code>{row.storageId}</code></p>
            <small style={{ overflowWrap: 'anywhere' }}>{row.config.endpoint || row.config.host || tr('本地数据目录', 'Local volume')}</small>
            <p style={{ overflowWrap: 'anywhere' }}>{row.config.buckets.join(' · ')}</p>
            <div className="line wrap">
              {row.enabled && <Button type="primary" onClick={() => navigate('/explorer?storageId=' + row.storageId)}>{tr('浏览', 'Browse')}</Button>}
              <Button onClick={() => open(row)}>{tr('配置与测试', 'Edit & test')}</Button>
              {!row.primary && row.enabled && <Button onClick={() => change(row, 'default')}>{tr('设为默认', 'Make default')}</Button>}
              {!row.primary && <Button type="text" onClick={() => row.enabled ? confirm(row, 'disable') : change(row, 'enable')}>
                {row.enabled ? tr('禁用', 'Disable') : tr('启用', 'Enable')}</Button>}
              {!row.enabled && row.storageId !== 'LOCAL' && <Button danger type="text" onClick={() => confirm(row, 'delete')}>{tr('删除', 'Delete')}</Button>}
            </div>
          </section>
        ))}
      </div>
      <Drawer open={!!editor} forceRender onClose={() => edit(undefined)} width={490}
        title={locked ? tr('存储配置', 'Edit storage') : tr('新增存储', 'Add storage')}
        footer={<div className="line"><Button loading={busy} onClick={() => submit(true)}>{tr('测试连接', 'Test connection')}</Button>
          <Button loading={busy} type="primary" onClick={() => submit(false)}>{tr('验证并保存', 'Verify & save')}</Button></div>}>
        <Form form={form} layout="vertical" preserve={false}>
          <Form.Item name="type" label={tr('存储类型', 'Protocol')} rules={required}>
            <Select disabled={locked} options={['S3','SFTP','WEBDAV','LOCAL'].map(value => ({ value }))} />
          </Form.Item>
          <Form.Item name="name" label={tr('实例名称', 'Name')} rules={required}><Input maxLength={128}/></Form.Item>
          <Form.Item name="storageId" label={tr('实例编码', 'Storage ID')}
            rules={[{ required:true, pattern: /^[A-Za-z0-9][A-Za-z0-9_-]{0,63}$/ }]}>
            <Input disabled={locked} placeholder="home-nas" />
          </Form.Item>
          <Form.Item name="buckets" label={tr('存储桶（首项为默认）', 'Buckets (first is default)')} rules={required}>
            <Select disabled={locked} mode="tags" tokenSeparators={[',']} />
          </Form.Item>
          {(protocol === 'S3' || protocol === 'WEBDAV') && <Form.Item name="endpoint" label={protocol === 'WEBDAV' ? tr('WebDAV 根目录 URL', 'WebDAV root URL') : 'Endpoint'} rules={required}>
            <Input disabled={locked} placeholder={protocol === 'WEBDAV' ? 'https://nas.example.com/dav/' : 'https://s3.example.com'} />
          </Form.Item>}
          {protocol === 'S3' && <>
            <Form.Item name="region" label="Region"><Input disabled={locked} placeholder="us-east-1" /></Form.Item>
            {secret('accessKey', 'Access Key')}{secret('secretKey','Secret Key')}{secret('sessionToken','Session Token',true)}
            <Form.Item name="pathStyle" valuePropName="checked"><Checkbox disabled={locked}>Path Style</Checkbox></Form.Item>
            <Form.Item name="useProxy" valuePropName="checked"><Checkbox>{tr('使用系统代理', 'Use system proxy')}</Checkbox></Form.Item>
          </>}
          {protocol === 'SFTP' && <>
            <Form.Item name="host" label={tr('主机', 'Host')} rules={required}><Input disabled={locked}/></Form.Item>
            <Form.Item name="port" label={tr('端口', 'Port')}><InputNumber min={1} max={65535} disabled={locked} placeholder="22"/></Form.Item>
            <Form.Item name="fingerprint" label={tr('主机指纹', 'Host fingerprint')} rules={required}><Input disabled={locked} placeholder="SHA256:..."/></Form.Item>
            <Form.Item name="root" label={tr('根目录', 'Root folder')} rules={required}><Input disabled={locked}/></Form.Item>
          </>}
          {(protocol === 'SFTP' || protocol === 'WEBDAV') && <>
            <Form.Item name="username" label={tr('用户名', 'Username')} rules={required}><Input disabled={locked}/></Form.Item>
            {secret('password',tr('密码','Password'))}
          </>}
          {locked && <Alert type="info" message={tr('存储位置已锁定。更换地址或目录请新增实例。','Create another instance to change the storage location.')} />}
        </Form>
      </Drawer>
      <section className="surface section">
        <h3>Buckets</h3>
        {config.buckets.map((name) => {
          const g = data?.groups.filter((r) => r.bucket_name === name) || []
          return (
            <div key={name} className="line bucket wrap">
              <Box size={18} />
              <b>{name}</b>
              {config.defaultBucket === name && <Tag>{tr('默认', 'Default')}</Tag>}
              <small className="grow">
                {apps
                  .filter((a) => a.locations.some(l => l.bucket === name))
                  .map((a) => a.appName)
                  .join(' · ')}
              </small>
              <span>
                {g.reduce((n, x) => n + Number(x.files), 0)} {tr('个文件', 'files')}
              </span>
              <b>{bytes(g.reduce((n, x) => n + Number(x.bytes), 0))}</b>
            </div>
          )
        })}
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
