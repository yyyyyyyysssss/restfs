// Run from the repository root after building the modules and their classpaths.
import { spawn } from 'node:child_process';
import { randomBytes } from 'node:crypto';
import { readFileSync, mkdirSync, writeFileSync, mkdtempSync } from 'node:fs';
import { createServer } from 'node:net';
import { delimiter, resolve } from 'node:path';
import { once } from 'node:events';
import { setTimeout as sleep } from 'node:timers/promises';

const java = process.env.JAVA_HOME ? resolve(process.env.JAVA_HOME,'bin/java') : 'java';
const token = () => randomBytes(32).toString('base64url');
const admin = token();
mkdirSync('target', {recursive:true});
const dir = mkdtempSync('target/sdk-it-');
const port = async () => {
  const server = createServer().listen(0, '127.0.0.1');
  await once(server, 'listening');
  const port = server.address().port;
  server.close();
  return port;
};
const base = 'http://127.0.0.1:' + await port();
const origin = 'http://127.0.0.1:' + await port();
function classpath(module, jar) {
  const cp = [jar, readFileSync(module+(module==='restfs-server'?'/target':'/build')+'/classpath.txt','utf8').trim()].join(delimiter);
  const file = dir+'/'+module+'.args';
  writeFileSync(file, '-cp "' + cp.replaceAll('\\','/') + '"');
  return '@'+file;
}
const server = spawn(java, ['-Djava.io.tmpdir='+resolve(dir),classpath('restfs-server','restfs-server/target/classes'),
  'io.restfs.RestFsApplication','--spring.profiles.active=test','--server.address=127.0.0.1',
  '--server.port='+new URL(base).port,'--file.access-url='+base,'--file.bucket=restfs','--file.buckets=atlas',
  '--spring.datasource.url=jdbc:h2:mem:sdk;MODE=MySQL;DATABASE_TO_LOWER=TRUE',
  '--restfs.cors.enabled=true','--restfs.cors.allowed-origins='+origin,'--file.root='+dir+'/objects',
  '--logging.level.root=WARN'], {env:{...process.env,RESTFS_MASTER_KEY:token(),RESTFS_ADMIN_TOKEN:admin},
  stdio:'inherit',windowsHide:true});
try {
  for(let n=0;n<180;n++){
    if(server.exitCode!==null || n===179) throw Error('RestFS failed to start');
    if(await fetch(base+'/actuator/health').then(r=>r.ok).catch(()=>false)) break;
    await sleep(250);
  }
  const response = await fetch(base+'/api/v1/admin/apps',{method:'POST',headers:{
    authorization:'Bearer '+admin,'content-type':'application/json'},
    body:JSON.stringify({appName:'Integration',locations:[
      {space:'default',storageId:'LOCAL',bucket:'restfs'},
      {space:'media',storageId:'LOCAL',bucket:'atlas'}
    ],permissions:['READ','UPLOAD','CHECK','GRANT','DELETE','SIGN','PUBLIC']})});
  if(!response.ok) throw Error('Registration failed '+response.status);
  const credentials = await response.json();
  const proc = spawn(java,[classpath('restfs-sdk-kotlin',process.env.SDK_JAR || 'restfs-sdk-kotlin/build/libs/restfs-sdk-kotlin-jvm-0.1.0.jar'),
    'io.restfs.sdk.ClientITKt',base,dir],{stdio:'inherit',windowsHide:true,
    env:{...process.env,SDK_ID:credentials.appId, SDK_SECRET:credentials.appSecret}});
  if((await once(proc,'exit'))[0]!==0) throw Error('Kotlin integration failed');
  if (!process.argv.includes('--java-only')) {
    const { run } = await import('../restfs-sdk-js/tests/integration.mjs');
    await run({base,origin,credentials,dir});
  }
} finally {
  server.kill();
}
