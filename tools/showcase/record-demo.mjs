import { chromium } from 'playwright-core'
import { preview } from 'vite'
import { readFileSync } from 'node:fs'
import { resolve } from 'node:path'
import { setTimeout as pause } from 'node:timers/promises'
import { startServer, seed } from './prepare-data.mjs'
import { encode } from './video.mjs'

const server = await startServer()
let browser,
  web,
  frames = []
try {
  web = await preview({
    root: resolve('restfs-console'),
    preview: {
      host: '127.0.0.1',
      port: 0,
      proxy: { '/api': server.endpoint },
    },
  })
  browser = await chromium.launch({ channel: process.env.SDK_BROWSER || 'chrome' })
  const page = await browser.newPage({
    viewport: { width: 1440, height: 900 },
    locale: 'zh-CN',
    colorScheme: 'light',
  })
  const workspace = await seed(server, page)
  page.setDefaultTimeout(9000)
  await page.addInitScript((id) => {
    localStorage.workspace = id
  }, workspace)
  await page.goto('http://127.0.0.1:' + web.httpServer.address().port + '/console/')
  await page.locator('input[type=password]').fill(server.admin)
  await page.getByText('进入工作区', { exact: true }).click()
  const at = (selector) => page.locator(selector).first()
  const nav = (label) => page.locator('nav a').filter({ hasText: label })
  await page.locator('.file-grid .file').nth(4).waitFor()
  await page.locator('.thumb.loaded').nth(1).waitFor()
  // Prepare a real browser DataTransfer before recording. No credentials are captured.
  await page.evaluate((base64) => {
    const data = new DataTransfer()
    data.items.add(
      new File([Uint8Array.from(atob(base64), (c) => c.charCodeAt(0))], '云端文件夹.png', {
        type: 'image/png',
      }),
    )
    data.items.add(new File(['RestFS design kit'], '设计说明.txt', { type: 'text/plain' }))
    window.demoDrop = (type) =>
      document.body.dispatchEvent(
        new DragEvent(type, {
          dataTransfer: data,
          clientX: 724,
          clientY: 396,
          bubbles: true,
          cancelable: true,
        }),
      )
    const cursor = document.createElement('div')
    cursor.setAttribute('aria-hidden', 'true')
    cursor.style.cssText =
      'position:fixed;top:-2px;left:-3px;z-index:2147483647;pointer-events:none;filter:drop-shadow(0 2px 3px #17143e55)'
    cursor.innerHTML =
      '<svg width="27" height="32" viewBox="0 0 27 32"><path fill="#17183a" stroke="white" stroke-width="2" stroke-linejoin="round" d="M3 2L24 17L14 18L19 28L14 30L9 20L3 26Z"/></svg>'
    document.body.append(cursor)
    addEventListener(
      'mousemove',
      (e) => {
        const parent = document.querySelector('dialog[open]') || document.body
        if (cursor.parentElement !== parent) parent.append(cursor)
        cursor.style.transform = 'translate(' + e.clientX + 'px,' + e.clientY + 'px)'
      },
      true,
    )
    addEventListener(
      'mousedown',
      () => {
        const ring = document.createElement('i')
        ring.style.cssText =
          'position:absolute;left:-20px;top:-21px;width:46px;height:46px;border-radius:50%;border:3px solid #8d85ff;background:#7362ee33'
        cursor.append(ring)
        ring.animate(
          [
            { scale: 0.25, opacity: 1 },
            { scale: 1.2, opacity: 0 },
          ],
          300,
        ).onfinish = () => ring.remove()
      },
      true,
    )
  }, readFileSync('tools/showcase/assets/folder.png').toString('base64'))
  let x = 1150,
    y = 462
  await page.mouse.move(x, y)
  async function move(tx, ty, ms = 480) {
    const start = performance.now()
    for (;;) {
      const t = Math.min(1, (performance.now() - start) / ms),
        u = t * t * (3 - 2 * t)
      await page.mouse.move(x + (tx - x) * u, y + (ty - y) * u)
      if (t === 1) break
      await pause(10)
    }
    x = tx
    y = ty
  }
  async function click(locator, hold = 650) {
    await locator.waitFor()
    const box = await locator.boundingBox()
    await move(box.x + box.width / 2, box.y + box.height / 2)
    await pause(90)
    await page.mouse.down()
    await pause(75)
    await page.mouse.up()
    await pause(hold)
  }
  await pause(620)
  const first = await page.screenshot({ type: 'jpeg', quality: 95 })
  const cdp = await page.context().newCDPSession(page)
  cdp.on('Page.screencastFrame', ({ data, metadata, sessionId }) => {
    frames.push({ time: metadata.timestamp, bytes: Buffer.from(data, 'base64') })
    void cdp.send('Page.screencastFrameAck', { sessionId }).catch(() => {})
  })
  await cdp.send('Page.startScreencast', { format: 'jpeg', quality: 93, everyNthFrame: 1 })
  await pause(900)
  await move(970, 410)
  await page.evaluate(() => window.demoDrop('dragover'))
  await move(724, 396, 710)
  await pause(460)
  await page.evaluate(() => window.demoDrop('drop'))
  await page.locator('.queue .job[data-phase="COMPLETED"]').nth(1).waitFor()
  await pause(900)
  await click(at('.queue button'), 420)
  const view = page.locator('.file-view-switch .ant-segmented-item')
  await click(view.last(), 830)
  await click(view.first(), 620)
  await click(page.locator('.file-grid article').filter({ hasText: '云端文件夹.png' }), 1150)
  await click(at('dialog[open] .media-bar button:last-child'), 380)
  await click(nav('应用'), 990)
  await click(nav('存储'), 970)
  await click(nav('概览'), 1350)
  await page.locator('canvas').first().waitFor()
  await click(at('[aria-label="theme"]'), 720)
  await click(nav('文件'), 990)
  await click(at('[aria-label="theme"]'), 480)
  await move(1150, 462)
  await pause(650)
  // Crossfade to the opening grid so newly added files do not jump at the loop boundary.
  await page.evaluate(async (data) => {
    const cover = new Image()
    cover.src = 'data:image/jpeg;base64,' + data
    await cover.decode()
    cover.style.cssText = 'position:fixed;inset:0;z-index:2147483647;pointer-events:none'
    document.body.append(cover)
    await cover.animate([{ opacity: 0 }, { opacity: 1 }], 420).finished
  }, first.toString('base64'))
  await pause(80)
  await cdp.send('Page.stopScreencast')
  console.log('Captured', frames.length, 'frames in', (frames.at(-1).time - frames[0].time).toFixed(1), 's')
} finally {
  await browser?.close()
  await web?.close()
  server.close()
}
await encode(frames)
