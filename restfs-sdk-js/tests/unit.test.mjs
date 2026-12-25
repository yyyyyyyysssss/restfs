import test from 'node:test';
import assert from 'node:assert/strict';
import { RestFsClient } from '../dist/index.js';
import { NodeRestFsClient } from '../dist/node.js';
import { Http } from '../dist/http.js';

const endpoint = 'https://example.invalid';

test('pause stops pending parts but cannot block automatic merge', {timeout:3000}, async t => {
  const client = new RestFsClient({endpoint, appToken:()=>'token', parallelism:1, partSize:1});
  const file = new File(['ab'],'sample');
  const phases = [];
  let sent = 0, polls = 0;
  const session = {uploadId:'a'.repeat(22), filename:file.name, totalSize:2, totalParts:2,
    uploadedParts:[], uploadedBytes:0, partSize:1, status:'PENDING'};
  t.mock.method(client.http,'request',async (method,path) => {
    if (path === '/upload-capabilities') return {maxFileSize:10,maxParts:10,maxPartSize:10,
      defaultStorageId:'local',storages:[{storageId:'local',minPartSize:1}]};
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
      defaultStorageId:'local',storages:[{storageId:'local',minPartSize:1}]};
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
