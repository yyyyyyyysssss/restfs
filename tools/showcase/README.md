# 生成 RestFS 首页素材

在仓库根目录执行。准备 Node.js 22、JDK 21、Maven 3.9、Chrome、FFmpeg（含 libx264）和中文字体。Windows 默认优先使用微软雅黑，Linux 建议安装 Noto Sans CJK SC。将 JAVA_HOME 指向 JDK 21，确保 mvn 和 ffmpeg 在 PATH 中。

```bash
npm ci
npm run showcase
```

| 命令 | 作用 |
| --- | --- |
| `npm run showcase:banner` | 用项目 Logo 和 [文件夹插画](assets/folder.png) 排版，渲染两张 1680 × 560 的 PNG |
| `npm run showcase:demo` | 使用已有的 SDK、控制台 dist 和服务端 JAR 录制。改过源码时请执行完整命令 |
| `npm run showcase` | 依次渲染横幅、构建 SDK 和控制台、打包服务端、录制并编码 |

- 输出覆盖 `docs/images/banner-light.png`、`banner-dark.png` 和 `console.gif`。1440 × 900 的无声 MP4 保留在 `target/showcase/console.mp4`。
- [录制脚本](record-demo.mjs) 用 Playwright 打开本地控制台，登录完成后才开始采集。可用 `SDK_BROWSER=msedge` 指定本机的 Edge。
- [演示数据](prepare-data.mjs) 在独立的 `target/showcase/instance-*` 目录创建，使用随机回环端口、SQLite 和临时凭证。录制结束会关闭进程，工作目录留在被 Git 忽略的 target 下。
- [编码脚本](video.mjs) 根据浏览器采集时间戳生成 MP4，再将 GIF 压缩至宽 1120 像素、每秒 16 帧。页面响应和设备性能会影响成片时长，提交前请检查实际画面和体积。
