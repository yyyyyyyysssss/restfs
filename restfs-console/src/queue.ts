import {
  RestFsClient, UploadMeter, uploadPlan, transferTimeout, type UploadHint,
  fullHash,
  type UploadTask,
  type UploadCheckpoint,
  type UploadProgress,
  type Session as UploadSession,
  type Visibility,
} from '@ys0921/restfs-sdk'
import { create } from 'zustand'
import { api, cache, who, type Session, invalidate, tr } from './api'

export type Conflict = 'skip' | 'rename' | 'ask' | 'replace'
export type Direct = { mode: 'DIRECT'; storageId: string; bucket: string; path: string; parents?: boolean; conflict: Conflict }
export type Target = Direct | {
  mode: 'MANAGED'
  label?: string
  appId: string
  space: string
  visibility: Visibility
  deduplicate: boolean
}
export type Job = {
  key: string
  name: string
  target: Target
  file?: File
  checksum?: string
  request?: XMLHttpRequest
  task?: UploadTask
  cp?: UploadCheckpoint
  phase: string
  progress?: UploadProgress
  error?: string
  fileId?: string
}
export const queue = create<{ jobs: Job[]; open: boolean }>(() => ({ jobs: [], open: false }))
export const showQueue = (open = true) => queue.setState({ open })
const clients = new Map<string, RestFsClient>()
function client(appId: string) {
  if (!clients.has(appId))
    clients.set(
      appId,
      new RestFsClient({
        endpoint: location.origin,
        globalParallelism: 4,
        checkpointNamespace: 'console:admin:' + appId,
        tokenProvider: (request) => api('apps/' + appId + '/upload-grants', request),
        findDuplicate: (request) => api('files/check', { ...request, appId }),
      }),
    )
  return clients.get(appId)!
}
let active = 0
function refreshUploads() {
  invalidate('files', 'uploads', 'overview')
  void cache.invalidateQueries({ predicate: ({queryKey}) =>
    typeof queryKey[0] === 'string' && queryKey[0].endsWith('/objects') })
}
let refreshTimer: number
let sequence = 0
const running = new Set<string>()
const patch = (key: string, props: Partial<Job>) =>
  queue.setState((s) => ({ jobs: s.jobs.map((j) => (j.key === key ? { ...j, ...props } : j)) }))
const find = (key: string) => queue.getState().jobs.find((j) => j.key === key)
function schedule() {
  for (const j of queue.getState().jobs) {
    if (active >= 3) break
    if (j.phase === 'WAITING' && j.file && !running.has(j.key)) void transfer(j)
  }
}
async function direct(j: Job, dest: Direct) {
  const file = j.file!
  const base = 'storages/' + dest.storageId + '/objects'
  const hint = await cache.fetchQuery({
    queryKey:['upload-hint',dest.storageId], staleTime: 3000,
    queryFn: () => api<UploadHint>('resources/upload-hint?storageId=' + encodeURIComponent(dest.storageId)),
  })
  const {rate,partSize:blockSize} = uploadPlan(hint,file.size)
  const multipart = file.size > blockSize
  const checksum = multipart ? j.checksum || await fullHash(file) : undefined
  const params = new URLSearchParams({ bucket:dest.bucket, path:dest.path, name:j.name })
  if (dest.parents) params.set('parents','true')
  if (dest.conflict === 'replace') params.set('replace','true')
  if (checksum) {
    params.set('total',String(file.size))
    params.set('checksum',checksum)
    patch(j.key,{checksum})
  }
  let offset = 0
  let suffix = 1
  const totalParts = Math.ceil(file.size/blockSize) || 1
  const render = () => patch(j.key, {progress:meter.sample('UPLOADING',file.size,offset,Math.floor(offset/blockSize),totalParts)})
  const meter = new UploadMeter(rate, render)
  while (find(j.key) && !['CANCELED','PAUSED'].includes(find(j.key)!.phase)) {
    const body = multipart ? file.slice(offset,offset + blockSize) : file
    if (multipart) params.set('offset',String(offset))
    const req = new XMLHttpRequest()
    await new Promise<void>((resolve, reject) => {
      req.open('PUT', '/api/v1/admin/' + base + '?' + params)
      req.setRequestHeader('Content-Type','application/octet-stream')
      req.setRequestHeader('X-RestFS-CSRF', cache.getQueryData<Session>(who)?.csrf || '')
      req.responseType = 'json'
      meter.sent(1,0,offset)
      render()
      req.upload.onprogress = e => {
        meter.sent(1,Math.min(e.loaded,body.size),offset)
        render()
      }
      req.timeout = transferTimeout(body.size,rate) || 2 * 60 * 60 * 1000
      req.ontimeout = () => reject(Error(tr('上传超时','Upload timed out')))
      req.onerror = () => reject(Error(tr('连接失败','Network error')))
      req.onabort = req.onload = () => resolve()
      patch(j.key, { request:req, phase:'UPLOADING' })
      req.send(body)
    }).finally(() => {
      const next = req.status === 202 ? Number(req.getResponseHeader('Upload-Offset')) : file.size
      if ((req.status === 201 || req.status === 202) && next > offset && next <= file.size)
        meter.acknowledge(1,next)
      else meter.stop()
    })
    if (req.status === 0) return
    if (req.status === 401) window.dispatchEvent(new Event('restfs-logout'))
    if (req.status === 409 && req.response?.message === 'File already exists') {
      if (dest.conflict === 'rename' && suffix <= 100) {
        const dot = file.name.lastIndexOf('.')
        const split = dot > 0 ? dot : file.name.length
        const name = file.name.slice(0,split) + ' (' + suffix++ + ')' + file.name.slice(split)
        params.set('name',name)
        patch(j.key,{name})
        offset = 0
        continue
      }
      if (dest.conflict === 'ask' && !params.has('replace') &&
          window.confirm(tr('覆盖同名文件？取消将跳过。','Overwrite existing file? Cancel to skip.') + '\n' + dest.path + '/' + j.name)) {
        params.set('replace','true')
        continue
      }
      patch(j.key, { phase:'SKIPPED', file:undefined, request:undefined, progress:undefined })
      return
    }
    if (req.status === 202 && multipart) {
      const next = Number(req.getResponseHeader('Upload-Offset'))
      if (!Number.isSafeInteger(next) || next < 0 || next === offset || next >= file.size)
        throw Error(tr('分片位置异常','Invalid upload offset'))
      offset = next
      continue
    }
    if (req.status !== 201) throw Error(req.response?.message || 'HTTP ' + req.status)
    patch(j.key, { phase:'COMPLETED', file:undefined, request:undefined,
      progress:meter.sample('COMPLETED',file.size,file.size,totalParts,totalParts) })
    invalidate(base)
    return
  }
}

