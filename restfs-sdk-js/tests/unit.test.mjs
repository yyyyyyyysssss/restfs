import test from 'node:test';
import { createServer } from 'node:http';
import assert from 'node:assert/strict';
import { RestFsClient, UploadMeter, uploadPlan, transferTimeout, fullHash } from '../dist/index.js';
import { NodeRestFsClient } from '../dist/node.js';
import { Http } from '../dist/http.js';

const endpoint = 'https://example.invalid';

test('slow upload planning respects backend, explicit size, count and concurrency', () => {
  const MiB = 1024*1024;
  const hint = {uploadRateLimit:100*1024};
  assert.deepEqual(uploadPlan(hint,16*MiB), {rate:102400,partSize:512*1024,parallelism:1});
  assert.equal(uploadPlan(hint,16*MiB,5*MiB).partSize,5*MiB);
  assert.equal(uploadPlan(hint,16*MiB,1,8*MiB,4).partSize,4*MiB);
  assert.equal(uploadPlan(hint,16*MiB,1,8*MiB,1000,MiB).partSize,MiB);
  assert.equal(uploadPlan({maxParallelUploads:2},16*MiB).parallelism,2);
  assert.equal(uploadPlan({},16*MiB).partSize,8*MiB);
  assert.ok(transferTimeout(8*MiB,hint.uploadRateLimit) > 82000);
  assert.equal(transferTimeout(MiB,0),0);
});

test('browser buffering never multiplies one upload budget or confirms a part', () => {
  const meter = new UploadMeter(102400);
  meter.sent(1,0,0,0);
  meter.sent(1,524288,0,5);
  meter.sent(2,524288,0,6);
  const p = meter.sample('UPLOADING',1048576,0,0,2,1000);
  assert.equal(p.uploadedBytes,102400);
  assert.equal(p.confirmedBytes,0);
  assert.equal(p.speed,102400);
  meter.acknowledge(1,524288,6000);
  const next = meter.sample('UPLOADING',1048576,524288,1,2,6000);
  assert.equal(next.uploadedBytes,614400);
  assert.equal(next.confirmedBytes,524288);
  assert.equal(meter.sample('UPLOADING',1048576,524288,1,2,13000).percent,99);
  meter.acknowledge(2,1048576,14000);
  assert.equal(meter.sample('COMPLETED',1048576,1048576,2,2,14000).percent,100);
});

test('resume and retry use confirmed offsets, calibrate against slow acknowledgements', () => {
  const meter = new UploadMeter(100);
  meter.sent(2,200,200,0);
  meter.acknowledge(2,400,4000);
  meter.sent(3,200,400,5000);
  assert.equal(meter.sample('UPLOADING',600,400,2,3,6000).uploadedBytes,450);
  meter.sent(3,0,400,6500);
  meter.sent(3,10,400,6600);
  assert.equal(meter.sample('UPLOADING',600,400,2,3,7500).uploadedBytes,410);
  meter.stop();
  assert.equal(meter.sample('FAILED',600,400,2,3,9000).uploadedBytes,400);
});

test('only downloads follow redirects and a different origin never receives the app token', async t => {
  async function listen(handler) {
    const server = createServer(handler);
    await new Promise(resolve => server.listen(0, '127.0.0.1', resolve));
    t.after(() => server.close());
    return 'http://127.0.0.1:' + server.address().port;
  }
  let received;
  const storage = await listen((req, res) => {
    received = req.headers;
    res.writeHead(206).end('bc');
  });
  const base = await listen((req, res) => {
    if (req.headers.authorization !== 'Bearer app') return res.writeHead(401).end();
    res.writeHead(302, {Location:storage + '/file?sig=a%2Bb'}).end();
  });
  const http = new Http(base, 0, 3000);
  await assert.rejects(http.request('GET', '/metadata', async () => 'app'));
  assert.equal(received, undefined);
  const response = await http.request('GET', '/content', async () => 'app',
    {raw:true, headers:{Range:'bytes=1-2'}});
  assert.equal(await response.text(), 'bc');
  assert.equal(received.authorization, undefined);
  assert.equal(received.range, 'bytes=1-2');
});

