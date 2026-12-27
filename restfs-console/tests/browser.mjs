import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { createServer } from 'node:net'
import { createServer as httpServer } from 'node:http'
import { existsSync, readFileSync, mkdtempSync, mkdirSync, writeFileSync } from 'node:fs'
import { resolve, delimiter } from 'node:path'
import { setTimeout as sleep } from 'node:timers/promises'
import assert from 'node:assert/strict'
import { chromium } from 'playwright-core'
import { preview } from 'vite'

const reserve = createServer().listen(0, '127.0.0.1')
await once(reserve, 'listening')
const port = reserve.address().port
reserve.close()
const base = 'http://127.0.0.1:' + port
const random = () => randomBytes(32).toString('base64url')
const admin = random()
mkdirSync('target', { recursive: true })
const tmp = mkdtempSync('target/console-it-')
const h2 = readFileSync('restfs-server/target/classpath.txt', 'utf8')
  .trim()
  .split(delimiter)
  .find((x) => x.includes('h2database'))
assert.ok(h2)
const server = spawn(
  process.env.JAVA_HOME ? resolve(process.env.JAVA_HOME, 'bin/java') : 'java',
  [
    '-Djava.io.tmpdir=' + resolve(tmp),
    '-Dloader.path=' + h2,
    '-cp',
    'restfs-server/target/restfs-server-0.1.0-SNAPSHOT.jar',
    'org.springframework.boot.loader.launch.PropertiesLauncher',
    '--spring.profiles.active=test',
    '--server.address=127.0.0.1',
    '--server.port=' + port,
    '--file.access-url=' + base,
    '--restfs.console.secure-cookie=false',
    '--restfs.storage.allowed-hosts=127.0.0.1',
    '--file.bucket=restfs',
    '--file.buckets=atlas',
    '--spring.datasource.url=jdbc:h2:mem:console;MODE=MySQL;DATABASE_TO_LOWER=TRUE',
    '--file.root=' + tmp + '/objects',
    '--logging.level.root=WARN',
  ],
  {
    env: { ...process.env, RESTFS_ADMIN_TOKEN: admin, RESTFS_MASTER_KEY: random() },
    stdio: 'inherit',
    windowsHide: true,
  },
)
let browser, standalone, page
const errors = []
try {
  for (let n = 0; n < 300; n++) {
    if (server.exitCode !== null || n === 299) throw Error('Server did not start')
    if (
      await fetch(base + '/actuator/health')
        .then((r) => r.ok)
        .catch(() => false)
    )
      break
    await sleep(300)
  }
  browser = await chromium.launch({ channel: process.env.SDK_BROWSER || 'chrome', headless: true })
  page = await browser.newPage({ viewport: { width: 1440, height: 900 } })
  page.setDefaultTimeout(11000)
  page.on('pageerror', (e) => {
    errors.push(e.message)
    console.error(e.message.slice(0, 200))
  })
  page.on('response', (r) => {
    if (r.status() >= 400 && !r.url().includes('/auth/me'))
      console.log(r.status(), r.url().split('/signed')[0].split('?')[0])
  })
  const click = (s) => page.getByText(s, { exact: true }).last().click()
  const wait = (s) => page.getByText(s, { exact: true }).first().waitFor()
  const shot = (name) => page.screenshot({ path: 'target/' + name + '.png', animations: 'disabled' })
  await page.goto(base + '/console/')
  await page.locator('input[type=password]').waitFor()
  // Exercise the actual browser Fetch implementation on a same-origin presigned download.
  const sdk = await browser.newPage()
  await sdk.route(base + '/sdk-test', route => route.fulfill({contentType:'text/html', body:'<html></html>'}))
  await sdk.route(base + '/http.js', route => route.fulfill({contentType:'text/javascript',
    body:readFileSync('restfs-sdk-js/dist/http.js', 'utf8')}))
  await sdk.route(base + '/api/v1/content?redirect=manual', route => {
    assert.equal(route.request().headers().authorization, 'Bearer app')
    return route.fulfill({status:204, headers:{location:base + '/storage?sig=a%2Bb'}})
  })
  await sdk.route(base + '/storage?sig=a%2Bb', route => {
    const headers = route.request().headers()
    assert.equal(headers.authorization, undefined)
    assert.equal(headers.range, 'bytes=1-2')
    return route.fulfill({status:206, body:'bc'})
  })
  await sdk.goto(base + '/sdk-test')
  assert.equal(await sdk.evaluate(async () => {
    const { Http } = await import('/http.js')
    const response = await new Http(location.origin, 0, 3000).request('GET', '/content',
      async () => 'app', {raw:true, headers:{Range:'bytes=1-2'}})
    return response.text()
  }), 'bc')
  await sdk.close()
  await shot('login')
  await page.locator('input[type=password]').fill(admin)
  await click('进入工作区')
  await wait('文件空间')
  await wait('个人空间')
  await page.getByLabel('language', {exact:true}).click()
  await page.locator('.workspace-switch').getByText('Personal Space', {exact:true}).waitFor()
  await page.getByLabel('language', {exact:true}).click()
  await wait('个人空间')
  const sendFile = (kind, name, content) => page.evaluate(({kind,name,content}) => {
    const data = new DataTransfer()
    data.items.add(new File([content],name,{type:'text/plain'}))
    document.body.dispatchEvent(kind === 'paste' ? new ClipboardEvent('paste',{bubbles:true,clipboardData:data}) :
      new DragEvent('drop',{bubbles:true,dataTransfer:data}))
  }, {kind,name,content})
  await click('应用')
  await wait('创建应用')
  await sendFile('drop','ignored.txt','ignored')
  assert.equal(await page.locator('.queue, .ant-modal').count(),0)
  await click('创建应用')
  await page.getByPlaceholder('Atlas').fill('Atlas')
  await page.locator('.default-destination .ant-select').click()
  await page.locator('.ant-select-item-option').filter({hasText:'Local / atlas'}).last().click()
  await page.locator('.default-destination .ant-select-content[title="Local / atlas"]').waitFor()
  assert.equal(await page.locator('.default-destination input:not([role=combobox]), .default-destination button').count(), 0)
  await page.locator('.space-settings summary').click()
  await page.locator('.space-add').click()
  await page.locator('.space-fields .ant-select').click()
  await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden) .ant-select-item-option').filter({hasText:'Local / restfs'}).last().click()
  await page.getByLabel('SDK 标识').first().fill('media')
  const spacePanel = page.locator('.ant-drawer-open .ant-drawer-content-wrapper')
  for (const width of [1440, 375]) {
    await page.setViewportSize({width, height:900})
    await page.locator('.default-destination').scrollIntoViewIfNeeded()
    await spacePanel.screenshot({path:'target/app-spaces-' + width + '.png', animations:'disabled'})
    assert.equal(await page.locator('.space-fields').evaluateAll(rows => rows.every(row => row.scrollWidth <= row.clientWidth)), true)
  }
  await page.setViewportSize({width:1440, height:900})
  await spacePanel.getByText('只读', {exact:true}).click()
  await spacePanel.getByText('独立密码', {exact:true}).waitFor()
  await spacePanel.getByText('AppSecret', {exact:true}).click()
  await spacePanel.getByText(/客户端使用应用密钥登录/).waitFor()
  await spacePanel.getByText('独立密码', {exact:true}).click()
  await spacePanel.getByText(/保存后生成 24 位独立密码/).waitFor()
  await spacePanel.locator('.dav-connection').scrollIntoViewIfNeeded()
  await spacePanel.locator('.panel-group').filter({hasText:'WebDAV'}).screenshot({path:'target/dav-credentials.png',animations:'disabled'})
  await spacePanel.getByText(base + '/dav/media/', {exact:true}).waitFor()
  await spacePanel.getByText('读写', {exact:true}).click()
  await spacePanel.getByText(/可覆盖、移动和递归删除/).waitFor()
  await page.locator('.limit-presets').getByText('100 MB', {exact:true}).click()
  const limitInput = page.locator('.limit-input input[role=spinbutton]')
  assert.equal(await limitInput.inputValue(), '100')
  await limitInput.fill('1.5')
  await page.locator('.limit-input .ant-select').click()
  await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)').getByText('GB', {exact:true}).click()
  await page.locator('.ant-select-dropdown:not(.ant-select-dropdown-hidden)').waitFor({state:'hidden'})
  await limitInput.fill('1.2')
  await limitInput.blur()
  assert.equal(await limitInput.inputValue(), '1.2')
  await page.locator('.file-limit').screenshot({path:'target/limit.png',animations:'disabled'})
  const createApp = page.waitForRequest(r => r.url().endsWith('/admin/apps') && r.method() === 'POST')
  await page.locator('.ant-drawer button[type=submit]').click()
  assert.equal((await createApp).postDataJSON().maxSize, Math.round(1.2 * 1024 ** 3))
  assert.equal((await createApp).postDataJSON().webdavMode, 'READ_WRITE')
  assert.equal((await createApp).postDataJSON().webdavAuth, 'INDEPENDENT')
  await wait('保存应用凭证')
  assert.equal(/^[A-Za-z0-9]{24}$/.test(await page.locator('.dav-password-result input').inputValue()), true)
  await click('已安全保存')
  await wait('Atlas')
  const atlas = page.locator('.res-card').filter({hasText:'Atlas'})
  await atlas.getByText('编辑', {exact:true}).click()
  await page.locator('.ant-drawer-open .ant-drawer-close').click()
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await atlas.locator('.res-metrics').click()
  await wait('上传文件')
  async function switchApp(name) {
    await page.locator('.workspace-switch').click()
    await page.locator('.ant-select-item-option').filter({hasText:name}).last().click()
    await page.locator('.hero .kicker').filter({hasText:name}).waitFor()
  }
  await page.locator('.hero .kicker').filter({hasText:'Atlas'}).waitFor()
  await page.locator('.crumb').filter({hasText:'Local / atlas'}).waitFor()
  await sendFile('drop','atlas-only.txt','workspace')
  await page.locator('article').filter({hasText:'atlas-only.txt'}).waitFor()
  assert.equal(await page.locator('.ant-modal').count(),0)
  await page.locator('.queue button').first().click()
  await page.locator('article').filter({hasText:'atlas'}).first().waitFor()
  await switchApp('个人空间')
  assert.equal(await page.locator('article').filter({hasText:'atlas-only.txt'}).count(),0)
  const upload = async (files) => {
    const chooser = page.waitForEvent('filechooser')
    await click('上传文件')
    const finish = page.waitForResponse(
      (r) => r.url().endsWith('/api/v1/files') && r.request().method() === 'POST',
    )
    await (await chooser).setFiles(files)
    assert.equal((await finish).status(), 201)
    await page.locator('article').filter({ hasText: files[0].name }).first().waitFor()
    await page.locator('.queue button').first().click()
  }
  await upload([{ name: 'notes.txt', mimeType: 'text/plain', buffer: Buffer.from('hello restfs') }])
  await click('notes.txt')
  await wait('hello restfs')
  await click('分享')
  await click('生成临时链接')
  const url = await page.locator('.ant-modal input[aria-label="signed-url"]').inputValue()
  assert.equal(await (await fetch(url)).text(), 'hello restfs')
  await page.locator('.ant-modal-close').click()
  await sleep(400)
  await page.locator('.ant-drawer-close').click()
  await sleep(400)
  await wait('上传文件')
  const blob = await page.evaluate(() => {
    const c = document.createElement('canvas')
    c.width = 360
    c.height = 220
    const ctx = c.getContext('2d')
    const g = ctx.createLinearGradient(0, 0, 360, 220)
    g.addColorStop(0, '#fdb497')
    g.addColorStop(1, '#706dec')
    ctx.fillStyle = g
    ctx.fillRect(0, 0, 360, 220)
    ctx.fillStyle = '#fff1ce'
    ctx.beginPath()
    ctx.arc(220, 90, 42, 0, 7)
    ctx.fill()
    ctx.fillStyle = '#5750a3'
    ctx.beginPath()
    ctx.moveTo(0, 175)
    ctx.lineTo(116, 95)
    ctx.lineTo(360, 210)
    ctx.lineTo(360, 220)
    ctx.lineTo(0, 220)
    ctx.fill()
    return c.toDataURL().split(',')[1]
  })
  await upload([
    { name: 'Sunset.png', mimeType: 'image/png', buffer: Buffer.from(blob, 'base64') },
    { name: 'Brand brief.pdf', mimeType: 'application/pdf', buffer: Buffer.from('test') },
    { name: 'Sounds.mp3', mimeType: 'audio/mpeg', buffer: Buffer.from('audio') },
    { name: 'Archive.zip', mimeType: 'application/zip', buffer: Buffer.from('zip') },
  ])
  await wait('Archive.zip')
  await page.waitForFunction(() => document.querySelector('.thumb')?.naturalWidth > 0)
  await shot('files')
  const icons = await page.locator('.file-view-switch .ant-segmented-item').evaluateAll(items => items.map(item => {
    const rect = item.getBoundingClientRect(), svg = item.querySelector('svg').getBoundingClientRect()
    return [svg.x + svg.width/2 - rect.x - rect.width/2, svg.y + svg.height/2 - rect.y - rect.height/2]
  }))
  assert.equal(icons.length, 2)
  assert.ok(icons.flat().every(delta => Math.abs(delta) <= 1), JSON.stringify(icons))
  await click('Sunset.png')
  await page.waitForFunction(() => document.querySelector('dialog[open] img')?.naturalWidth > 0)
  assert.equal(await page.locator('.ant-drawer-open').count(), 0)
  await page.keyboard.press('Escape')
  await page.locator('article').filter({hasText:'Sunset.png'}).locator('.media-info').click()
  await wait('File ID')
  await page.locator('.ant-drawer-open .ant-drawer-close').click()
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await page.setViewportSize({ width: 390, height: 844 })
  await shot('mobile')
  assert.ok(await page.evaluate(() => document.body.scrollWidth <= innerWidth))
  await page.setViewportSize({ width: 1440, height: 900 })
  await click('图片')
  await page.locator('article').first().waitFor()
  await wait('Sunset.png')
  assert.equal(await page.locator('article').count(), 1)
  await click('全部文件')
  await wait('notes.txt')
  const parts = []
  page.on('request', (req) => {
    if (req.method() === 'PUT' && req.url().includes('/parts/')) parts.push(req.url())
  })
  await page
    .locator('#page-upload')
    .setInputFiles({
      name: 'parts.bin',
      mimeType: 'application/octet-stream',
      buffer: Buffer.alloc(16 * 1024 * 1024 + 51, 1),
    })

  await page.locator('article').filter({ hasText: 'parts.bin' }).first().waitFor()
  assert.equal(parts.length, 3)
  await click('传输')
  await wait('服务端会话')
  await page.locator('.queue-actions').screenshot({path:'target/transfer-actions.png',animations:'disabled'})
  assert.ok(await page.getByRole('button',{name:'全部暂停'}).isDisabled())
  assert.ok(await page.getByRole('button',{name:'全部继续'}).isDisabled())
  await page.locator('tr').filter({hasText:'parts.bin'}).getByText('已完成', {exact:true}).waitFor()
  await click('浏览器')
  const appFolder = page.locator('.directory-card .object-caption b').filter({hasText:/^app-/}).first()
  await appFolder.waitFor()
  assert.equal(await page.locator('.directory-card').getByText('.restfs', {exact:true}).count(), 0)
  await appFolder.click()
  for (let depth = 0; depth < 2; depth++) {
    await page.locator('.directory-card .object-caption b').filter({hasText:/^[a-f0-9]{2}$/}).first().click()
  }
  await page.locator('.object-caption b').filter({hasText:/^[a-f0-9]{32}/}).first().waitFor()
  await shot('physical-files')
  await page.locator('.trail button').nth(1).click()
  await page.locator('.trail button[aria-current]').filter({hasText:/^app-/}).waitFor()
  assert.ok(await page.locator('.trail').evaluate(async trail => {
    for (let frame = 0; frame < 18; frame++) {
      await new Promise(requestAnimationFrame)
      if (trail.scrollHeight > trail.clientHeight || trail.scrollWidth > trail.clientWidth) return false
    }
    return true
  }))
  await click('存储')
  await click('配置与测试')
  await click('测试连接')
  await page.getByText(/连接成功/).waitFor()
  await page.locator('.ant-drawer-open .ant-drawer-close').click()
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await page.locator('.page-head button').filter({hasText:'新增存储'}).click()
  const drawer = page.locator('.ant-drawer-open')
  await drawer.locator('.ant-select').filter({has:page.locator('#downloadMode')}).click()
  await page.getByText('302 直连对象存储', {exact:true}).last().click()
  await drawer.locator('#presignExpireSeconds').fill('600')
  await drawer.locator('#previewCacheSeconds').fill('120')
  await drawer.locator('#name').fill('Direct')
  assert.equal(await drawer.locator('#storageId').count(), 0)
  await drawer.locator('#accessKey').fill('test')
  await drawer.locator('#secretKey').fill('test')
  // Only the object store is simulated: use the real controller, AWS SDK and browser CORS.
  let cleaned = 0, key, payload
  const storage = httpServer(async (req, res) => {
    const url = new URL(req.url, base)
    if (req.method === 'PUT') {
      assert.match(req.headers.authorization, /^AWS4-HMAC-SHA256/)
      assert.equal(req.headers['if-none-match'], '*')
      assert.match(url.pathname, /^\/restfs\/\.restfs-probe\/[a-f0-9]{32}\.tmp$/)
      key = url.pathname
      const chunks = []
      for await (const chunk of req) chunks.push(chunk)
      payload = Buffer.concat(chunks)
      assert.equal(payload.length, 32)
      res.writeHead(200, {etag:'"test"', 'x-amz-version-id':'version1'}).end()
    } else if (req.method === 'GET') {
      assert.equal(url.pathname, key)
      assert.ok(url.searchParams.has('X-Amz-Signature'))
      assert.equal(req.headers.authorization, undefined)
      assert.equal(req.headers.cookie, undefined)
      assert.equal(req.headers.range, 'bytes=1-8')
      res.writeHead(206, {'access-control-allow-origin':base, 'access-control-expose-headers':'ETag, Content-Range',
        'content-range':'bytes 1-8/32','content-length':'8',etag:'"test"'}).end(cleaned ? 'badbytes' : payload.subarray(1,9))
    } else if (req.method === 'DELETE') {
      assert.equal(url.pathname, key)
      assert.equal(url.searchParams.get('versionId'), 'version1')
      cleaned++
      res.writeHead(204).end()
    } else res.writeHead(405).end()
  }).listen(0, '127.0.0.1')
  storage.unref()
  await once(storage, 'listening')
  const endpoint = 'http://127.0.0.1:' + storage.address().port
  await drawer.locator('#publicEndpoint').fill(endpoint)
  await drawer.locator('#endpoint').fill(endpoint)
  await drawer.getByText('测试直连', {exact:true}).click()
  await page.getByText(/直连成功/).waitFor()
  await drawer.getByText('测试直连', {exact:true}).click()
  await page.getByText(/直连返回的字节/).waitFor()
  storage.close()
  assert.equal(cleaned, 2)
  await drawer.getByText('SMB', {exact:true}).click()
  await drawer.locator('#host').fill('nas.example')
  await drawer.locator('#username').fill('reader')
  await drawer.locator('#password').fill('fixture')
  let discoveryRequest, selected
  await page.route('**/admin/storages/smb-shares', route => {
    discoveryRequest = route.request().postDataJSON()
    return route.fulfill({json:['media','家庭相册','backups']})
  })
  await page.route('**/admin/storages/test', route => {
    selected = route.request().postDataJSON().config
    return route.fulfill({json:{latency:5}})
  })
  await drawer.getByText('测试连接', {exact:true}).click()
  await drawer.getByText('家庭相册', {exact:true}).click()
  await drawer.getByText('media', {exact:true}).click()
  assert.equal(discoveryRequest.config.host, 'nas.example')
  assert.equal(discoveryRequest.config.username, 'reader')
  assert.equal(discoveryRequest.config.port, 445)
  const smbProbe = page.waitForResponse(r => r.url().endsWith('/admin/storages/test'))
  await drawer.getByText('测试连接', {exact:true}).click()
  assert.equal((await smbProbe).status(), 200)
  await page.getByText(/连接成功.*5 ms/).last().waitFor()
  assert.equal(selected.share, undefined)
  assert.equal(selected.buckets.length, 2)
  assert.deepEqual(selected.buckets.map(b => selected.folders[b] ?? b), ['media','家庭相册'])
  await page.unroute('**/admin/storages/test')
  await page.unroute('**/admin/storages/smb-shares')
  await drawer.locator('#share').fill('media')
  await drawer.getByText('直接使用根目录', {exact:true}).waitFor()
  assert.equal(await drawer.locator('#signingRequired').isChecked(), false)
  await drawer.getByText('强制 SMB 签名', {exact:true}).click()
  assert.equal(await drawer.locator('#signingRequired').isChecked(), true)
  assert.equal(await drawer.locator('#port').inputValue(), '445')
  assert.equal(await drawer.locator('#root').inputValue(), '/')
  await drawer.getByText('本地', {exact:true}).click()
  await page.locator('.ant-drawer-open input#name').fill('Archive')
  assert.equal(await drawer.locator('#storageId').count(), 0)
  const created = page.waitForResponse(r => r.url().endsWith('/api/v1/admin/storages') && r.request().method() === 'POST')
  await click('验证并保存')
  const saved = await created
  assert.equal(saved.request().postDataJSON().storageId, undefined)
  const {storageId} = await saved.json()
  assert.match(storageId, /^st_[A-Za-z0-9_-]{22}$/)
  await wait('Archive')
  await page.locator('section').filter({ hasText: 'Archive' }).getByText('配置与测试', { exact:true }).click()
  await drawer.locator('#name').fill('家庭资料库')
  const renamed = page.waitForResponse(r => r.url().endsWith('/api/v1/admin/storages') && r.request().method() === 'POST')
  await drawer.getByText('验证并保存', {exact:true}).click()
  assert.equal((await (await renamed).json()).storageId, storageId)
  const archive = page.locator('.res-card').filter({hasText:'家庭资料库'})
  await archive.locator('.res-more').click()
  await page.locator('.ant-dropdown-menu').waitFor()
  await page.keyboard.press('Escape')
  await archive.locator('.res-head').click()
  await wait('存储浏览器')
  assert.equal(new URL(page.url()).hash, '#/explorer?storageId=' + storageId)
  assert.equal(await page.locator('.ant-drawer-open').count(), 0)
  const folder = resolve(tmp, 'objects/.instances', storageId, 'Gallery')
  mkdirSync(folder, {recursive:true})
  writeFileSync(resolve(folder,'Photo'),Buffer.from(blob,'base64'))
  writeFileSync(resolve(folder,'clip'), readFileSync('restfs-console/tests/sample.webm'))
  await page.locator('.explorer-summary button[aria-label]').click()
  await click('Gallery')
  await wait('Photo')
  const imageName = '523afd3e0874468d91e11d3180aebb19.png'
  await page.locator('#page-upload').setInputFiles([
    {name:imageName, mimeType:'image/png', buffer:Buffer.from(blob,'base64')},

    {name:'Photo', mimeType:'text/plain', buffer:Buffer.from('duplicate')},
  ])
  await sendFile('drop','note.txt','notes')
  await sendFile('paste','paste.txt','clipboard')
  await page.locator('.queue').getByText(/同名已跳过/).waitFor()
  await page.locator('.queue button').first().click()
  await wait('paste.txt')
  await wait('note.txt')
  assert.equal(readFileSync(resolve(folder,'paste.txt'),'utf8'),'clipboard')
  assert.equal(readFileSync(resolve(folder,'note.txt'),'utf8'),'notes')
  assert.equal(readFileSync(resolve(folder,'Photo')).toString('base64'),blob)
  assert.equal(await page.locator('.ant-modal').count(),0)
  await wait(imageName)
  assert.equal(readFileSync(resolve(folder,imageName)).toString('base64'),blob)
  await page.waitForFunction(() => document.querySelector('.object-cover img')?.naturalWidth > 0)
  await shot('explorer')
  const offsets = []
  page.on('request', req => {
    if (req.method() === 'PUT' && req.url().includes('movie.bin')) offsets.push(new URL(req.url()).searchParams.get('offset'))
  })
  await page.locator('#page-upload').setInputFiles({name:'movie.bin',mimeType:'application/octet-stream',
    buffer:Buffer.alloc(8 * 1024 * 1024 + 5,2)})
  await page.locator('.object-card').filter({hasText:'movie.bin'}).waitFor()
  await page.locator('.queue button').first().click()
  assert.deepEqual(offsets,['0','8388608'])
  assert.equal(readFileSync(resolve(folder,'movie.bin')).length,8388613)
  await click('Photo')
  await page.waitForFunction(() => document.querySelector('dialog[open] img')?.naturalWidth > 0)
  await page.keyboard.press('Escape')
  await click('clip')
  await page.waitForFunction(() => document.querySelector('dialog[open] video')?.videoWidth > 0)
  await page.keyboard.press('Escape')
  await click('note.txt')
  await wait('文件详情')
  await drawer.getByText('删除', {exact:true}).click()
  await page.locator('.ant-modal-confirm .ant-btn-primary').click()
  await page.locator('.object-card').filter({hasText:'note.txt'}).waitFor({state:'detached'})
  assert.equal(existsSync(resolve(folder,'note.txt')), false)
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await page.setViewportSize({ width: 390, height: 844 })
  await shot('explorer-mobile')
  const scroll = await page.locator('.directory-scroll').evaluate(body => {
    const trail = document.querySelector('.explorer-path')
    const before = trail.getBoundingClientRect().top
    body.scrollTop = body.scrollHeight
    return { before, after: trail.getBoundingClientRect().top, offset:body.scrollTop, window:window.scrollY }
  })
  assert.ok(scroll.offset > 0 && scroll.before === scroll.after && !scroll.window, JSON.stringify(scroll))
  assert.ok(await page.evaluate(() => document.body.scrollWidth <= innerWidth))
  await page.setViewportSize({ width: 1440, height: 900 })
  await page.getByLabel('上级目录').click()
  await wait('Gallery')
  await click('概览')
  await wait('运行监控')
  await page.locator('canvas').first().waitFor()
  await page.getByLabel('theme', { exact: true }).click()
  await shot('overview')
  await page.locator('nav a').first().click()
  await page.locator('article .tick label').first().click()
  await click('删除')
  await page.locator('.ant-modal-confirm .ant-btn-primary').click()
  await wait('文件已删除')
  await page.getByLabel('language', { exact: true }).click()
  await wait('File space')
  await page.locator('button.avatar').click()
  await click('Sign out')
  await page.locator('.ant-modal-confirm .ant-btn-primary').click()
  await page.locator('input[type=password]').waitFor()
  standalone = await preview({
    root: resolve('restfs-console'),
    preview: { host: '127.0.0.1', port: 0, proxy: { '/api': base } },
  })
  await page.goto('http://127.0.0.1:' + standalone.httpServer.address().port + '/console/')
  await page.locator('input[type=password]').fill(admin)
  await click('进入工作区')
  await wait('文件空间')
  assert.deepEqual(errors, [])
  console.log('Console embedded and standalone Chrome integration passed')
} catch (e) {
  if (page) {
    await page.screenshot({ path: 'target/failed.png' })
    console.log((await page.locator('body').innerText()).slice(0, 450))
  }
  throw e
} finally {
  await browser?.close()
  await standalone?.close()
  server.kill()
}
