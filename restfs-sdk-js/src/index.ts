import { Http, Pool, RestFsError, id, sleep } from './http.js';
import { fingerprint, fullHash, sha } from './hash.js';
import { Checkpoints } from './checkpoint.js';
import type { Capabilities, ClientOptions, FileMetadata, Mode, Phase, Session,
  TokenRequest, UploadCheckpoint, UploadGrant, UploadOptions } from './types.js';
import { UploadMeter, uploadPlan, transferTimeout } from './progress.js';
export * from './progress.js';
export * from './types.js';
export { fullHash } from './hash.js';
export { RestFsError } from './http.js';

type Token = (stale?: string) => Promise<string>;
const key = () => crypto.randomUUID?.() ??
  Array.from(crypto.getRandomValues(new Uint8Array(16)), b => b.toString(16).padStart(2, '0')).join('');

function decode(token: string) {
  // Routing hints only. The server verifies the signature and all scopes.
  const raw = token.split('.')[1].replaceAll('-', '+').replaceAll('_', '/');
  const data = JSON.parse(new TextDecoder().decode(Uint8Array.from(atob(raw), c => c.charCodeAt(0))));
  if (data.type !== 'UPLOAD') throw new RestFsError('UPLOAD_TOKEN_REQUIRED');
  return {token, grantId:data.jti, mode:data.mode, space:data.space,
    maxSize:data.maxSize, expiresAt:new Date(data.exp*1000).toISOString(), uploadId:data.uploadId} as UploadGrant;
}

export class RestFsClient {
  readonly http: Http;
  readonly pool: Pool;
  readonly checkpoints: Checkpoints;
  readonly endpoint: string;
  constructor(readonly options: ClientOptions) {
    if ('defaultBucket' in options || 'defaultStorageId' in options) throw new RestFsError('INVALID_SPACE');
    const url = new URL(options.endpoint);
    if (!['http:', 'https:'].includes(url.protocol) || url.username || url.password || url.search || url.hash)
      throw new RestFsError('INVALID_ENDPOINT');
    for (const value of [options.parallelism, options.globalParallelism, options.partSize, options.multipartThreshold,
                         options.timeoutMs, options.mergeTimeoutMs, (options.maxRetries ?? 3) + 1]) {
      if (value !== undefined && (!Number.isSafeInteger(value) || value < 1)) throw new RestFsError('INVALID_LIMIT');
    }
    this.endpoint = url.href.replace(/\/+$/, '');
    this.http = new Http(this.endpoint, options.maxRetries ?? 3, options.timeoutMs ?? 60000);
    this.pool = new Pool(options.globalParallelism ?? 16);
    this.checkpoints = new Checkpoints(this.endpoint + ':' + (options.checkpointNamespace ?? 'default'));
  }
  app: Token = async () => {
    if (!this.options.appToken) throw new RestFsError('APP_TOKEN_REQUIRED');
    return this.options.appToken();
  };
  capabilities(token: Token = this.app, space?: string) {
    return this.http.request<Capabilities>('GET','/upload-capabilities' + (space == null ? '' : '?space=' + encodeURIComponent(space)),token);
  }
  storages() {
    return this.http.request<{defaultSpace: string | null; spaces: string[]}>('GET','/storages', this.app);
  }
  getFile(fileId: string) {
    return this.http.request<FileMetadata>('GET','/files/'+id(fileId),this.app);
  }
  delete(fileId: string) {
    return this.http.request<void>('DELETE','/files/'+id(fileId),this.app);
  }
  check(checksum: string, size: number, space = this.options.defaultSpace) {
    return this.http.request<{found:boolean;fileId:string}>('POST','/files/check',this.app,
      {body:{checksum,size,space}});
  }
  download(fileId: string, range?: string) {
    return this.http.request<Response>('GET','/files/'+id(fileId)+'/content',this.app,
      {headers:range ? {Range:range} : {}, raw:true});
  }
  startUpload(file: File, options: UploadOptions = {}) { return new UploadTask(this,file,options); }
  upload(file: File, options: UploadOptions = {}) { return this.startUpload(file,options).result; }
  listPendingUploads() { return this.checkpoints.list(); }
  async resumeUpload(uploadId: string, file: File, options: UploadOptions = {}) {
    return (await this.startResumeUpload(uploadId,file,options)).result;
  }
  async startResumeUpload(uploadId: string, file: File, options: UploadOptions = {}) {
    const cp = (await this.listPendingUploads()).find(item => item.uploadId === uploadId);
    if (!cp) throw new RestFsError('CHECKPOINT_NOT_FOUND');
    return new UploadTask(this,file,options,cp);
  }
}

