import { spawn } from 'node:child_process'
import { once } from 'node:events'
import { randomBytes } from 'node:crypto'
import { existsSync, mkdirSync, mkdtempSync, readFileSync, readdirSync } from 'node:fs'
import { createServer } from 'node:net'
import { resolve } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import { NodeRestFsClient } from '@ys0921/restfs-sdk/node'

// Never reuse the developer's data, credentials, external config, or running service.
export async function startServer() {
  const folder = 'restfs-server/target'
  const jar = existsSync(folder) && readdirSync(folder).find((f) => /^restfs-server-.*\.jar$/.test(f))
  if (!jar) throw Error('Build the server first: mvn -f restfs-server/pom.xml -DskipTests package')
  mkdirSync('target/showcase', { recursive: true })
  const cwd = mkdtempSync(resolve('target/showcase/instance-'))
  const socket = createServer().listen(0, '127.0.0.1')
  await once(socket, 'listening')
  const port = socket.address().port
  socket.close()
  const endpoint = 'http://127.0.0.1:' + port
  const key = () => randomBytes(32).toString('base64url')
  const admin = key()
  const java = process.env.JAVA_HOME ? resolve(process.env.JAVA_HOME, 'bin/java') : 'java'
  const env = Object.fromEntries(
    Object.entries(process.env).filter(([k]) =>
      /^(PATH|HOME|SystemRoot|WINDIR|TEMP|TMP|TMPDIR|JAVA_HOME|LANG|USERPROFILE)$/i.test(k),
    ),
  )
  const server = spawn(java, ['-jar', resolve(folder, jar)], {
    cwd,
    windowsHide: true,
    stdio: 'ignore',
    env: {
      ...env,
      SERVER_PORT: String(port),
      RESTFS_BIND: '127.0.0.1',
      RESTFS_PUBLIC_URL: endpoint,
      RESTFS_DB_TYPE: 'sqlite',
      RESTFS_MASTER_KEY: key(),
      RESTFS_ADMIN_TOKEN: admin,
      RESTFS_CONSOLE_SECURE_COOKIE: 'false',
    },
  })
  const close = () => server.kill()
  process.once('exit', close)
  await once(server, 'spawn')
  for (let i = 0; i < 120; i++) {
    if (server.exitCode !== null) break
    if (
      await fetch(endpoint + '/actuator/health/readiness')
        .then((r) => r.ok)
        .catch(() => false)
    )
      return { admin, endpoint, close }
    await sleep(500)
  }
  close()
  throw Error('Isolated server did not start. Check JAVA_HOME (JDK 21) and the packaged JAR.')
}

// Small landscape fixtures with the same aspect ratio as the console thumbnails.
async function landscape(page, night) {
  const svg = `<svg width="960" height="640" xmlns="http://www.w3.org/2000/svg">
    <defs><linearGradient id="sky" x2="0" y2="1">
      <stop stop-color="${night ? '#434091' : '#ff8664'}"/><stop offset="1" stop-color="${night ? '#edb9ef' : '#fff0ab'}"/>
    </linearGradient></defs>
    <rect width="960" height="640" fill="url(#sky)"/>
    <circle cx="625" cy="225" r="117" fill="#ffefc4"/>
    ${[0, 1, 2, 3]
      .map((i) => {
        const color = (
          night ? ['#a078ca', '#785aa7', '#4a367f', '#242050'] : ['#ed9868', '#ce6560', '#883a5b', '#492852']
        )[i]
        const path = Array.from({ length: 481 }, (_, j) => {
          const x = j * 2,
            t = j + i * 61
          const y =
            338 +
            i * 76 +
            Math.sin(t / 55) * 52 +
            Math.sin(t / 17) * 15 +
            Math.cos(t / 6) * 6 +
            Math.sin(t * 177) * 4
          return 'L' + x + ' ' + Math.round(y)
        }).join('')
        return '<path fill="' + color + '" d="M0 640' + path + 'L960 640Z"/>'
      })
      .join('')}
  </svg>`
  await page.setContent('<style>body{margin:0}</style>' + svg)
  return page.screenshot({ clip: { x: 0, y: 0, width: 960, height: 640 } })
}

export async function seed({ endpoint, admin }, page) {
  async function app(appName) {
    const response = await fetch(endpoint + '/api/v1/admin/apps', {
      method: 'POST',
      headers: { Authorization: 'Bearer ' + admin, 'Content-Type': 'application/json' },
      body: JSON.stringify({ appName }),
    })
    if (!response.ok) throw Error('Demo app creation failed: ' + response.status)
    return response.json()
  }
  await app('团队资料库')
  const credentials = await app('设计工作室')
  const sdk = new NodeRestFsClient({ endpoint, ...credentials })
  for (const [name, type, bytes] of [
    ['配色方案.json', 'application/json', '["#6456ec","#28bce3","#ffb771"]'],
    ['产品演示.webm', 'video/webm', readFileSync('restfs-console/tests/sample.webm')],
    ['暮色山谷.png', 'image/png', await landscape(page, true)],
    ['创意清单.txt', 'text/plain', '图标设计、网页横幅、移动端预览'],
    ['日落山川.png', 'image/png', await landscape(page, false)],
  ])
    await sdk.upload(new File([bytes], name, { type }))
  return credentials.appId
}
