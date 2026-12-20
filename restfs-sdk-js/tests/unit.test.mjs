import test from 'node:test';
import assert from 'node:assert/strict';
import { RestFsClient } from '../dist/index.js';
import { NodeRestFsClient } from '../dist/node.js';
import { Http } from '../dist/http.js';

const endpoint = 'https://example.invalid';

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
