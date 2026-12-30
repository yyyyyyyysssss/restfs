import { App, Typography } from 'antd'
import { createElement } from 'react'
import { QueryClient, useQuery } from '@tanstack/react-query'
import type { Capabilities, Visibility } from '@ys0921/restfs-sdk'

import { create } from 'zustand'

type StorageId = string

export const cache = new QueryClient({
  defaultOptions: { queries: { retry: false, staleTime: 15000, refetchOnWindowFocus: false } },
})
export const prefs = create<{ en: boolean; dark: boolean; app: string }>(() => ({
  en: localStorage.lang === 'en',
  dark: localStorage.theme === 'dark',
  app: localStorage.workspace ?? 'auto',
}))
export const tr = (zh: string, en: string) => (prefs.getState().en ? en : zh)
export type Session = { operator: string; csrf: string; expiresAt: number }
prefs.subscribe(({ app }) => { localStorage.workspace = app })
export type Placement = { space: string; storageId: StorageId; bucket: string }
export type Application = {
  appId: string
  appName: string
  permissions: string[]
  locations: Placement[]
  defaultVisibility: Visibility
  maxSize: number
  webdavMode: 'OFF' | 'READ_ONLY' | 'READ_WRITE'
  webdavAuth: 'INDEPENDENT' | 'APP_SECRET'
  webdavPasswordSet: boolean
  status: string
}
export type Instance = {
  storageId: string
  type: string
  name: string
  version: number
  enabled: boolean
  primary: boolean
  config: { buckets: string[]; endpoint?: string; host?: string; share?: string; root?: string; folders?: Record<string, string>; [key: string]: unknown }
}

export function mappedFolder(config: Instance['config'], bucket: string) {
  const name = config.folders?.[bucket]
  return typeof name === 'string' ? name : bucket
}

export function spaceName(instance: Instance | undefined, bucket: string) {
  if (!instance) return bucket
  return mappedFolder(instance.config, bucket) || tr('根目录', 'Root')
}

export function useSpaces() {
  const {data: instances} = useApi<Instance[]>('storages')
  return (id: string, bucket: string) => {
    const instance = instances?.find(row => row.storageId === id)
    if (!instance) return id + ' / ' + bucket
    return instance.name + ' / ' + spaceName(instance, bucket)
  }
}

export type Config = {
  instanceBuckets: Record<string, string[]>
  storageIds: StorageId[]
  buckets: string[]
  defaultStorageId: StorageId
  defaultBucket: string
  limits: Capabilities
}
export type Item = {
  id: string
  filename: string
  content_type: string
  size: number
  app_id: string
  external_path?: string
  space_code?: string
  storage_id: StorageId
  bucket: string
  visibility: Visibility
  created_at: string
  checksum: string
  etag: string
  thumbnail?: string
  subject: string
  status: string
  uploaded_parts: number
  total_parts: number
  uploaded_bytes: number
  expires_at: string
}
export type Page = { items: Item[]; next: number | null }
export type Group = {
  app_id: string
  storage_id: string
  bucket_name: string
  bytes: number
  files: number
  today: number
}
export type Overview = {
  groups: Group[]
  daily: { dt: string; bytes: number; files: number }[]
  kinds: { kind: string; files: number; bytes: number }[]
  refreshed: string
}
export const who = ['session']

class ApiError extends Error {
  constructor(message: string, readonly requestId: string | null) {
    super(message)
  }
}

export function errorDetail(error: unknown) {
  if (!(error instanceof ApiError) || !error.requestId) return error instanceof Error ? error.message : String(error)
  const { requestId } = error
  return createElement('span', null, error.message, ' ',
    createElement(Typography.Text, {
      type: 'secondary',
      title: requestId,
      copyable: { text: requestId, tooltips: [tr('复制请求 ID', 'Copy request ID'), tr('已复制', 'Copied')] },
    }, tr('请求 ID ', 'Request ID ') + requestId.slice(0, 8) + '…'))
}

export async function api<T = void>(
  path: string,
  body?: unknown,
  method = body === undefined ? 'GET' : 'POST',
): Promise<T> {
  const session = cache.getQueryData<Session>(who)
  const res = await fetch('/api/v1/admin/' + path, {
    method,
    credentials: 'same-origin',
    cache: 'no-store',
    headers: {
      ...(body === undefined ? {} : { 'Content-Type': body instanceof Blob ? 'application/octet-stream' : 'application/json' }),
      ...(method !== 'GET' && session ? { 'X-RestFS-CSRF': session.csrf } : {}),
    },
    body: body instanceof Blob ? body : JSON.stringify(body),
  })
  const requestId = res.headers.get('X-Request-Id')
  const text = await res.text()
  let data
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    throw new ApiError(tr('服务响应异常', 'Invalid server response'), requestId)
  }
  if (!res.ok) {
    if (res.status === 401 && session) window.dispatchEvent(new Event('restfs-logout'))
    throw new ApiError(
      data?.message ||
        (
          {
            401: tr('管理令牌无效或已过期', 'Invalid or expired credential'),
            403: tr('无权操作或应用已停用', 'Operation denied or application disabled'),
            429: tr('请稍后再试', 'Try again later'),
          } as Record<number, string>
        )[res.status] ||
        data?.code ||
        res.statusText || tr('请求失败', 'Request failed'),
      requestId,
    )
  }
  return data
}
export function useApi<T>(path: string, interval?: number) {
  return useQuery({
    queryKey: [path.split('?')[0], path],
    queryFn: () => api<T>(path),
    refetchInterval: interval,
  })
}
export const invalidate = (...keys: string[]) =>
  keys.forEach((k) => void cache.invalidateQueries({ queryKey: [k] }))
const deleting = new Set<string>()
export function useDeletion() {
  const { message } = App.useApp()
  return (keys: string[], run: () => Promise<void>, refresh: string[]) => {
    if (keys.some(key => deleting.has(key))) {
      message.info(tr('文件正在删除中', 'Deletion already in progress'))
      return
    }
    keys.forEach(key => deleting.add(key))
    const close = message.loading(tr('正在删除文件…', 'Deleting files…'), 0)
    void run().catch((e: Error) => { message.error(errorDetail(e)) }).finally(() => {
      close()
      keys.forEach(key => deleting.delete(key))
      invalidate('files', 'overview', 'uploads', ...new Set(refresh))
    })
  }
}
export function bytes(n: number) {
  const u = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  let i = 0
  while (n >= 1024 && i < 5) {
    n /= 1024
    i++
  }
  return Number(n.toFixed(i ? 1 : 0)) + ' ' + u[i]
}
export const appLabel = ({ appName }: Application) =>
  appName === '个人空间' ? tr('个人空间', 'Personal Space') : appName
export function appName(list: Application[], id: string) {
  const app = list.find(a => a.appId === id)
  return app ? appLabel(app) : id
}
export const sign = (id: string, opts: object = {}) =>
  api<{ url: string; expiresAt: string }>('files/' + id + '/signed-urls', {
    expiresIn: 1800,
    download: false,
    ...opts,
  })
export const download = async (f: Item) => {
  const href =
    f.visibility === 'PUBLIC'
      ? '/api/v1/files/' + f.id + '/content?download=true'
      : (await sign(f.id, { download: true })).url
  const a = document.createElement('a')
  a.href = href
  a.download = f.filename
  a.click()
}
export const kindNames = () => ({
  image: tr('图片', 'Images'),
  video: tr('视频', 'Video'),
  audio: tr('音频', 'Audio'),
  document: tr('文档', 'Documents'),
  other: tr('其他', 'Other'),
})
