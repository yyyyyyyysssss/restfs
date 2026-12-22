# RestFS Kotlin SDK

Kotlin Multiplatform 客户端，沿用 RestFS v1 的 APP、UPLOAD、DOWNLOAD 签名协议。服务端和客户端分别初始化，IMTP 只在可信后端保管 AppSecret。

## 构建与接入

在仓库根目录使用 JDK 21 和 Gradle 8.10.2。SDK 独立构建，服务端仍用 Maven。

```shell
gradle -p restfs-sdk-kotlin jvmTest jvmJar
gradle -p restfs-sdk-kotlin publishToMavenLocal
```

在 macOS 上默认启用 iOS 真机和模拟器目标，使用 `iosSimulatorArm64Test` 编译并运行模拟器测试，或用 `compileKotlinIosArm64` 编译真机目标。其他系统可通过 `-PenableIos=true` 启用这些目标的配置。需要 iOS 的本地制品时请在 Mac 上发布到本地仓库。

IMTP Core 可在 Gradle 仓库配置中加入 `mavenLocal()`，并在 `commonMain.dependencies` 添加以下依赖。版本 0.1.0 用于本地构建，未公开发布。

```kotlin
implementation("io.restfs:restfs-sdk-kotlin:0.1.0")
```

Android 复用 JVM 变体，使用 Java 17 字节码和 Android API 26 及以上的文件、时间 API。iOS 使用 Ktor Darwin。纯 Java 项目使用 `io.restfs:restfs-sdk-kotlin-jvm:0.1.0`。从旧版 Java 迁移时，将 builder 改为 [BlockingRestFsClient](../examples/java/Upload.java)，数据类属性改用 getter。旧 API 不保证源码或二进制兼容。阻塞式 InputStream 上传会临时落盘，已有文件优先传 Path。

## 可信 JVM 后端

以下示例省略业务鉴权。用户、存储、桶、额度和可访问文件由业务服务确定。续签时先用登录用户和服务端记录核对 grantId、uploadId 及原授权范围。

```kotlin
import io.restfs.sdk.*

val backend = RestFsBackend(ClientConfig(endpoint), appId, appSecret)

// 在消息列表查询完成后批量本地签名，不发起 HTTP 签名请求。
val links = authorizedFileIds.associateWith { backend.signedUrl(LinkRequest(it), 1800) }
val thumb = backend.signedUrl(LinkRequest(fileId, ThumbnailSize.SMALL, ImageFormat.JPEG))

val grant = backend.createUploadGrant(
    subject = userId, bucket = "restfs", storageId = "LOCAL",
    mode = approvedMode, maxSize = approvedBytes,
    grantId = previousGrantId, uploadId = approvedUploadId
)
```

首次签发时两个 ID 传 null。后端调用 `backend.client` 访问应用接口，APP Token 默认一小时有效，过期前 60 秒内的下一个请求会触发本地重签。应用退出时调用 `backend.close()`。

## 移动端与桌面端

下面的 imtpApi 是业务侧适配器，回调分别返回 UploadGrant 和 SignedLink。有效期 expiresAt 使用 UTC ISO-8601 时间字符串。每个登录账户独立创建客户端，退出时关闭并丢弃实例。

```kotlin
val client = RestFsClient(
    ClientConfig(endpoint),
    uploadTokenProvider = { request -> imtpApi.authorizeUpload(request) },
    signedUrlProvider = { key -> imtpApi.authorizeDownload(key) }
)

// 在协程中优先使用消息列表附带的链接。
client.remember(LinkRequest(fileId), link)
client.download(fileId) { buffer, count -> sink.write(buffer, 0, count) }
val file = client.upload(bytes, "photo.jpg", UploadOptions(contentType = "image/jpeg"))
```

签名链接按文件、缩略图尺寸和格式区分，最多缓存 512 项。链接必须使用配置的 RestFS 地址。下载回调按顺序消费缓冲区，跨回调保留数据时需复制。授权过期时 SDK 合并同一凭证的并发刷新，认证失败最多刷新重试一次。权限拒绝不会循环重试。已开始写入的下载不会自动重放。

## 大文件与断点

JVM 使用 PathSource，iOS 使用 IosFileSource，也可实现 UploadSource 对接其他可随机读取的数据源。分片默认 8 MiB，每个文件并发 4 片，单个客户端最多同时传输 16 片。内存受限时调小 ClientConfig 的并发和分片大小。

```kotlin
val task = client.startUpload(scope, source, UploadOptions(
    onCheckpoint = { checkpoint -> saveCheckpoint(checkpoint) },
    onProgress = { progress -> showProgress(progress.percent) }
))
val file = task.result.await()
```

调用 `task.pause()` 停止派发新分片，`task.resume()` 继续，`task.cancel()` 尝试取消远端任务。保留断点时仅取消本地协程。进程重启后通过 `client.upload(source, checkpoint = saved)` 查询已传分片并恢复。断点仅包含请求信息和首尾采样指纹，需业务侧按账户和服务地址保存，不含 Token。源文件应保持不变。

JVM 可调用 `client.download(fileId, path, resumable = true)` 使用 .part 和 ETag 续传。跨端流式接口传 offset 和 etag 时，在 onStart 中仅对 206 追加，200 应截断旧文件。

## 验证

`jvmTest` 会启动隔离的 JVM 运行模拟 HTTP 测试。真实 RestFS 联调使用仓库根目录的 `tools/stage-sdk.ps1`，会在本地暂存 JVM 和 JS 制品，启动临时 H2 服务并验证跨 SDK 上传授权。
