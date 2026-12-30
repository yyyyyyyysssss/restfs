<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/banner-dark.png" />
  <img src="docs/images/banner-light.png" width="100%" alt="RestFS — One API. Any Storage. 一套文件 API，接入本地磁盘、NAS 和对象存储。" />
</picture>

[![License](https://img.shields.io/badge/License-Apache_2.0-6556ec)](LICENSE)
[![Docker Hub](https://img.shields.io/docker/v/ys0921/restfs?label=Docker%20Hub&color=1677e8&sort=semver)](https://hub.docker.com/r/ys0921/restfs)
[![GitHub Release](https://img.shields.io/github/v/release/yyyyyyyysssss/restfs?label=Release&color=087f76)](https://github.com/yyyyyyyysssss/restfs/releases)
[![SDK](https://img.shields.io/badge/SDK-TypeScript_%C2%B7_Kotlin-087f76)](#接入应用)

**中文** · [English](README.en.md)

**RestFS 是一款可自托管的文件服务，内置 Web 控制台、WebDAV 服务端和多端 SDK。**<br/>
业务后端负责授权，浏览器或 App 把文件直接传给 RestFS。

[快速启动](#快速启动) · [接入应用](#接入应用) · [支持的存储](#支持的存储) · [挂载网络盘](#挂载网络盘) · [开发指南](docs/development.md) · [部署指南](deploy/DEPLOY.md)

<picture>
  <source media="(prefers-reduced-motion: reduce) and (prefers-color-scheme: dark)" srcset="docs/images/dark.png" />
  <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/gallery.png" />
  <img src="docs/images/console.gif" width="100%" alt="RestFS 控制台实录，拖放上传两个文件、切换网格和列表、打开图片预览、浏览应用与存储、查看概览并切换主题" />
</picture>

<sub>拖放上传　→　切换视图　→　预览图片　→　管理应用与存储　→　查看概览　→　切换主题</sub>

</div>

<details>
<summary>查看移动端界面</summary>

<p align="center">
  <a href="docs/images/phone.png"><img src="docs/images/phone.png" width="320" alt="RestFS 移动端文件空间" /></a>
</p>

</details>

## 从本地磁盘换到 NAS，上传代码不用改

假设你正在开发一个课程平台。起初，视频保存在服务器本地。后来磁盘快满了，你希望把新视频存到 NAS，学生还能照常观看以前的课程。

在 RestFS 里，应用可以用 `media` 这样的名字指定存储空间。切换前后，上传代码都一样。

```ts
const video = await client.upload(file, { space: 'media' })
```

在控制台的「应用 → 多存储分流」中，把 `media` 从本地目录改到 NAS 共享目录即可。

| 切换时的文件状态 | 切换后 |
| --- | --- |
| 新发起的上传 | 写入 NAS |
| 已经开始的分片上传 | 继续写入原来的本地目录 |
| 已发布的课程视频 | 仍可用原文件 ID 从本地读取 |

切换目标不会搬迁历史文件。请保留原存储和读取权限。只有一个存储位置时，选好应用的默认存储，直接调用 `client.upload(file)` 即可。[了解应用逻辑空间](docs/development.md#应用逻辑空间)

## RestFS 能解决什么问题？

| 开发和运维中的问题 | RestFS 的做法 |
| --- | --- |
| 大文件上传占满业务服务器带宽 | 后端本地签发短期凭证，文件流量直接进入 RestFS。 |
| 视频传到一半断网，刷新后又得重来 | SDK 支持分片、暂停和续传。刷新后重新选择原文件，可从已完成的分片继续。 |
| 同一份素材反复上传 | 用 SHA-256 和文件大小查重，命中后可复用已有文件 ID。 |
| 图片列表加载慢，视频拖动时要重新下载 | 按需生成并缓存缩略图，视频支持 HTTP Range 读取。 |
| 想临时分享一份私有附件 | 生成有时效的下载链接，原文件可保持私有。 |
| 多个项目共用存储，权限和上传限制不同 | 每个应用独立配置凭证、可用空间、操作权限、默认可见性和单文件大小上限。 |

## 快速启动

默认使用 SQLite 和本地磁盘，无需准备外部数据库或配置 `.env`。以下三种方式任选其一即可在 1 分钟内启动：

### 方式一：Docker 一行启动（支持 AMD64 / ARM64）

```bash
docker run -d --name restfs --restart unless-stopped \
  -p 127.0.0.1:7378:7378 \
  -v restfs_objects:/data/objects \
  -v restfs_state:/data/state \
  ys0921/restfs:latest

docker exec restfs cat /data/state/admin-token
```

### 方式二：免 JDK 单机便携包（Windows / Linux）

前往 [GitHub Releases](https://github.com/yyyyyyyysssss/restfs/releases/latest) 下载对应平台压缩包（`windows-x64.zip`、`linux-x64.tar.gz` 或 `linux-arm64.tar.gz`），解压后直接运行：

- **Windows**：双击 `restfs.exe`（或在终端执行 `.\restfs.exe`）
- **Linux**：执行 `./bin/restfs`

首次启动会自动初始化 SQLite 数据库并在终端打印控制台地址与 `data/state/admin-token` 路径。需要连接外部 MySQL 时，复制 `config/restfs.env.example` 为 `config/restfs.env` 修改即可。

### 方式三：Docker Compose

准备好 Git、Docker Engine 和 Docker Compose v2.20+，默认拉取 `ys0921/restfs:latest` 镜像（如需从源码本地构建，可追加 `--build`）。

```bash
git clone https://github.com/yyyyyyyysssss/restfs.git
cd restfs/deploy
docker compose up -d --wait --wait-timeout 180
docker compose exec restfs cat /data/state/admin-token
```

1. 打开 [RestFS 控制台](http://localhost:7378/console/)，用最后一条命令输出的管理员令牌登录。
2. 进入「应用」，创建一个应用并选择默认存储。要接入 SDK，请保存创建时显示的 `AppId` 和 `AppSecret`。
3. 点击应用卡片进入「文件」，拖入一张图片，打开预览，再生成一个限时分享链接。

> [!IMPORTANT]
> 默认只监听本机。请使用空数据库和独立数据目录。备份数据时，另行保管主密钥，默认位于 `/data/state/master-key`。恢复已保存的应用和存储凭证需要原主密钥。

[指定数据目录](deploy/DEPLOY.md#data) · [使用 MySQL](deploy/DEPLOY.md#mysql) · [配置 HTTPS](deploy/DEPLOY.md#https) · [部署多节点](deploy/DEPLOY.md#cluster) · [备份与恢复](deploy/DEPLOY.md#backup)

## 接入应用

### 浏览器和 App 直传

用户先向你的业务后端申请上传。后端校验用户权限、目标空间和文件大小后，在本地签发短期上传凭证。**业务后端只处理授权请求，文件内容直接传给 RestFS。**

```mermaid
sequenceDiagram
    participant C as 浏览器或 App
    participant B as 业务后端
    participant R as RestFS
    participant S as 存储
    C->>B: 申请上传
    B-->>C: 返回短期上传凭证
    C->>R: 携带凭证上传文件
    R->>S: 写入指定空间
    S-->>R: 写入完成
    R-->>C: 返回文件 ID
```

`AppSecret` 只保存在可信后端。[浏览器示例](examples/javascript/browser.ts) 中的 `/api/file/upload-token` 由你的业务后端提供，具体签发方式见[本地自签名](docs/development.md#本地自签名)。

### 用 Node.js 上传第一个文件

在可信的开发机上使用 Node.js 22，从仓库根目录构建 JS SDK。若刚执行完上面的启动命令，先用 `cd ..` 返回仓库根目录。

```bash
npm ci
npm run build -w @ys0921/restfs-sdk
```

在 Bash 中输入刚创建的应用凭证。以下示例向默认存储上传一个小文本文件，并输出文件 ID。

```bash
read -r -p 'AppId: ' RESTFS_APP_ID
read -rs -p 'AppSecret: ' RESTFS_APP_SECRET
echo
RESTFS_APP_ID="$RESTFS_APP_ID" RESTFS_APP_SECRET="$RESTFS_APP_SECRET" node --input-type=module <<'JS'
import { NodeRestFsClient } from '@ys0921/restfs-sdk/node'

const client = new NodeRestFsClient({
  endpoint: 'http://127.0.0.1:7378',
  appId: process.env.RESTFS_APP_ID,
  appSecret: process.env.RESTFS_APP_SECRET,
})

const file = new File(['Hello, RestFS!'], 'hello.txt', { type: 'text/plain' })
const stored = await client.upload(file)
console.log(stored.id)
JS
unset RESTFS_APP_ID RESTFS_APP_SECRET
```

回到控制台，刷新该应用的文件列表，就能看到 `hello.txt`。

| 平台 | SDK 与示例 |
| --- | --- |
| JavaScript / TypeScript | [JS SDK](restfs-sdk-js/) · [浏览器上传、暂停和续传](examples/javascript/browser.ts) · [Node.js 上传本地文件](examples/javascript/node.mjs) |
| Java / Kotlin / Android / iOS | [Kotlin Multiplatform SDK](restfs-sdk-kotlin/) · [Java 上传与限时下载](examples/java/Upload.java) |
| 其他语言 | [HTTP API](docs/development.md#http-api) · [断点续传](docs/development.md#上传重试与断点续传) · [缩略图](docs/development.md#缩略图) · [Range 读取](docs/development.md#http-字节范围) |

## 多个应用共用一套服务，怎么分配资源？

在「概览 → 节点资源」设置节点总带宽，在应用和存储卡片分别限制上传、下载和并发。应用的托管容量与文件数配额跨节点共享，分片上传会先预留空间。还可以为 WebDAV 设置专属目录，单独控制覆盖、复制、移动和删除。[查看配置与限制](deploy/DEPLOY.md#资源管控)

## 支持的存储

| 存储 | 接入方式 |
| --- | --- |
| 本地磁盘 | 使用服务器目录或容器挂载的数据卷，默认开箱可用。 |
| S3 / MinIO | 按桶接入。默认由 RestFS 代理下载，可按实例启用预签名直连下载，让客户端从对象存储读取文件。 |
| SMB | 连接 NAS 或 Windows 的 SMB 2/3 共享，支持发现和选择共享。 |
| SFTP | 通过 SSH 文件传输协议接入远程目录。 |
| WebDAV | 把已有的 WebDAV 服务作为存储后端，映射根目录或子目录。 |

控制台的**「文件」**按应用展示原始文件名，**「浏览器」**展示底层存储的实际目录和对象名。托管文件在 S3 中使用 `app-<appId>/<对象名>`，其余内置后端默认使用 `app-<appId>/<对象 ID 前两位>/<对象名>`。[查看存储配置与路径规则](docs/development.md#多-bucket-与存储实例)

## 挂载网络盘

RestFS 也可以作为 WebDAV 服务端。想用 RaiDrive 等客户端访问已接入的目录时，在「应用」里开启 WebDAV，先选择**只读**并生成独立密码。

| 客户端设置 | 填写内容 |
| --- | --- |
| 地址 | `https://files.example.com/dav/`，将域名换成你的服务地址 |
| 指定空间 | `/dav/default/`，或已配置的 `/dav/media/` |
| 用户名 | 应用的 `AppId` |
| 密码 | 独立 WebDAV 密码，也可在应用中选择使用 `AppSecret` |

> [!WARNING]
> WebDAV 访问的是绑定目录中的物理文件。开启读写后，客户端可以覆盖文件和递归删除目录。建议先用专用目录测试，并通过 HTTPS 连接。[配置与排障](deploy/DEPLOY.md#webdav)

## 参与开发

[本地开发](docs/development.md#本地开发) · [Java 21 / Spring Boot 服务端](restfs-server/) · [React / TypeScript 控制台](restfs-console/) · [生成首页素材](tools/showcase/) · [提交问题](https://github.com/yyyyyyyysssss/restfs/issues)

RestFS 采用 [Apache License 2.0](LICENSE) 开源。
