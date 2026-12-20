import { QueryClient, useQuery } from '@tanstack/react-query'
import type { StorageId, Capabilities, Visibility } from '@restfs/sdk'
import { create } from 'zustand'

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
export type Placement = { storageId: StorageId; bucket: string; name: string }
export type Application = {
  appId: string
  appName: string
  permissions: string[]
  locations: Placement[]
  defaultVisibility: Visibility
  maxSize: number
  status: string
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
  const text = await res.text()
  let data
  try {
    data = text ? JSON.parse(text) : null
  } catch {
    throw Error(tr('服务响应异常', 'Invalid server response'))
  }
  if (!res.ok) {
    if (res.status === 401 && session) window.dispatchEvent(new Event('restfs-logout'))
    throw Error(
      data?.message ||
        (
          {
            401: tr('管理令牌无效或已过期', 'Invalid or expired credential'),
            403: tr('无权操作或应用已停用', 'Operation denied or application disabled'),
            429: tr('请稍后再试', 'Try again later'),
          } as Record<number, string>
        )[res.status] ||
        data?.code ||
        res.statusText,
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
export function bytes(n: number) {
  const u = ['B', 'KB', 'MB', 'GB', 'TB', 'PB']
  let i = 0
  while (n >= 1024 && i < 5) {
    n /= 1024
    i++
  }
  return Number(n.toFixed(i ? 1 : 0)) + ' ' + u[i]
}
export const appName = (list: Application[], id: string) => list.find((a) => a.appId === id)?.appName || id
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