async function transfer(j: Job) {
  let task: UploadTask | undefined
  active++
  running.add(j.key)
  patch(j.key, { phase: 'PREPARING', error: undefined })
  try {
    if (j.target.mode === 'DIRECT') return await direct(j, j.target)
    const sdk = client(j.target.appId)
    const options = {
      space:j.target.space,
      visibility:j.target.visibility, deduplicate:j.target.deduplicate,
      onProgress: (progress: UploadProgress) => {
        if (progress.phase === 'CANCELED' || find(j.key)?.task !== task) return
        patch(j.key, { progress, phase: progress.phase })
      },
    }
    task = j.cp
      ? await sdk.startResumeUpload(j.cp.uploadId, j.file!, options)
      : sdk.startUpload(j.file!, options)
    if (!find(j.key) || ['CANCELED', 'CANCELING'].includes(find(j.key)!.phase)) {
      await task.cancel()
      return
    }
    patch(j.key, { task })
    const file = await task.result
    if (find(j.key)?.task !== task) return
    patch(j.key, { phase: 'COMPLETED', fileId: file.id, file: undefined, task: undefined, cp: undefined })
    clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(refreshUploads, 400)
  } catch (e) {
    if (find(j.key)?.task !== task) return
    const cp = j.target.mode === 'DIRECT' ? undefined : (await client(j.target.appId).listPendingUploads()).find((x) => x.uploadId === task?.uploadId)
    if (find(j.key)?.task === task && find(j.key)?.phase !== 'CANCELED')
      patch(j.key, { phase: 'FAILED', request:undefined, task: undefined, cp: cp || j.cp, error: (e as Error).message })
  } finally {
    active--
    running.delete(j.key)
    schedule()
  }
}
export function add(files: File[], target: Target, folders?: Map<File,string>) {
  queue.setState((s) => ({
    open: true,
    jobs: [
      ...s.jobs,
      ...files.map(file => {
        const sub = folders?.get(file)
        const snapshot = target.mode === 'DIRECT' && sub ? {...target, parents:true,
          path:[target.path,sub].filter(Boolean).join('/')} : target
        return { key: String(++sequence), file, target:snapshot, name:file.name, phase:'WAITING' }
      }),
    ],
  }))
  schedule()
}
async function syncUpload(key: string, sdk: RestFsClient, uploadId: string,
                          deadline = Date.now() + (sdk.options.mergeTimeoutMs ?? 600000)) {
  const session = await api<UploadSession>('uploads/' + uploadId)
  if (!find(key)) return true
  const { status, uploadedParts, totalParts } = session
  if (['COMPLETED', 'ABORTING', 'ABORTED', 'EXPIRING', 'EXPIRED'].includes(status)) {
    await sdk.checkpoints.remove(uploadId)
    patch(key, { phase: status === 'COMPLETED' ? 'COMPLETED' : 'CANCELED',
      fileId: session.file?.id, cp: undefined, task: undefined, file: undefined, progress: undefined, error: undefined })
    if (status === 'COMPLETED') refreshUploads()
    return true
  }
  if (['MERGING', 'RECOVERING'].includes(status) ||
      (status === 'UPLOADING' && uploadedParts.length === totalParts)) {
    if (Date.now() >= deadline) throw Error(tr('合并超时，请刷新查看进度', 'Merge timed out. Refresh to check progress.'))
    patch(key, { phase: 'MERGING', task: undefined, error: undefined })
    window.setTimeout(() => {
      if (find(key)?.phase === 'MERGING') void checkPending(key, sdk, uploadId, deadline)
    }, 2000)
    return true
  }
  return false
}

