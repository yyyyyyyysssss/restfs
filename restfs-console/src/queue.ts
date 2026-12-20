import {
  RestFsClient,
  fullHash,
  type UploadTask,
  type UploadCheckpoint,
  type UploadProgress,
  type StorageId,
  type Visibility,
} from '@restfs/sdk'
import { create } from 'zustand'
import { api, cache, who, type Session, invalidate, tr } from './api'

export type Conflict = 'skip' | 'rename' | 'ask' | 'replace'
export type Direct = { mode: 'DIRECT'; storageId: string; bucket: string; path: string; parents?: boolean; conflict: Conflict }
export type Target = Direct | {
  mode: 'MANAGED'
  label?: string
  appId: string
  bucket: string
  storageId: StorageId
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
const blockSize = 8 * 1024 * 1024

async function direct(j: Job, dest: Direct) {
  const file = j.file!
  const base = 'storages/' + dest.storageId + '/objects'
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
  while (find(j.key) && !['CANCELED','PAUSED'].includes(find(j.key)!.phase)) {
    const body = multipart ? file.slice(offset,offset + blockSize) : file
    if (multipart) params.set('offset',String(offset))
    const start = performance.now()
    const req = new XMLHttpRequest()
    await new Promise<void>((resolve, reject) => {
      req.open('PUT', '/api/v1/admin/' + base + '?' + params)
      req.setRequestHeader('Content-Type','application/octet-stream')
      req.setRequestHeader('X-RestFS-CSRF', cache.getQueryData<Session>(who)?.csrf || '')
      req.responseType = 'json'
      req.upload.onprogress = e => {
        const speed = e.loaded * 1000 / Math.max(1, performance.now() - start)
        const sent = offset + e.loaded
        patch(j.key, { progress: { phase:'UPLOADING', totalBytes:file.size, uploadedBytes:sent,
          confirmedBytes:offset, completedParts:Math.floor(offset/blockSize), totalParts:Math.ceil(file.size/blockSize),
          percent:Math.min(99,sent * 100 / (file.size || 1)), speed,
          remainingSeconds:speed ? (file.size-sent)/speed : undefined } })
      }
      req.onerror = () => reject(Error(tr('连接失败','Network error')))
      req.onabort = req.onload = () => resolve()
      patch(j.key, { request:req, phase:'UPLOADING' })
      req.send(body)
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
    patch(j.key, { phase:'COMPLETED', file:undefined, request:undefined })
    invalidate(base)
    return
  }
}

async function transfer(j: Job) {
  active++
  running.add(j.key)
  patch(j.key, { phase: 'PREPARING', error: undefined })
  try {
    if (j.target.mode === 'DIRECT') return await direct(j, j.target)
    const sdk = client(j.target.appId)
    const options = {
      storageId:j.target.storageId, bucket:j.target.bucket,
      visibility:j.target.visibility, deduplicate:j.target.deduplicate,
      onProgress: (progress: UploadProgress) => patch(j.key, { progress, phase: progress.phase }),
    }
    const task = j.cp
      ? await sdk.startResumeUpload(j.cp.uploadId, j.file!, options)
      : sdk.startUpload(j.file!, options)
    if (!find(j.key) || find(j.key)?.phase === 'CANCELED') {
      await task.cancel()
      return
    }
    patch(j.key, { task })
    const file = await task.result
    patch(j.key, { phase: 'COMPLETED', fileId: file.id, file: undefined, task: undefined, cp: undefined })
    clearTimeout(refreshTimer)
    refreshTimer = window.setTimeout(() => invalidate('files', 'uploads', 'overview'), 400)
  } catch (e) {
    const task = find(j.key)?.task
    const cp = j.target.mode === 'DIRECT' ? undefined : (await client(j.target.appId).listPendingUploads()).find((x) => x.uploadId === task?.uploadId)
    if (find(j.key)?.phase !== 'CANCELED')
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
export async function restore(appId: string) {
  const pending = await client(appId).listPendingUploads()
  queue.setState((s) => ({
    jobs: [
      ...s.jobs,
      ...pending
        .filter(
          (cp) => !s.jobs.some((j) => j.cp?.uploadId === cp.uploadId || j.task?.uploadId === cp.uploadId),
        )
        .map((cp) => ({
          key: String(++sequence),
          cp,
          phase: 'RESTORE',
          name: cp.filename,
          target: {
            mode: 'MANAGED' as const,
            appId,
            bucket: cp.bucket,
            storageId: cp.storageId,
            visibility: cp.visibility || ('PRIVATE' as Visibility),
            deduplicate: false,
          },
        })),
    ],
  }))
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
    else if (j.task) await j.task.cancel()
    else if (j.cp && j.target.mode === 'MANAGED') {
      await api('uploads/' + j.cp.uploadId, undefined, 'DELETE')
      await client(j.target.appId).checkpoints.remove(j.cp.uploadId)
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
  PAUSED: tr('已暂停', 'Paused'),
  RESTORE: tr('重新选择原文件', 'Reselect original file'),
})
