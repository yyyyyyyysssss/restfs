# @ys0921/restfs-sdk

[RestFS](https://github.com/yyyyyyyysssss/restfs) v1 JavaScript / TypeScript SDK，支持浏览器直传（分片、暂停、断点续传、SHA-256 秒传）与 Node.js 服务端本地签名。

## 安装

```bash
npm install @ys0921/restfs-sdk
```

要求 Node.js >= 20（浏览器端支持现代 ESM 与 Web Worker 环境）。

## 应用空间

可信服务端通过 `await client.storages()` 查看 `spaces` 和 `defaultSpace`。调用 `await client.upload(file, {space: 'media'})` 或配置 `defaultSpace`。省略目标时由 RestFS 使用应用默认空间。显式指定 `space: "default"` 也会使用当前应用默认位置。上传和查重只接受逻辑标识，例如 `client.check(checksum, size, "media")`。返回的文件元数据用 `space` 记录上传时的标识。

浏览器的 tokenProvider 会收到 request.space。业务后端应按用户权限确定目标空间，续签时沿用原 space、grantId、uploadId 和 subject。已创建的分片任务始终使用创建时的物理位置。

## 浏览器端上传

业务后端负责鉴权并签发临时 `UploadGrant`，浏览器直接将文件上传到 RestFS，无需暴露 `appSecret`。

```ts
import { RestFsClient } from '@ys0921/restfs-sdk';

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

### 上传进度与限速

`onProgress` 的 `uploadedBytes`、`speed` 和剩余时间用于界面估算。浏览器先报告已发送字节，SDK 在本地按空间的速率提示平滑显示，并在分片成功后校准。其他任务也会占用节点带宽，实际速度可能更低。只用 `confirmedBytes` 判断已确认的数据量，等待 `task.result` 成功后再使用文件。

低速下 SDK 默认缩小分片并减少并行请求。显式配置的 `partSize`、后端最小分片和最大分片数仍然生效。恢复时保持原会话的分片大小。传输请求依据限速提示延长超时，普通 API 超时不变。合并时仍会退避查询会话状态。

## Node.js 服务端（本地签名与直传）

使用 `@ys0921/restfs-sdk/node` 提供的 `NodeRestFsClient`，仅在可信后端保管 `appId` 和 `appSecret`。

```ts
import { NodeRestFsClient } from '@ys0921/restfs-sdk/node';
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
  space: 'media',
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
