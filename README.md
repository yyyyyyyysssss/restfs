<div align="center">

<img src="restfs-console/public/mark.svg" width="76" alt="RestFS Logo" />

# RestFS

**轻量、可自托管的多后端文件中心与直传网关**

统一管理本地磁盘、MinIO / S3、SMB、SFTP 与 WebDAV，自带 Web 控制台与多端 SDK，<br/>
让你的业务系统 5 分钟拥有安全直传、分片断点续传、秒传去重与按需缩略图能力。

[![License](https://img.shields.io/badge/License-Apache--2.0-blue.svg)](LICENSE)
[![Java](https://img.shields.io/badge/Java-21-orange.svg)](#技术栈与模块)
[![Storage](https://img.shields.io/badge/Storage-Local%20%7C%20S3%20%7C%20SMB%20%7C%20SFTP%20%7C%20WebDAV-0ea5e9.svg)](#核心特性)
[![Database](https://img.shields.io/badge/Database-SQLite%20%7C%20MySQL-10b981.svg)](#快速启动)

[核心特性](#核心特性) · [界面预览](#界面预览) · [工作原理](#工作原理) · [快速启动](#快速启动) · [SDK 与接入](#sdk-与接入) · [部署指南](deploy/DEPLOY.md)

<br/>

<img src="docs/images/console.gif" width="100%" alt="RestFS 控制台实录：上传图片、查看原图、生成限时分享链接与切换深色模式" />

<sub>控制台实录 · 拖拽上传 → 原图预览 → 限时分享链接 → 深浅主题切换</sub>

</div>

---

## 核心特性

| 能力 | 说明 |
| --- | --- |
| **多存储后端统一路由** | 内置本地磁盘存储，支持在控制台动态接入 **MinIO / S3 兼容存储、SMB、SFTP、WebDAV**，通过应用逻辑空间路由上传，按应用隔离托管目录。管理员可通过存储浏览器直接查看和操作物理文件。 |
| **[WebDAV 服务端](docs/webdav-server.md)** | 应用可选择关闭、只读或读写。使用 AppId 和 AppSecret 连接 HTTPS 入口 `/dav/` 或 `/dav/{space}/`，直接访问绑定目录中的物理文件。读写模式允许覆盖和递归删除共享文件，独立于 SDK 权限。 |
| **S3 直连下载** | 可按实例开启 302 预签名跳转，让客户端直接从对象存储下载原文件或播放视频。默认由 RestFS 代理。控制台可单独测试浏览器直连、跨域和 Range 读取。 |
| **SMB 网络共享** | 支持 SMB 2/3 自动发现共享、多选接入和手动指定共享，支持按偏移读取和并发分片写入，分片直接写入 NAS 临时文件，完成后在共享内改名，读回校验各分片后登记。 |
| **零中转安全直传** | `AppSecret` 仅留在业务后端；后端本地 HMAC 自签限时上传凭证（`UploadGrant`）与下载链接（`SignedLink`），客户端直连 RestFS 传输。 |
| **大文件分片与断点续传** | 支持多线程分片上传、暂停/恢复、刷新页面后按断点续传，以及基于 **SHA-256** 的秒传去重与完整性校验。 |
| **按需实时缩略图** | 上传一次原图即可按 `small` / `medium` / `large` 与目标格式动态生成缩略图，首次生成后自动缓存。 |
| **多应用隔离与配额** | 为不同业务分配独立 `AppId`，细粒度控制权限、默认可见性（公开/私有）、单文件大小上限与可用存储桶。 |
| **极简部署，按需扩展** | 单个一体化 Docker 镜像内置前端控制台与后端；**默认 SQLite 零配置单机启动**，切换 **MySQL** 即可多节点集群部署。 |

---

## 界面预览

同一套控制台同时适配桌面端与移动端，支持深浅色主题、网格/列表切换、文件筛选、传输队列与目录浏览器。

<table>
  <tr>
    <td width="73%" valign="top">
      <a href="docs/images/gallery.png"><picture>
        <source media="(prefers-color-scheme: dark)" srcset="docs/images/dark.png" />
        <img src="docs/images/gallery.png" width="100%" alt="RestFS 桌面端文件空间" />
      </picture></a>
    </td>
    <td width="27%" valign="top">
      <a href="docs/images/phone.png"><img src="docs/images/phone.png" width="100%" alt="RestFS 移动端文件空间" /></a>
    </td>
  </tr>
</table>

<details>
<summary><strong>展开查看空间概览与统计页</strong>（近 7/30 天上传趋势、按应用/存储/类型分布）</summary>
<br/>
<img src="docs/images/stats.png" width="100%" alt="RestFS 空间概览与存储分布" />
</details>

---

## 工作原理

业务后端只需完成用户鉴权并在本地签发短时令牌（零网络往返），大文件流量不经过业务服务器：

```mermaid
flowchart LR
    Client["客户端 (Web / App / Desktop)"]
    Backend["你的业务后端 (仅保管 AppSecret)"]
    RestFS["RestFS 服务 (校验签名 / 分片 / 缩略图)"]
    Storage["存储后端 (Local / S3 / SMB / SFTP / WebDAV)"]

    Client -- "1. 申请上传/下载授权" --> Backend
    Backend -- "2. 本地自签 Grant / SignedLink" --> Client
    Client -- "3. 携带凭证直传 / Range 播放" --> RestFS
    RestFS -- "4. 路由读写对象" --> Storage
```

---

## 快速启动

> 当前存储架构使用新的 `app_space` 表。本地文件存入所选目录下的 `app-<appId>/`，远程存储使用 `.restfs/app-<appId>/`。请使用新数据库和独立存储目录，启动时不会迁移旧数据。

默认以 **SQLite 单机模式** 一键启动（自动建表、初始化本地存储与登录令牌）：

```bash
git clone https://github.com/yyyyyyyysssss/restfs.git
cd restfs/deploy
docker compose up -d --build
```

1. 获取自动生成的控制台登录令牌：
   ```bash
   docker compose exec restfs cat /data/state/admin-token
   ```
2. 浏览器打开 [http://localhost:7378/console/](http://localhost:7378/console/)，输入令牌登录。
3. 需要多节点集群、接入外部 MySQL 或配置 HTTPS 反向代理，请参阅 **[部署指南](deploy/DEPLOY.md)**。

> [!IMPORTANT]
> 请妥善备份主密钥 `RESTFS_MASTER_KEY`（SQLite 模式下位于 `/data/state/master-key`），恢复数据库时需要它来解密应用与外部存储凭证。

---

## SDK 与接入

在控制台「应用 → 默认存储」中选择实例及目录或桶，上传时即可省略 `space`。需要分流时，在「多存储分流」添加 SDK 标识和目标。标识不参与目录路径。可在控制台将 `media` 从本地切换到 NAS，原文件仍按文件 ID 从原位置读取。已创建的分片任务也保留原位置。

- JavaScript 可调用 `client.upload(file, {space: 'media'})`。
- Kotlin 可传 `UploadOptions(space = "media")`。
- 业务后端签发上传凭证时可只指定 `space`，也可以使用应用默认值。详见[应用逻辑空间](docs/development.md#应用逻辑空间)。

提供官方 TypeScript / JavaScript 与 Kotlin Multiplatform（兼容纯 Java、Android、iOS）SDK：

| 模块 | 适用平台 | 说明与示例 |
| --- | --- | --- |
| [**restfs-sdk-js**](restfs-sdk-js/) | 浏览器 / Node.js | 分片上传、进度/暂停/续传、Node 端本地自签 · [浏览器示例](examples/javascript/browser.ts) · [Node 示例](examples/javascript/node.mjs) |
| [**restfs-sdk-kotlin**](restfs-sdk-kotlin/) | Kotlin / Java / Android / iOS | 协程客户端 + Java 阻塞封装 `BlockingRestFsClient` + 本地自签 `RestFsBackend` · [Java 示例](examples/java/Upload.java) |
| **HTTP API** | 任意语言 | 标准 RESTful 接口与 HMAC-SHA256 签名协议 · [开发与接口文档](docs/development.md) |

---

## 技术栈与模块

```text
restfs/
├── restfs-server/      # Java 21 + Spring Boot 4 + MyBatis-Plus（核心文件服务与多存储适配器）
├── restfs-console/     # React + TypeScript + Ant Design（内嵌式管理与文件控制台）
├── restfs-sdk-js/      # TypeScript / ESM SDK（浏览器 + Node.js）
├── restfs-sdk-kotlin/  # Kotlin Multiplatform SDK（JVM / Java / Android / iOS）
├── deploy/             # 一体化轻量 Dockerfile、Docker Compose、MySQL & SQLite 建表 SQL
└── docs/               # 架构与接口开发文档
```

## 开源许可

本项目采用 [Apache License 2.0](LICENSE) 开源许可，允许商业使用、修改与闭源集成。