export class UploadTask {
  readonly result: Promise<FileMetadata>;
  private abort = new AbortController();
  private paused?: Promise<void>;
  private wake?: () => void;
  private grant?: UploadGrant;
  private refreshing?: Promise<string>;
  private scope!: TokenRequest;
  private meter = new UploadMeter(0);
  private rate = 0;
  private parallelism = 1;
  private confirmed = 0;
  private completed = 0;
  private total = 1;
  private last = -Infinity;
  private finished = false;
  private dispatched = false;
  get canPause() { return !this.finished && !this.dispatched && !this.abort.signal.aborted; }
  private cp?: UploadCheckpoint;
  get uploadId() { return this.cp?.uploadId; }

  constructor(private client: RestFsClient, private file: File, private options: UploadOptions,
              cp?: UploadCheckpoint) {
    this.cp = cp;
    this.result = Promise.resolve().then(() => this.run());
  }
  pause() {
    if (this.canPause && !this.paused) {
      this.paused = new Promise(resolve => { this.wake = resolve; });
      this.emit('PAUSED');
    }
  }
  resume() {
    if (!this.paused) return;
    this.wake?.();
    this.paused = undefined;
    this.wake = undefined;
    this.last = -Infinity;
    if (this.canPause) this.emit('UPLOADING');
  }
  private markDispatched() {
    // The server starts merging automatically. Polling must never wait for resume.
    this.dispatched = true;
    this.resume();
    this.last = -Infinity;
    this.emit('UPLOADING');
  }
  async cancel() {
    if (this.finished) return;
    this.abort.abort(new RestFsError('CANCELED',0,this.uploadId));
    this.resume();
    // Fence server writes immediately, even if a worker is queued behind another upload.
    if (this.cp && this.scope) {
      void this.result.catch(() => {});
      await this.discard();
    }
  }
  private async discard() {
    const path = '/uploads/' + id(this.cp!.uploadId);
    for (let attempt = 0; ; attempt++) {
      try {
        await this.client.http.request('DELETE',path,this.token);
        break;
      } catch (error) {
        if (!(error instanceof RestFsError) || error.status !== 409 ||
            error.message !== 'Part write in progress' || attempt >= 4) throw error;
        await sleep(100 * 2 ** attempt);
      }
    }
    await this.client.checkpoints.remove(this.cp!.uploadId);
  }
  private async ready() {
    while (this.paused) await this.paused;
    this.abort.signal.throwIfAborted();
  }
  private emit(phase: Phase) {
    const now = performance.now();
    if (phase === 'UPLOADING' && (this.paused || now - this.last < 100)) return;
    this.last = now;
    this.options.onProgress?.(this.meter.sample(phase,this.file.size,this.confirmed,this.completed,this.total,now));
  }
  private token: Token = async stale => {
    if (this.options.token) return this.options.token;
    const provider = this.client.options.tokenProvider;
    if (!provider) return this.client.app(stale);
    if (this.grant && this.grant.token !== stale && Date.parse(this.grant.expiresAt) > Date.now()+15000)
      return this.grant.token;
    if (!this.refreshing) {
      this.refreshing = provider({...this.scope,grantId:this.cp?.grantId ?? this.grant?.grantId,
        uploadId:this.uploadId}).then(grant => {
        const previous = this.cp?.grantId ?? this.grant?.grantId;
        if (!grant.grantId || (previous && grant.grantId !== previous)
            || (previous && (grant.space ?? 'default') !== (this.scope.space ?? 'default')) || (grant.uploadId && grant.uploadId !== this.uploadId)
            || (this.cp && grant.mode !== 'MULTIPART') || (this.grant && grant.mode !== this.grant.mode))
          throw new RestFsError('GRANT_MISMATCH');
        this.grant = grant;
        return grant.token;
      }).finally(() => { this.refreshing = undefined; });
    }
    return this.refreshing;
  };
  private async run() {
    try {
      this.emit('PREPARING');
      const file = await this.transfer();
      this.confirmed = this.file.size;
      this.completed = this.total;
      if (this.cp) await this.client.checkpoints.remove(this.cp.uploadId);
      this.emit('COMPLETED');
      return file;
    } catch (e) {
      this.emit(this.abort.signal.aborted ? 'CANCELED' : 'FAILED');
      if (e instanceof RestFsError && this.uploadId && !e.uploadId)
        throw new RestFsError(e.code,e.status,this.uploadId,e.message);
      throw e;
    } finally { this.meter.stop(); this.finished = true; }
  }
  private async transfer(): Promise<FileMetadata> {
    const {file, client, options, cp} = this;
    const config = client.options;
    const signal = this.abort.signal;
    signal.throwIfAborted();
    if (cp && (cp.filename !== file.name || cp.fileSize !== file.size || cp.lastModified !== file.lastModified
          || cp.fingerprint !== await fingerprint(file))) throw new RestFsError('FILE_CHANGED');
    let mode: Mode = cp ? 'MULTIPART' : options.mode ??
      (file.size >= (config.multipartThreshold ?? 16*1024*1024) ? 'MULTIPART' : 'SIMPLE');
    const space = cp ? cp.space : options.space ?? config.defaultSpace;
    if ('bucket' in options || 'storageId' in options || (space != null && !/^[a-z][a-z0-9_-]{0,63}$/.test(space)))
      throw new RestFsError('INVALID_SPACE');
    const scope: TokenRequest = this.scope = {filename:file.name, contentType:file.type || 'application/octet-stream',
      size:file.size, mode, space, visibility:cp?.visibility ?? options.visibility};
    await this.ready();
    if (options.deduplicate && !cp) {
      if (!scope.visibility && config.appToken)
        scope.visibility = (await client.capabilities()).defaultVisibility ?? 'PRIVATE';
      scope.checksum = await fullHash(file);
      if (config.findDuplicate) {
        const found = await config.findDuplicate(scope);
        if (found && found.visibility === (scope.visibility ?? 'PRIVATE')) return found;
      } else if (config.appToken) {
        const match = await client.check(scope.checksum,file.size,scope.space);
        if (match.found) {
          const found = await client.getFile(match.fileId);
          if (found.visibility === (scope.visibility ?? 'PRIVATE')) return found;
        }
      }
    }
    if (options.token) this.grant = decode(options.token);
    await this.token();
    if (this.grant) {
      if ((cp && (this.grant.grantId !== cp.grantId || this.grant.mode !== 'MULTIPART'))
          || (this.grant.uploadId && this.grant.uploadId !== cp?.uploadId)) throw new RestFsError('GRANT_MISMATCH');
      mode = scope.mode = this.grant.mode;
      if (scope.space && (this.grant.space ?? 'default') !== scope.space) throw new RestFsError('GRANT_MISMATCH');
      scope.space = this.grant.space;
      if (file.size > this.grant.maxSize) throw new RestFsError('UPLOAD_LIMIT');
    }
    const caps = await client.capabilities(this.token, cp || this.grant ? undefined : scope.space);
    if (file.size > caps.maxFileSize) throw new RestFsError('UPLOAD_LIMIT');
    if (file.size > caps.maxSimpleUploadSize && mode === 'SIMPLE') {
      if (this.grant || options.mode) throw new RestFsError('UPLOAD_LIMIT');
      mode = 'MULTIPART';
    }
    const route = scope.space ?? caps.defaultSpace;
    const backend = caps.spaces?.find(x => x.space === route);
    const plan = uploadPlan(backend,file.size,backend?.minPartSize,caps.maxPartSize,caps.maxParts,
      config.partSize,config.parallelism);
    this.rate = plan.rate;
    this.parallelism = plan.parallelism;
    this.meter = new UploadMeter(this.rate, options.onProgress ? () => this.emit('UPLOADING') : undefined);
    const headers: Record<string,string> = {'Idempotency-Key':options.idempotencyKey ?? key()};
    const visibility = scope.visibility ?? caps.defaultVisibility ?? 'PRIVATE';
    await this.ready();
    if (mode === 'SIMPLE') {
      this.markDispatched();
      const body = new FormData();
      body.append('file',file,file.name);
      body.append('visibility',visibility);
      if (scope.space) body.append('space',scope.space);
      if (scope.checksum) headers['X-Checksum-SHA256'] = scope.checksum;
      return client.http.request('POST','/files',this.token,{body,headers,signal,
        timeoutMs:transferTimeout(file.size,this.rate),fileBytes:file.size,
        progress:n => {this.meter.sent(1,n,this.confirmed);this.emit('UPLOADING');}});
    }
    if (!file.size) throw new RestFsError('INVALID_SIZE');
    this.emit('UPLOADING');
    let session: Session;
    if (cp) session = await this.progress();
    else {
      if (!backend) throw new RestFsError('INVALID_STORAGE');
      const {partSize} = plan;
      if (partSize > caps.maxPartSize) throw new RestFsError('UPLOAD_LIMIT');
      const stamp = await fingerprint(file);
      await this.ready();
      session = await client.http.request<Session>('POST','/uploads',this.token,{headers,body:{
        filename:file.name,contentType:scope.contentType,totalSize:file.size,partSize,space:scope.space,
        visibility,checksum:scope.checksum}});
      this.cp = {visibility,space:scope.space,uploadId:session.uploadId,grantId:this.grant?.grantId,filename:file.name,fileSize:file.size,
        lastModified:file.lastModified,fingerprint:stamp,partSize:session.partSize,
        expiresAt:session.expiresAt};
      if (signal.aborted) { await this.discard(); signal.throwIfAborted(); }
      await client.checkpoints.save(this.cp);
    }
    if (session.filename !== file.name || session.totalSize !== file.size) throw new RestFsError('FILE_CHANGED');
    this.total = session.totalParts;
    this.completed = session.uploadedParts.length;
    this.confirmed = session.uploadedBytes;
    if (['PENDING','UPLOADING'].includes(session.status)) {
      await this.parts(session);
      session = await this.progress();
    }
    if (!this.dispatched) this.markDispatched();
    if (session.status !== 'COMPLETED') this.emit('MERGING');
    const deadline = Date.now() + (config.mergeTimeoutMs ?? 600000);
    for (let delay=200;;delay=delay===200 ? 500 : Math.min(3000,delay*2)) {
      signal.throwIfAborted();
      if (session.status === 'COMPLETED' && session.file) return session.file;
      if (!['PENDING','UPLOADING','MERGING','RECOVERING'].includes(session.status))
        throw new RestFsError(session.errorCode ?? session.status);
      if (Date.now() > deadline) throw new RestFsError('MERGE_TIMEOUT');
      await sleep(delay,signal);
      session = await this.progress();
    }
  }
  private progress() {
    return this.client.http.request<Session>('GET','/uploads/'+id(this.uploadId!),this.token,{signal:this.abort.signal});
  }
  private async parts(session: Session) {
    const done = new Set(session.uploadedParts);
    let remaining = this.total - done.size;
    let next = 1;
    let stopped = false;
    const worker = async () => {
      while (!stopped && next <= this.total) {
        const n = next++;
        if (done.has(n)) continue;
        const start = (n-1)*session.partSize;
        const blob = this.file.slice(start,start+session.partSize);
        await this.ready();
        const digest = await sha(blob);
        // A paused upload must not occupy a shared request slot.
        let sent = false;
        while (!sent && !stopped) {
          await this.ready();
          await this.client.pool.use(async () => {
            this.abort.signal.throwIfAborted();
            if (stopped || this.paused) return;
            const body = new FormData();
            body.append('file',blob,'part');
            if (--remaining === 0) this.markDispatched();
            await this.client.http.request('PUT','/uploads/'+id(session.uploadId)+'/parts/'+n,this.token,{
              headers:{'X-Part-SHA256':digest},body,signal:this.abort.signal,
              timeoutMs:transferTimeout(blob.size,this.rate,this.parallelism),fileBytes:blob.size,
              progress:bytes => {
                this.meter.sent(n,Math.min(blob.size,bytes),this.confirmed);
                if (bytes >= blob.size) this.last = -Infinity;
                this.emit('UPLOADING');
              }});
            this.abort.signal.throwIfAborted();
            sent = true;
            this.confirmed += blob.size;
            this.meter.acknowledge(n,this.confirmed);
            this.completed++;
            this.last = -Infinity;
            this.emit('UPLOADING');
          });
        }
      }
    };
    const count = Math.min(this.total,this.parallelism);
    const results = await Promise.allSettled(Array.from({length:count},() => worker().catch(e => {
      stopped = true; this.resume(); throw e;
    })));
    for (const result of results) if (result.status === 'rejected') throw result.reason;
  }
}
