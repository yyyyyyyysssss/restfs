<div align="center">

<picture>
  <source media="(prefers-color-scheme: dark)" srcset="docs/images/banner-dark.png" />
  <img src="docs/images/banner-light.png" width="100%" alt="RestFS — One API. Any Storage. One file API for local disk, NAS, and object storage." />
</picture>

[![License](https://img.shields.io/badge/License-Apache_2.0-6556ec)](LICENSE)
[![Docker Hub](https://img.shields.io/docker/v/ys0921/restfs?label=Docker%20Hub&color=1677e8&sort=semver)](https://hub.docker.com/r/ys0921/restfs)
[![GitHub Release](https://img.shields.io/github/v/release/yyyyyyyysssss/restfs?label=Release&color=087f76)](https://github.com/yyyyyyyysssss/restfs/releases)
[![SDK](https://img.shields.io/badge/SDK-TypeScript_%C2%B7_Kotlin-087f76)](#integrate-your-app)

[中文](README.md) · **English**

**RestFS is a self-hosted file service with a built-in Web Console, WebDAV server, and multi-platform SDKs.**<br/>
Your backend issues short-lived upload tokens; browsers and apps upload files directly to RestFS.

[Quick Start](#quick-start) · [Integrate Your App](#integrate-your-app) · [Supported Storage](#supported-storage) · [Mount via WebDAV](#mount-via-webdav) · [Developer Guide](docs/development.md) · [Deployment Guide](deploy/DEPLOY.md)

<picture>
  <source media="(prefers-reduced-motion: reduce) and (prefers-color-scheme: dark)" srcset="docs/images/dark.png" />
  <source media="(prefers-reduced-motion: reduce)" srcset="docs/images/gallery.png" />
  <img src="docs/images/console.gif" width="100%" alt="RestFS Console demo: drag-and-drop upload, grid and list views, image preview, app and storage management, overview metrics, and theme switching" />
</picture>

<sub>Drag & drop upload → Switch views → Preview images → Manage apps & storage → Monitor overview → Switch themes</sub>

</div>

<details>
<summary>View mobile interface</summary>

<p align="center">
  <a href="docs/images/phone.png"><img src="docs/images/phone.png" width="320" alt="RestFS mobile file space" /></a>
</p>

</details>

## Move from Local Disk to NAS Without Changing Upload Code

Suppose you are building an online course platform. Initially, videos are stored on your server's local disk. Later, disk space runs low and you want new videos stored on a NAS while students continue watching existing lessons seamlessly.

In RestFS, your app targets a logical space such as `media`. Your upload code stays identical before and after switching storage:

```ts
const video = await client.upload(file, { space: 'media' })
```

In the Web Console (**Apps → Storage Routing**), simply point `media` from the local directory to your NAS share.

| File state at switch time | After switching |
| --- | --- |
| New uploads | Written to the NAS |
| In-progress multipart uploads | Continue writing to the original local directory |
| Already published course videos | Still served seamlessly from local disk using the same file ID |

Switching targets does not migrate historical files—keep the original storage mounted and readable. If you only have one storage backend, select a default storage for your app and call `client.upload(file)` directly.

## What Problems Does RestFS Solve?

| Real-world problem | How RestFS handles it |
| --- | --- |
| Large file uploads saturate your API server bandwidth | Your backend signs short-lived tokens locally; file payloads stream directly to RestFS. |
| Network drops mid-upload and users have to start over | SDKs support chunked uploads, pause, and resume—re-selecting the same file continues from completed parts. |
| Duplicate assets uploaded repeatedly | Deduplication via SHA-256 + file size lets you reuse existing file IDs instantly. |
| Slow image galleries and broken video seeking | On-demand cached thumbnails and full HTTP Range support for smooth video scrubbing. |
| Need temporary sharing for private attachments | Generate time-limited signed download URLs while keeping the underlying file private. |
| Multiple apps sharing storage with different rules | Per-app credentials, allowed spaces, permissions, default visibility, quotas, and max file size limits. |

## Quick Start

RestFS uses SQLite and local disk out of the box—no external database or `.env` file required. Choose any of the three options below to start in under a minute:

### Option 1: Docker One-Liner (AMD64 & ARM64)

```bash
docker run -d --name restfs --restart unless-stopped \
  -p 127.0.0.1:7378:7378 \
  -v restfs_objects:/data/objects \
  -v restfs_state:/data/state \
  ys0921/restfs:latest

docker exec restfs cat /data/state/admin-token
```

### Option 2: Standalone Binary (No JDK Required — Windows & Linux)

Download the archive for your platform from [GitHub Releases](https://github.com/yyyyyyyysssss/restfs/releases/latest) (`windows-x64.zip`, `linux-x64.tar.gz`, or `linux-arm64.tar.gz`), extract it, and run:

- **Windows**: Double-click `restfs.exe` (or run `.\restfs.exe` in a terminal)
- **Linux**: Run `./bin/restfs`

On first launch, RestFS automatically initializes the SQLite database and prints the Console URL along with the `data/state/admin-token` path. To connect an external MySQL database, copy `config/restfs.env.example` to `config/restfs.env` and edit it.

### Option 3: Docker Compose

Requires Git, Docker Engine, and Docker Compose v2.20+. Pulls `ys0921/restfs:latest` by default (append `--build` to build locally from source).

```bash
git clone https://github.com/yyyyyyyysssss/restfs.git
cd restfs/deploy
docker compose up -d --wait --wait-timeout 180
docker compose exec restfs cat /data/state/admin-token
```

1. Open the [RestFS Console](http://localhost:7378/console/) and sign in with the printed admin token.
2. Go to **Apps**, create an app, and choose its default storage. Save the generated `AppId` and `AppSecret` for SDK integration.
3. Click the app card to open **Files**, drag in an image, preview it, and generate a time-limited share link.

> [!IMPORTANT]
> RestFS binds to localhost (`127.0.0.1`) by default. Always back up the master key separately (default path: `/data/state/master-key` in Docker or `data/state/master-key` in standalone mode)—it is required to decrypt stored app and storage credentials upon recovery.

[Custom Data Directories](deploy/DEPLOY.md#data) · [External MySQL](deploy/DEPLOY.md#mysql) · [HTTPS Reverse Proxy](deploy/DEPLOY.md#https) · [Multi-Node Cluster](deploy/DEPLOY.md#cluster) · [Backup & Restore](deploy/DEPLOY.md#backup)

## Integrate Your App

### Direct Upload from Browser & Mobile Apps

The client requests an upload token from your backend. Your backend checks user permissions, target space, and file size, then signs a short-lived token locally. **Your backend only handles authorization; file bytes go directly to RestFS.**

```mermaid
sequenceDiagram
    participant C as Browser / App
    participant B as Your Backend
    participant R as RestFS
    participant S as Storage
    C->>B: Request upload permission
    B-->>C: Return short-lived upload token
    C->>R: Upload file with token
    R->>S: Write to target storage space
    S-->>R: Write complete
    R-->>C: Return file ID
```

Keep `AppSecret` strictly on your trusted backend. See [examples/javascript/browser.ts](examples/javascript/browser.ts) for browser integration.

### Upload Your First File with Node.js

With Node.js 22 in the repository root:

```bash
npm ci
npm run build -w @ys0921/restfs-sdk
```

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

| Platform | SDK & Examples |
| --- | --- |
| JavaScript / TypeScript | [JS SDK](restfs-sdk-js/) · [Browser upload, pause & resume](examples/javascript/browser.ts) · [Node.js local upload](examples/javascript/node.mjs) |
| Java / Kotlin / Android / iOS | [Kotlin Multiplatform SDK](restfs-sdk-kotlin/) · [Java upload & timed download](examples/java/Upload.java) |
| Other languages | [HTTP API & Protocol Docs](docs/development.md) |

## Resource Governance for Multi-App Deployments

Set global node bandwidth limits under **Overview → Node Resources**, and configure per-app or per-storage upload/download throughput and concurrency caps. Storage capacity and file-count quotas are enforced across cluster nodes with space pre-reservation for multipart uploads. WebDAV can also be scoped to dedicated directories with fine-grained overwrite, copy, move, and delete policies.

## Supported Storage

| Backend | Details |
| --- | --- |
| Local Disk | Host directories or Docker volumes, ready out of the box. |
| S3 / MinIO | Bucket-based integration. Proxied by default, with optional presigned direct downloads per storage instance. |
| SMB | Connect to NAS or Windows SMB 2/3 shares, with built-in share discovery. |
| SFTP | Connect to remote directories over SSH File Transfer Protocol. |
| WebDAV | Mount an existing WebDAV server as a storage backend (root or subdirectory). |

In the Console, **Files** displays original filenames per app, while **Browser** shows the underlying physical directory/object layout.

## Mount via WebDAV

RestFS includes a built-in WebDAV server. To mount your storage in clients like RaiDrive, Finder, or Windows Explorer, enable WebDAV on an app—start with **read-only** and generate a dedicated WebDAV password.

| Client field | Value |
| --- | --- |
| URL | `https://files.example.com/dav/` (replace with your RestFS URL) |
| Specific space | `/dav/default/` or `/dav/media/` |
| Username | App's `AppId` |
| Password | Dedicated WebDAV password (or `AppSecret` if enabled) |

> [!WARNING]
> WebDAV operates directly on physical files in the mapped directory. Enabling write access allows clients to overwrite files and recursively delete folders. Test on a dedicated directory first and always use HTTPS in production.

## Contributing & License

[Local Development](docs/development.md) · [Java 21 / Spring Boot Server](restfs-server/) · [React / TypeScript Console](restfs-console/) · [Issue Tracker](https://github.com/yyyyyyyysssss/restfs/issues)

RestFS is open-source software licensed under the [Apache License 2.0](LICENSE).
