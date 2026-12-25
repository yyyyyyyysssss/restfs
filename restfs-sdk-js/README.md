# @restfs/sdk

[RestFS](https://github.com/yyyyyyyysssss/restfs) v1 JavaScript / TypeScript SDK，支持浏览器直传（分片、暂停、断点续传、SHA-256 秒传）与 Node.js 服务端本地签名。

## 安装

```bash
npm install @restfs/sdk
```

要求 Node.js >= 20（浏览器端支持现代 ESM 与 Web Worker 环境）。

## 浏览器端上传

业务后端负责鉴权并签发临时 `UploadGrant`，浏览器直接将文件上传到 RestFS，无需暴露 `appSecret`。

```ts
import { RestFsClient } from '@restfs/sdk';

const client = new RestFsClient({
  endpoint: 'https://files.example.com',
  checkpointNamespace: currentUserId,
  tokenProvider: async (request) => {
    const res = await fetch('/api/file/upload-token', {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      body: JSON.stringify(request),
    });
    if (!res.ok) throw new Error('Upload authorization failed');
    return res.json();
  },
});

const task = client.startUpload(file, {
  onProgress: (p) => console.log(p.phase, p.percent, p.speed),
});

// 支持暂停、继续、取消
// task.pause();
// task.resume();
// task.cancel();

const stored = await task.result;
console.log('fileId:', stored.id);
```

页面刷新后可恢复未完成的分片上传：

```ts
const pending = await client.listPendingUploads();
const stored = await client.resumeUpload(pending[0].uploadId, file);
```

## Node.js 服务端（本地签名与直传）

使用 `@restfs/sdk/node` 提供的 `NodeRestFsClient`，仅在可信后端保管 `appId` 和 `appSecret`。

```ts
import { NodeRestFsClient } from '@restfs/sdk/node';
import { openAsBlob } from 'node:fs';
import { basename } from 'node:path';

const client = new NodeRestFsClient({
  endpoint: process.env.RESTFS_ENDPOINT!,
  appId: process.env.RESTFS_APP_ID!,
  appSecret: process.env.RESTFS_APP_SECRET!,
});

// 1. 本地签发上传凭证（供前端直传）
const grant = client.createUploadGrant({
  subject: userId,
  bucket: 'restfs',
  storageId: 'LOCAL',
  mode: 'MULTIPART',
  maxSize: 100 * 1024 * 1024,
  expiresIn: 1800,
});

// 2. 本地生成限时下载/缩略图签名链接（零网络往返）
const downloadUrl = client.signedUrl(fileId, 1800);
const thumbUrl = client.signedUrl(fileId, 1800, 'medium', 'jpeg');

// 3. 服务端直接上传本地文件
const file = new File([await openAsBlob('./demo.mp4')], basename('./demo.mp4'));
const stored = await client.upload(file);
```

## 开源许可

[Apache-2.0](LICENSE)
