import { spawn } from 'node:child_process'
import { randomBytes } from 'node:crypto'
import { once } from 'node:events'
import { createServer } from 'node:net'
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
  await shot('login')
  await page.locator('input[type=password]').fill(admin)
  await click('进入工作区')
  await wait('文件空间')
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
  await page.locator('.location-list .ant-select').click()
  await page.locator('.ant-select-item-option').filter({hasText:'Local / atlas'}).last().click()
  await page.locator('.location-list button[title="设为默认"]').last().click()
  await page.locator('.location-list input').first().fill('Atlas 图片')
  await page.locator('.ant-drawer button[type=submit]').click()
  await wait('保存应用凭证')
  await click('已安全保存')
  await wait('Atlas')
  await page.locator('nav a').first().click()
  await wait('上传文件')
  async function switchApp(name) {
    await page.locator('.workspace-switch').click()
    await page.locator('.ant-select-item-option').filter({hasText:name}).last().click()
    await page.locator('.hero .kicker').filter({hasText:name}).waitFor()
  }
  await switchApp('Atlas')
  await page.locator('.crumb').filter({hasText:'Atlas 图片'}).waitFor()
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
  await wait('COMPLETED')
  await click('存储')
  await click('配置与测试')
  await click('测试连接')
  await page.getByText(/连接成功/).waitFor()
  await page.locator('.ant-drawer-open .ant-drawer-close').click()
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await page.locator('.page-head button').filter({hasText:'新增存储'}).click()
  await page.locator('.ant-drawer-open .ant-select').first().click()
  await page.locator('.ant-select-item-option').filter({ hasText: 'LOCAL' }).last().click()
  await page.locator('.ant-drawer-open input#name').fill('Archive')
  await page.locator('.ant-drawer-open input#storageId').fill('archive')
  await click('验证并保存')
  await wait('Archive')
  await page.locator('section').filter({ hasText: 'Archive' }).getByText('浏览', { exact:true }).click()
  await wait('存储浏览器')
  assert.ok(page.url().includes('/explorer?storageId=archive'))
  assert.equal(await page.locator('.ant-drawer-open').count(), 0)
  const folder = resolve(tmp, 'objects/.instances/archive/restfs/Gallery')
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
  await click('删除文件')
  await page.locator('.ant-modal-confirm .ant-btn-primary').click()
  await page.locator('.object-card').filter({hasText:'note.txt'}).waitFor({state:'detached'})
  assert.equal(existsSync(resolve(folder,'note.txt')), false)
  await page.locator('.ant-drawer-mask').waitFor({state:'hidden'})
  await page.setViewportSize({ width: 390, height: 844 })
  await shot('explorer-mobile')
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
