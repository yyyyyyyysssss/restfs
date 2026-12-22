<div align="center">

<img src="restfs-console/public/mark.svg" width="74" alt="RestFS 图标" />

# RestFS

**给你的应用一个可以自己部署的文件中心。**

把文件拖进浏览器，或从应用里上传。文件放在哪里、谁能访问、链接多久失效，都由你决定。

[快速启动](#快速启动)　·　[界面预览](#界面预览)　·　[接入应用](#接入应用)　·　[部署指南](deploy/DEPLOY.md)　·　[Apache-2.0](LICENSE)

<img src="docs/images/console.gif" width="100%" alt="RestFS 控制台实录，从选择图片、上传和预览，到设置临时分享链接、筛选图片和切换深色模式" />

<sub>控制台实录 · 上传图片 → 查看原图 → 设置分享期限 → 切换深色模式</sub>

</div>

## 用 RestFS 做什么

| 场景 | 使用方式 |
| --- | --- |
| 给客户发一份设计稿 | 在文件预览里点「分享」，生成一条 30 分钟后失效的链接。原文件仍然私有。 |
| 在网络不稳定时传视频 | 暂停后可以继续上传。刷新页面后，在传输列表重新选择原文件，续传时跳过已确认的分片。 |
| 给相册加载缩略图 | 上传一次原图，按需获取小、中、大三种预览尺寸。第一次访问时生成，后续直接读取缓存。 |
| 让多个项目共用一套文件服务 | 给每个应用分配独立凭证，分别设置可用的存储空间、上传大小和访问权限。 |

可以先把文件保存在本地磁盘。在控制台添加 MinIO、其他 S3 兼容对象存储、SFTP 或 WebDAV 实例，即可按应用授权、浏览目录并引用已有文件。

## 快速启动

在项目根目录执行 `cd deploy`，按[首次启动](deploy/DEPLOY.md#首次启动)生成一次 `.env`，然后运行下面的命令。默认启动内嵌控制台的 RestFS 和 MySQL 8.4，自动初始化空库和本地存储。也可[接入已有服务](deploy/DEPLOY.md#选择服务)。

```sh
docker compose up -d --build
```

1. 打开 [RestFS 控制台](http://localhost:9097/console/)，使用 `deploy/.env` 中的 `RESTFS_ADMIN_TOKEN` 登录。
2. 首次使用自动进入「个人空间」。在「应用」里可以为每个工作区配置存储位置，点击星标设为默认。
3. 在「文件」中拖入一张图片即可上传。点开图片，选择「分享」，生成临时链接。若要按原名上传到 NAS，进入「浏览器」的目标目录，拖入文件或直接粘贴。

> [!IMPORTANT]
> 这套配置用于本机体验。请单独备份 `RESTFS_MASTER_KEY`，恢复原数据库时需要它来解密应用凭证。对外提供服务前，请按[部署指南](deploy/DEPLOY.md)配置 HTTPS 和访问地址。

## 界面预览

**同一个文件空间，在桌面和手机上查看。** 桌面端可以在网格与列表之间切换，手机端用底部导航进入文件、传输和应用页面。点击截图查看原图。

<table>
  <tr>
    <td width="73%" valign="top">
      <a href="docs/images/gallery.png"><picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/images/dark.png" />
        <img src="docs/images/gallery.png" width="100%" alt="桌面端文件空间，按类型筛选图片、音频、视频和文档" />
      </picture></a>
    </td>
    <td width="27%" valign="top">
      <a href="docs/images/phone.png"><img src="docs/images/phone.png" width="100%" alt="手机端文件空间，双列文件卡片与底部导航" /></a>
    </td>
  </tr>
</table>

[浅色模式](docs/images/gallery.png) · [深色模式](docs/images/dark.png) · [移动端](docs/images/phone.png)

<details>
<summary><strong>查看空间概览</strong> · 哪个应用占用最多？最近上传了多少文件？</summary>

概览页可切换近 7 天和 30 天的上传趋势，并按应用、存储位置和文件类型查看用量。

![RestFS 深色模式下的空间概览和存储分布](docs/images/stats.png)

</details>

## 接入应用

控制台使用项目自带的 JavaScript SDK 上传文件。你也可以在自己的页面上使用相同的上传、进度和续传能力。

| 使用环境 | 从示例开始 |
| --- | --- |
| 浏览器 | [选择文件、显示进度、恢复上传](examples/javascript/browser.ts) |
| Java 服务端 | [上传文件并生成 5 分钟有效的链接](examples/java/Upload.java) |
| Node.js 服务端 | [从本地路径上传文件](examples/javascript/node.mjs) |
| Postman 或其他语言 | [应用鉴权、上传、下载与缩略图](docs/development.md) |

应用密钥 `AppSecret` 只保存在业务后端。浏览器从你的后端获取临时上传凭证，然后直接把文件传给 RestFS。

**开发与运维**　[开发指南](docs/development.md) · [Kotlin SDK](restfs-sdk-kotlin/) · [JavaScript SDK](restfs-sdk-js/) · [Docker Compose](deploy/DEPLOY.md)

## 开源许可

RestFS 服务端、控制台、Kotlin SDK 和 JavaScript SDK 采用 [Apache License 2.0](LICENSE)。允许商业使用、修改和闭源集成。再分发时请附上许可证，保留适用的版权与归属声明，并在修改过的文件中注明改动。第三方依赖遵循各自的许可证。