test('same-origin manual download sends only Range to storage and forbids another hop', async t => {
  const http = new Http(endpoint, 0, 3000);
  let location = endpoint + '/bucket/video?sig=x%2By';
  const calls = [];
  t.mock.method(globalThis, 'fetch', async (url, options) => {
    calls.push(options);
    if (url.includes('/content?redirect=manual')) {
      assert.equal(options.redirect, 'manual');
      assert.equal(options.headers.Authorization, 'Bearer app');
      return new Response(null, {status:204, headers:{Location:location}});
    }
    assert.equal(url, location);
    assert.equal(options.redirect, 'error');
    assert.equal(options.credentials, 'omit');
    assert.deepEqual(options.headers, {Range:'bytes=0-2'});
    return new Response('abc');
  });
  const get = () => http.request('GET','/content', async () => 'app',
    {raw:true, headers:{Range:'bytes=0-2', 'X-Test':'private'}});
  assert.equal(await (await get()).text(), 'abc');
  for (location of ['http://example.invalid/file','https://user:pass@example.invalid/file','file:///file']) {
    await assert.rejects(get(), {code:'INVALID_REDIRECT'});
  }
  assert.equal(calls.length, 5);
});

test('pause stops pending parts but cannot block automatic merge', {timeout:3000}, async t => {
  const client = new RestFsClient({endpoint, appToken:()=>'token', parallelism:1, partSize:1});
  const file = new File(['ab'],'sample');
  const phases = [];
  let sent = 0, polls = 0;
  const session = {uploadId:'a'.repeat(22), filename:file.name, totalSize:2, totalParts:2,
    uploadedParts:[], uploadedBytes:0, partSize:1, status:'PENDING'};
  t.mock.method(client.http,'request',async (method,path) => {
    if (path === '/upload-capabilities') return {maxFileSize:10,maxParts:10,maxPartSize:10,
      defaultSpace:'default',spaces:[{space:'default',minPartSize:1}]};
    if (method === 'POST') return session;
    if (method === 'PUT') {
      if (++sent === 1) {
        task.pause();
        setImmediate(() => {
          assert.equal(sent,1);
          assert.equal(phases.at(-1),'PAUSED');
          task.resume();
        });
      } else {
        assert.equal(task.canPause,false);
        task.pause();
      }
      return;
    }
    return ++polls === 1 ? {status:'MERGING'} : {status:'COMPLETED',file:{id:'done'}};
  });
  const task = client.startUpload(file,{mode:'MULTIPART',onProgress:p=>phases.push(p.phase)});
  assert.equal((await task.result).id,'done');
  assert.equal(sent,2);
  assert.equal(phases.filter(p=>p==='PAUSED').length,1);
  assert.deepEqual(phases.slice(-2),['MERGING','COMPLETED']);
  assert.deepEqual(await client.listPendingUploads(),[]);
});

test('cancel after resume fences a pending write without waiting for its response', {timeout:3000}, async t => {
  const client = new RestFsClient({endpoint, appToken:()=>'token', parallelism:1, partSize:1});
  const uploadId = 'b'.repeat(22);
  let release, started;
  const writing = new Promise(resolve => { started = resolve; });
  const response = new Promise(resolve => { release = resolve; });
  const calls = [];
  t.mock.method(client.http,'request',async (method,path) => {
    if (path === '/upload-capabilities') return {maxFileSize:10,maxParts:10,maxPartSize:10,
      defaultSpace:'default',spaces:[{space:'default',minPartSize:1}]};
    calls.push(method);
    if (method === 'POST') return {uploadId,filename:'sample',totalSize:2,totalParts:2,
      uploadedParts:[],uploadedBytes:0,partSize:1,status:'PENDING'};
    if (method === 'PUT') {
      started();
      await response;
    }
  });
  const task = client.startUpload(new File(['ab'],'sample'),{mode:'MULTIPART'});
  await writing;
  task.pause();
  task.resume();
  await task.cancel();
  assert.deepEqual(calls,['POST','PUT','DELETE']);
  release();
  await assert.rejects(task.result,{code:'CANCELED'});
  assert.deepEqual(await client.listPendingUploads(),[]);
  assert.equal(calls.length,3);
});