async function checkPending(key: string, sdk: RestFsClient, uploadId: string, deadline?: number) {
  try {
    if (!await syncUpload(key, sdk, uploadId, deadline)) patch(key, { phase: 'RESTORE' })
  } catch (e) {
    patch(key, { phase: 'FAILED', error: (e as Error).message })
  }
}

export async function restore(appId: string) {
  const sdk = client(appId)
  const pending = await sdk.listPendingUploads()
  const { jobs } = queue.getState()
  const added = pending
    .filter(cp => !jobs.some(j => j.cp?.uploadId === cp.uploadId || j.task?.uploadId === cp.uploadId))
    .map(cp => ({
      key: String(++sequence),
      cp,
      phase: 'CHECKING',
      name: cp.filename,
      target: {
        mode: 'MANAGED' as const,
        appId,
        space: cp.space ?? 'default',
        visibility: cp.visibility ?? 'PRIVATE' as const,
        deduplicate: false,
      },
    }))
  if (!added.length) return
  queue.setState({ jobs: [...jobs, ...added] })
  await Promise.all(added.map(j => checkPending(j.key, sdk, j.cp.uploadId)))
}
export async function control(j: Job, action: string, file?: File) {
  if (action === 'pause') {
    if (j.request && j.checksum) {
      patch(j.key, {phase:'PAUSED',request:undefined})
      j.request.abort()
    } else if (j.task) j.task.pause()
    else if (j.phase === 'WAITING') patch(j.key, { phase: 'PAUSED' })
  } else if (action === 'cancel') {
    if (j.request) j.request.abort()
    else if (j.target.mode === 'MANAGED') {
      const sdk = client(j.target.appId)
      const id = j.task?.uploadId ?? j.cp?.uploadId
      patch(j.key, { phase: 'CANCELING', task: undefined })
      try {
        if (j.task) await j.task.cancel()
        else if (id) {
          await api('uploads/' + id, undefined, 'DELETE')
          await sdk.checkpoints.remove(id)
        }
      } catch (e) {
        // The last part can finish while cancellation is in flight.
        if (id && await syncUpload(j.key, sdk, id).catch(() => false)) return
        const cp = id ? (await sdk.listPendingUploads()).find(x => x.uploadId === id) : j.cp
        patch(j.key, { phase: 'FAILED', cp, error: (e as Error).message })
        throw e
      }
    }
    patch(j.key, { phase: 'CANCELED', request:undefined, file: undefined, task: undefined, cp: undefined })
  } else if (j.task) {
    j.task.resume()
    patch(j.key, { phase: 'UPLOADING' })
  } else {
    patch(j.key, { file: file || j.file, phase: 'WAITING' })
    schedule()
  }
}
export function clearQueue() {
  queue.getState().jobs.forEach(j => j.request?.abort())
  queue.setState({ jobs: [], open: false })
  clients.clear()
}
export const phases = (): Record<string, string> => ({
  SKIPPED: tr('同名已跳过', 'Skipped duplicate'),
  WAITING: tr('等待中', 'Waiting'),
  PREPARING: tr('准备中', 'Preparing'),
  UPLOADING: tr('上传中', 'Uploading'),
  MERGING: tr('合并中', 'Merging'),
  COMPLETED: tr('已完成', 'Completed'),
  FAILED: tr('失败', 'Failed'),
  CANCELED: tr('已取消', 'Canceled'),
  CANCELING: tr('取消中', 'Canceling'),
  PAUSED: tr('已暂停', 'Paused'),
  RESTORE: tr('重新选择原文件', 'Reselect original file'),
  CHECKING: tr('检查上传进度', 'Checking upload status'),
})
