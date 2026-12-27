import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import { once } from 'node:events';
import { readFileSync, unlinkSync } from 'node:fs';
import { build } from 'esbuild';
import { chromium } from 'playwright-core';
import { resolve } from 'node:path';
import { pathToFileURL } from 'node:url';
const dist = process.env.SDK_JS_DIST || 'restfs-sdk-js/dist';
const { NodeRestFsClient } = await import(pathToFileURL(resolve(dist,'node.js')));
const { RestFsClient } = await import(pathToFileURL(resolve(dist,'index.js')));

export async function run({base, credentials, dir, origin}) {
  const app = new NodeRestFsClient({endpoint:base,...credentials,parallelism:3,partSize:524288,
    multipartThreshold:1048576,defaultSpace:'media'});
  const implicit = new NodeRestFsClient({endpoint:base,...credentials});
  const basic = await implicit.upload(new File(['default'],'default.txt'));
  assert.equal(basic.space,'default');
  await implicit.delete(basic.id);
  const routes = await app.storages();
  assert.deepEqual(routes.spaces,['default','media']);
  assert.equal(routes.defaultSpace,'default');
  const token = readFileSync(dir+'/grant','utf8');
  unlinkSync(dir+'/grant');
  const direct = new RestFsClient({endpoint:base});
  const small = await direct.upload(new File(['hello'],'cross.txt'),{token});
  assert.equal(small.space,'media');
  assert.equal(await (await fetch(app.signedUrl(small.id,90))).text(),'hello');
  assert.equal(await (await app.download(small.id,'bytes=1-2')).text(),'el');
  await app.delete(small.id);
  const bytes = Buffer.alloc(12*1024*1024+1,7);
  const source = new File([bytes],'Node.bin');
  const start = performance.now();
  const file = await app.upload(source,{deduplicate:true});
  assert.equal(file.space,'media');
  console.log('Node multipart 12 MiB + 1 (25 parts, SHA-256)', Math.round(performance.now()-start),'ms');
  assert.deepEqual(Buffer.from(await (await app.download(file.id)).arrayBuffer()),bytes);
  assert.equal((await app.upload(source,{deduplicate:true})).id,file.id);
  await app.delete(file.id);
  const samples = [];
  for (let n=0; n<5; n++) {
    const input = new File([bytes.subarray(0,1048576)],'sample.bin');
    const t = performance.now();
    const stored = await app.upload(input,{mode:'SIMPLE'});
    samples.push(performance.now()-t);
    await app.delete(stored.id);
  }
  console.log('Node warm 1 MiB median (5 samples):',Math.round(samples.sort((a,b)=>a-b)[2]),'ms');

  const js = (await build({entryPoints:[resolve(dist,'index.js')],format:'esm',bundle:true,write:false})).outputFiles[0].contents;
  const server = createServer((req,res) => {
    if (req.url === '/') { res.setHeader('Content-Type','text/html'); res.end('<title>RestFS SDK integration</title>'); }
    else {
      res.setHeader('Content-Type','text/javascript');
      res.end(req.url === '/hash-worker.js' ? readFileSync(resolve(dist,'hash-worker.js')) : js);
    }
  }).listen(Number(new URL(origin).port),'127.0.0.1');
  await once(server,'listening');
  let browser;
  try {
    browser = await chromium.launch({channel:process.env.SDK_BROWSER || 'chrome',headless:true});
    const page = await browser.newPage();
    page.setDefaultTimeout(15000);
    const grants = [];
    await page.exposeFunction('issue', req => {
      grants.push(req);
      return app.createUploadGrant({mode:req.mode,subject:'user1',space:'media',
        maxSize:20000000,uploadId:req.uploadId,grantId:req.grantId});
    });
    const load = async () => {
      await page.goto(origin);
      await page.evaluate(async base => {
        const {RestFsClient} = await import('/index.js');
        window.sdk = new RestFsClient({endpoint:base,parallelism:1,partSize:262144,multipartThreshold:1048576,
          tokenProvider:window.issue});
        window.source = new File([new Uint8Array(4194305).fill(42)],'中文.bin',{lastModified:123456});
      },base);
    };
    await load();
    const simple = await page.evaluate(async () => sdk.upload(new File(['browser'],'测试.txt',{type:'text/plain'}),
      {deduplicate:true}));
    assert.equal(simple.filename,'测试.txt');
    assert.equal(await (await app.download(simple.id)).text(),'browser');
    const partNumbers = [];
    page.on('request', r => {if (r.method()==='PUT') partNumbers.push(Number(r.url().split('/').at(-1)));});
    const third = page.waitForResponse(r => r.url().endsWith('/parts/3') && r.request().method() === 'PUT');
    await page.route('**/parts/3', async route => {
      await page.evaluate(() => task.pause());
      await route.continue();
    });
    await page.evaluate(() => {
      window.task = sdk.startUpload(source);
      task.result.catch(()=>{});
    });
    await third;
    await page.unroute('**/parts/3');
    const cp = await page.evaluate(async () => (await sdk.listPendingUploads())[0]);
    assert.ok(cp && !cp.token);
    const before = await app.http.request('GET','/uploads/'+cp.uploadId,app.app);
    assert.equal(before.uploadedParts.length, 3);
    await load();
    partNumbers.length = 0;
    const result = await page.evaluate(async id => {
      let mismatch = false;
      try { await sdk.resumeUpload(id,new File(['different'],'中文.bin')); }
      catch(e) { mismatch = e.code === 'FILE_CHANGED'; }
      const events = [];
      const file = await sdk.resumeUpload(id,source,{onProgress:p=>events.push(p.phase)});
      return {file,events,mismatch,pending:await sdk.listPendingUploads()};
    }, cp.uploadId);
    assert.ok(result.mismatch);
    assert.equal(result.events.at(-1),'COMPLETED');
    assert.ok(result.events.includes('MERGING'));
    assert.equal(result.pending.length,0);
    assert.equal(partNumbers.length, 14);
    assert.ok(before.uploadedParts.every(n => !partNumbers.includes(n)));
    assert.equal(grants.at(-1).grantId,cp.grantId);
    assert.equal(grants.at(-1).uploadId,cp.uploadId);
    assert.deepEqual(Buffer.from(await (await app.download(result.file.id)).arrayBuffer()),Buffer.alloc(4194305,42));
    await page.evaluate(async () => {
      window.task = sdk.startUpload(source, {onProgress(p) {
        if (p.phase === 'UPLOADING' && p.confirmedBytes > 0) task.pause();
      }});
      task.result.catch(()=>{});
    });
    await page.waitForFunction(() => task.uploadId, undefined, {polling:1});
    await page.evaluate(async () => { task.pause(); await task.cancel(); });
    assert.equal(await page.evaluate(async () => (await sdk.listPendingUploads()).length),0);
    console.log('Chrome CORS, worker, IndexedDB, reload, renewal and cancel passed; confirmed parts skipped:',before.uploadedParts.length);
  } finally {
    await browser?.close();
    server.close();
  }
}