test('rejects invalid endpoint and concurrency', () => {
  assert.throws(() => new RestFsClient({endpoint,parallelism:0}));
  assert.throws(() => new RestFsClient({endpoint:'file:///tmp/'}));
});
test('retry retains key and refreshes only once', async t => {
  const attempts = [];
  const responses = [503,401,200];
  t.mock.method(globalThis,'fetch',async (_,init) => {
    attempts.push(init.headers);
    return Response.json({ok:true},{status:responses.shift()});
  });
  let auth = 'old';
  const http = new Http(endpoint,3,10000);
  await http.request('POST','/files',async stale => stale ? (auth='new') : auth,{headers:{'Idempotency-Key':'key'}});
  assert.deepEqual(attempts.map(x => x.Authorization),['Bearer old','Bearer old','Bearer new']);
  assert.ok(attempts.every(x => x['Idempotency-Key']==='key'));
});
test('only a busy part is retried on conflict', async t => {
  const replies = ['PART_WRITE_IN_PROGRESS', 'CONFLICT'];
  const fn = t.mock.method(globalThis,'fetch',async () =>
    Response.json({code:replies.shift(),message:'conflict'},{status:409}));
  await assert.rejects(new Http(endpoint,3,1000).request('PUT','/uploads/id/parts/1',async ()=>'token'),
    {code:'CONFLICT'});
  assert.equal(fn.mock.calls.length,2);
});
test('403 is not retried', async t => {
  const fn=t.mock.method(globalThis,'fetch',async () => Response.json({code:'FORBIDDEN'},{status:403}));
  await assert.rejects(new Http(endpoint,3,1000).request('GET','/files',async ()=>'token'),{status:403});
  assert.equal(fn.mock.calls.length,1);
});
test('browser client refuses APP credential as an upload grant', async () => {
  const app = new NodeRestFsClient({endpoint,appId:'alpha',appSecret:Buffer.alloc(32,1).toString('base64url')});
  await assert.rejects(new RestFsClient({endpoint}).upload(new File(['a'],'a'),{token:await app.app()}),
    {code:'UPLOAD_TOKEN_REQUIRED'});
  assert.ok(!JSON.stringify(app).includes('appSecret'));
});

test('logical grants, lookups and multipart uploads do not require physical coordinates', async t => {
  const client = new NodeRestFsClient({endpoint,partSize:8,appId:'alpha',appSecret:Buffer.alloc(32,1).toString('base64url')});
  const options = {subject:'alice',mode:'MULTIPART',maxSize:12};
  for (const space of [undefined,'media']) {
    const grant = client.createUploadGrant({...options,space});
    const claims = JSON.parse(Buffer.from(grant.token.split('.')[1],'base64url'));
    assert.equal(claims.space,space);
    assert.ok(!('bucket' in claims || 'storageId' in claims));
  }
  assert.throws(() => client.createUploadGrant({...options,space:'media',storageId:'LOCAL',bucket:'restfs'}));
  const calls = [];
  t.mock.method(client.http,'request',async (method,path,token,options) => {
    calls.push(path);
    if (path === '/upload-capabilities?space=media')
      return {maxFileSize:12,maxParts:10,maxPartSize:10,defaultSpace:'default',spaces:[{space:'media',minPartSize:3}]};
    if (method === 'POST') {
      const body = JSON.parse(JSON.stringify(options.body));
      assert.equal(body.space,'media');
      assert.ok(!('bucket' in body || 'storageId' in body));
      if (path === '/files/check') return {found:false};
      assert.equal(body.partSize,8);
      return {uploadId:'a'.repeat(22),space:'media',partSize:8,totalParts:1,uploadedParts:[1],uploadedBytes:2,filename:'sample',totalSize:2,status:'COMPLETED',file:{id:'done'}};
    }
    throw Error(path);
  });
  await client.check('a'.repeat(64),2,'media');
  assert.equal((await client.startUpload(new File(['ab'],'sample'),{mode:'MULTIPART',space:'media'}).result).id,'done');
  assert.deepEqual(calls,['/files/check','/upload-capabilities?space=media','/uploads']);
});

test('fullHash falls back to main thread when Worker fails to construct or run', async t => {
  const file = new File(['hello'], 'hello.txt');
  const expected = await fullHash(file);
  const original = globalThis.Worker;
  t.after(() => { globalThis.Worker = original; });
  globalThis.Worker = class {
    constructor() { throw new Error('CSP blocked'); }
  };
  assert.equal(await fullHash(file), expected);
  let terminated = false;
  globalThis.Worker = class {
    postMessage() { queueMicrotask(() => this.onerror?.()); }
    terminate() { terminated = true; }
  };
  assert.equal(await fullHash(file), expected);
  assert.equal(terminated, true);
});

test('Http timeout fallback works when AbortSignal.any is unavailable', async t => {
  const originalAny = AbortSignal.any;
  t.after(() => { AbortSignal.any = originalAny; });
  AbortSignal.any = undefined;
  const ac = new AbortController();
  t.mock.method(globalThis, 'fetch', async (_, init) => {
    assert.ok(init.signal);
    return await new Promise((_, reject) => {
      init.signal.addEventListener('abort', () => reject(init.signal.reason), {once: true});
    });
  });
  await assert.rejects(
    new Http(endpoint, 0, 30).request('GET', '/files', async () => 'token', {signal: ac.signal}),
    {name: 'TimeoutError'},
  );
  const cancelled = new AbortController();
  cancelled.abort(new Error('user-cancel'));
  await assert.rejects(
    new Http(endpoint, 0, 1000).request('GET', '/files', async () => 'token', {signal: cancelled.signal}),
    {message: 'user-cancel'},
  );
});
