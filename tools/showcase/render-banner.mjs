import { chromium } from 'playwright-core'
import { readFileSync, mkdirSync } from 'node:fs'

const inline = (file, type) => 'data:image/' + type + ';base64,' + readFileSync(file).toString('base64')
const art = inline('tools/showcase/assets/folder.png', 'png')
const mark = inline('restfs-console/public/mark.svg', 'svg+xml')
mkdirSync('docs/images', { recursive: true })
const browser = await chromium.launch({ channel: process.env.SDK_BROWSER || 'chrome' })
try {
  const page = await browser.newPage({ viewport: { width: 1680, height: 560 } })
  for (const dark of [false, true]) {
    const ink = dark ? '#f7f6ff' : '#18183e'
    const accent = dark ? '#b8afff' : '#5946e8'
    const muted = dark ? '#c5c6e7' : '#525578'
    const tags = ['Local', 'S3', 'SMB', 'SFTP', 'WebDAV']
    await page.setContent(`
      <style>body{margin:0;font-family:"Segoe UI",Arial,sans-serif}</style>
      <svg width="1680" height="560" xmlns="http://www.w3.org/2000/svg">
        <defs>
          <linearGradient id="base" x2="1" y2=".2">
            <stop stop-color="${dark ? '#10132a' : '#f6f8ff'}"/>
            <stop offset="1" stop-color="${dark ? '#242051' : '#dedbff'}"/>
          </linearGradient>
          <radialGradient id="halo">
            <stop stop-color="${dark ? '#4642b8' : '#a8cfff'}"/>
            <stop offset="1" stop-color="${dark ? '#4642b8' : '#a8cfff'}" stop-opacity="0"/>
          </radialGradient>
          <pattern id="dots" width="26" height="26" patternUnits="userSpaceOnUse">
            <circle cx="3" cy="3" r="1.4" fill="${accent}" opacity=".22"/>
          </pattern>
          <clipPath id="frame"><rect width="1680" height="560" rx="36"/></clipPath>
        </defs>
        <g clip-path="url(#frame)">
          <rect width="1680" height="560" fill="url(#base)"/>
          <ellipse cx="1170" cy="510" rx="620" ry="440" fill="url(#halo)"/>
          <path d="M690 0h990v560H690Z" fill="url(#dots)"/>
          <g fill="none" stroke="${accent}" opacity=".15" stroke-width="1.5">
            <ellipse cx="1270" cy="300" rx="450" ry="188" transform="rotate(-17 1270 300)"/>
            <ellipse cx="1270" cy="300" rx="500" ry="235" transform="rotate(-17 1270 300)"/>
          </g>
          <image href="${art}" x="798" y="-2" width="846" height="564"/>
          <image href="${mark}" x="93" y="82" width="112" height="112"/>
          <text x="223" y="175" fill="${ink}" font-size="106" font-weight="750" letter-spacing="-5">RestFS</text>
          <text x="98" y="286" font-size="62" fill="${ink}" font-weight="700" letter-spacing="-2">One API. <tspan fill="${accent}">Any Storage.</tspan></text>
          <text x="101" y="355" font-size="32" font-family="Microsoft YaHei, PingFang SC, Noto Sans CJK SC, sans-serif" fill="${muted}">一套文件 API，接入本地磁盘、NAS 和对象存储</text>
          <g font-size="25" font-weight="600" fill="${muted}" text-anchor="middle">
            ${tags
              .map((tag, i) => {
                const width = [114, 82, 103, 110, 153][i]
                return `<g transform="translate(${[101, 229, 325, 442, 566][i]} 410)">
                <rect width="${width}" height="52" rx="16" fill="${dark ? '#ffffff12' : '#ffffff99'}" stroke="${accent}" stroke-opacity=".22"/>
                <text x="${width / 2}" y="35">${tag}</text></g>`
              })
              .join('')}
          </g>
        </g>
      </svg>`)
    await page.waitForFunction(() => document.fonts.status === 'loaded')
    await page.screenshot({
      path: 'docs/images/banner-' + (dark ? 'dark' : 'light') + '.png',
      omitBackground: true,
    })
  }
} finally {
  await browser.close()
}
