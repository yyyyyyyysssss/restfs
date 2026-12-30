export class RestFsError extends Error {
  constructor(public readonly code: string, public readonly status = 0,
              public readonly uploadId?: string, message = code, public readonly retryAfter = 0) {
    super(message);
  }
}

export function id(value: string) {
  if (!/^[A-Za-z0-9_-]{22}$/.test(value)) throw new RestFsError('INVALID_ID');
  return value;
}

export function sleep(ms: number, signal?: AbortSignal) {
  return new Promise<void>((resolve, reject) => {
    signal?.throwIfAborted();
    const timer = setTimeout(() => { signal?.removeEventListener('abort', abort); resolve(); }, ms);
    function abort() { clearTimeout(timer); reject(signal?.reason); }
    signal?.addEventListener('abort', abort, {once:true});
  });
}

export class Pool {
  private queue: (() => void)[] = [];
  constructor(private slots: number) {}
  async use<T>(fn: () => Promise<T>) {
    if (this.slots > 0) this.slots--;
    else await new Promise<void>(resolve => this.queue.push(resolve));
    try { return await fn(); }
    finally {
      const next = this.queue.shift();
      if (next) next(); else this.slots++;
    }
  }
}

type Transfer = {
  body?: unknown;
  headers?: Record<string,string>;
  signal?: AbortSignal;
  progress?: (bytes: number) => void;
  timeoutMs?: number;
  fileBytes?: number;
  raw?: boolean;
};

function upload(url: string, method: string, headers: Record<string,string>, transfer: Transfer,
                timeout: number): Promise<Response> {
  return new Promise((resolve, reject) => {
    const xhr = new XMLHttpRequest();
    const abort = () => xhr.abort();
    transfer.signal?.throwIfAborted();
    xhr.upload.onprogress = e => {
      const size = transfer.fileBytes ?? e.loaded;
      transfer.progress?.(e.lengthComputable && e.total > 0
        ? Math.floor(size * (e.loaded/e.total)) : Math.min(size,e.loaded));
    };
    xhr.open(method, url);
    xhr.timeout = timeout;
    for (const [key,value] of Object.entries(headers)) xhr.setRequestHeader(key, value);
    xhr.onload = () => {
      if (!xhr.status) { reject(new RestFsError('NETWORK')); return; }
      const after = xhr.getResponseHeader('Retry-After');
      resolve(new Response(xhr.status === 204 ? null : xhr.responseText, {status: xhr.status, headers: after ? {'Retry-After':after} : {}}));
    };
    xhr.onerror = xhr.ontimeout = () => reject(new RestFsError('NETWORK'));
    xhr.onabort = () => reject(new RestFsError('CANCELED'));
    xhr.onloadend = () => {
      transfer.signal?.removeEventListener('abort', abort);
    };
    transfer.signal?.addEventListener('abort', abort, {once:true});
    try { xhr.send(transfer.body as FormData); }
    catch (e) { transfer.signal?.removeEventListener('abort',abort); throw e; }
  });
}

// Browsers hide a manual 302 (opaqueredirect). Ask RestFS for a readable
// 204 + Location instead. Node can also consume a legacy server's 302.
async function download(url: string, headers: Record<string,string>, signal?: AbortSignal) {
  const source = new URL(url);
  source.searchParams.set('redirect', 'manual');
  const options = {signal, credentials:'omit', referrerPolicy:'no-referrer'} as const;
  const first = await fetch(source.href, {...options, method:'GET', headers, redirect:'manual'});
  if (first.type === 'opaqueredirect') throw new RestFsError('UNREADABLE_REDIRECT');
  if (first.status !== 302 && first.status !== 204) return first;
  const location = first.headers.get('Location');
  await first.body?.cancel();
  if (!location) throw new RestFsError('INVALID_REDIRECT');
  let target: URL;
  try { target = new URL(location); }
  catch { throw new RestFsError('INVALID_REDIRECT'); }
  if (target.username || target.password ||
      !(target.protocol === 'https:' || (source.protocol === 'http:' && target.protocol === 'http:')))
    throw new RestFsError('INVALID_REDIRECT');
  const range = new Headers(headers).get('Range');
  return fetch(target.href, {...options, method:'GET', redirect:'error',
    headers:range ? {Range:range} : {}});
}

function withTimeout(ms: number, signal?: AbortSignal): { signal: AbortSignal; cleanup(): void } {
  if (typeof AbortSignal.any === 'function' && typeof AbortSignal.timeout === 'function') {
    const timeout = AbortSignal.timeout(ms);
    return { signal: signal ? AbortSignal.any([signal, timeout]) : timeout, cleanup() {} };
  }
  const controller = new AbortController();
  if (signal?.aborted) {
    controller.abort(signal.reason);
    return { signal: controller.signal, cleanup() {} };
  }
  const onAbort = () => controller.abort(signal!.reason);
  signal?.addEventListener('abort', onAbort, { once: true });
  const timer = setTimeout(() => {
    const err = typeof DOMException !== 'undefined'
      ? new DOMException('The operation was aborted due to timeout', 'TimeoutError')
      : Object.assign(new Error('The operation was aborted due to timeout'), { name: 'TimeoutError' });
    controller.abort(err);
  }, ms);
  return {
    signal: controller.signal,
    cleanup() {
      clearTimeout(timer);
      signal?.removeEventListener('abort', onAbort);
    },
  };
}

export class Http {
  constructor(private base: string, private retries: number, private timeout: number) {}
  async request<T>(method: string, path: string, token: (stale?:string) => Promise<string>,
                   tx: Transfer = {}): Promise<T> {
    const url = this.base + '/api/v1' + path;
    let refreshed = false;
    for (let attempt = 0; ; attempt++) {
      tx.signal?.throwIfAborted();
      const auth = await token();
      const headers: Record<string,string> = {...tx.headers, Authorization:'Bearer ' + auth};
      const form = tx.body instanceof FormData;
      if (tx.body && !form) headers['Content-Type'] = 'application/json';
      try {
        let res: Response;
        const deadline = Math.max(this.timeout,tx.timeoutMs ?? 0);
        if (form) tx.progress?.(0);
        if (form && typeof XMLHttpRequest !== 'undefined') {
          res = await upload(url, method, headers, tx, deadline);
        } else {
          const timed = tx.raw ? undefined : withTimeout(deadline, tx.signal);
          const signal = tx.raw ? tx.signal : timed!.signal;
          try {
            if (tx.raw && method === 'GET') res = await download(url, headers, signal);
            else res = await fetch(url, {method, headers, signal, redirect:'error',
              credentials:'omit', referrerPolicy:'no-referrer',
              body: form ? tx.body as FormData : tx.body ? JSON.stringify(tx.body) : undefined});
          } finally {
            timed?.cleanup();
          }
        }
        if (res.ok) {
          if (tx.raw) return res as T;
          return (res.status === 204 ? undefined : await res.json()) as T;
        }
        const detail = await res.json().catch(() => ({}));
        if (res.status === 401 && !refreshed) {
          refreshed = true;
          if (await token(auth) !== auth) continue;
        }
        const after = res.headers.get('Retry-After');
        const delay = after ? Number(after) * 1000 || Date.parse(after) - Date.now() : 0;
        throw new RestFsError(detail.code ?? 'HTTP_' + res.status, res.status, undefined,
          detail.message, Math.max(0, delay || 0));
      } catch (e) {
        tx.signal?.throwIfAborted();
        const busyPart = e instanceof RestFsError && e.status === 409 && method === 'PUT' &&
          (e.code === 'PART_WRITE_IN_PROGRESS' || (e.code === 'CONFLICT' && e.message === 'Part is being written'));
        const retry = e instanceof RestFsError ? busyPart || e.code === 'NETWORK' || [429,502,503,504].includes(e.status)
          : e instanceof TypeError || (e instanceof Error && e.name === 'TimeoutError');
        if (!retry || attempt >= this.retries) throw e;
        tx.progress?.(0);
        await sleep(Math.max(e instanceof RestFsError ? e.retryAfter : 0,
          (250 + Math.random()*250) * 2 ** Math.min(attempt, 6)), tx.signal);
      }
    }
  }
}
