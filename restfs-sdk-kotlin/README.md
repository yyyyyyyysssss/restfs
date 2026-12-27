# RestFS Kotlin SDK

Kotlin Multiplatform 客户端，沿用 RestFS v1 的 APP、UPLOAD、DOWNLOAD 签名协议。服务端和客户端分别初始化，应用仅在可信后端保管 AppSecret。

下载遇到 S3 直连时只跟随一次 302，禁止从 HTTPS 降级到 HTTP。对象存储请求使用独立的平台客户端，仅转发 Range。自定义 RestFS HttpClient 的认证插件、默认请求头和专用网络配置不会传给对象存储。请确保直连域名能通过平台默认证书校验。

## 构建与接入

在仓库根目录使用 JDK 21 和 Gradle 8.10.2。SDK 独立构建，服务端仍用 Maven。

```shell
gradle -p restfs-sdk-kotlin jvmTest jvmJar
gradle -p restfs-sdk-kotlin publishToMavenLocal
```

在 macOS 上默认启用 iOS 真机和模拟器目标，使用 `iosSimulatorArm64Test` 编译并运行模拟器测试，或用 `compileKotlinIosArm64` 编译真机目标。其他系统可通过 `-PenableIos=true` 启用这些目标的配置。需要 iOS 的本地制品时请在 Mac 上发布到本地仓库。

在 Kotlin Multiplatform 项目的 `commonMain.dependencies` 中添加以下依赖（本地联调时可先执行 `publishToMavenLocal` 并在仓库配置中加入 `mavenLocal()`）：

```kotlin
implementation("io.github.yyyyyyyysssss:restfs-sdk-kotlin:0.1.0")
```

Android 复用 JVM 变体，使用 Java 17 字节码和 Android API 26 及以上的文件、时间 API。网络层统一使用 Ktor，JVM 和 Android 默认使用 OkHttp，iOS 使用 Darwin。纯 Java 项目使用 `io.github.yyyyyyyysssss:restfs-sdk-kotlin-jvm:0.1.0`，阻塞式调用入口为 [BlockingRestFsClient](../examples/java/Upload.java)。阻塞式 InputStream 上传会临时落盘，已有文件优先传 Path。

## 可信 JVM 后端

以下示例省略业务鉴权。用户、存储、桶、额度和可访问文件由业务服务确定。续签时先用登录用户和服务端记录核对 grantId、uploadId 及原授权范围。

```kotlin
import io.restfs.sdk.*

val backend = RestFsBackend(ClientConfig(endpoint), appId, appSecret)

// 在消息列表查询完成后批量本地签名，不发起 HTTP 签名请求。
val links = authorizedFileIds.associateWith { backend.signedUrl(LinkRequest(it), 1800) }
val thumb = backend.signedUrl(LinkRequest(fileId, ThumbnailSize.SMALL, ImageFormat.JPEG))

val grant = backend.createUploadGrant(
    subject = userId, space = "media",
    mode = approvedMode, maxSize = approvedBytes,
    grantId = previousGrantId, uploadId = approvedUploadId
)
```

调用 `backend.client.storages()` 查询可写的 `spaces` 和 `defaultSpace`。上传可传 `UploadOptions(space = "media")`，或配置 `ClientConfig(endpoint, defaultSpace = "media")`。不指定空间或传入 `space = "default"` 时使用当前应用默认位置。查重可调用 `client.check(checksum, size, space = "media")`。文件元数据中的 `space` 记录上传时的标识。凭证续签沿用原空间和用户身份，服务端根据已创建的分片任务定位文件。

首次签发时两个 ID 传 null。后端调用 `backend.client` 访问应用接口，APP Token 默认一小时有效，过期前 60 秒内的下一个请求会触发本地重签。应用退出时调用 `backend.close()`。

## 移动端与桌面端

下面的 `backendApi` 是业务侧适配器，回调分别返回 UploadGrant 和 SignedLink。有效期 expiresAt 使用 UTC ISO-8601 时间字符串。每个登录账户独立创建客户端，退出时关闭并丢弃实例。

```kotlin
val client = RestFsClient(
    ClientConfig(endpoint),
    uploadTokenProvider = { request -> backendApi.authorizeUpload(request) },
    signedUrlProvider = { key -> backendApi.authorizeDownload(key) }
)

// 在协程中优先使用消息列表附带的链接。
client.remember(LinkRequest(fileId), link)
client.download(fileId) { buffer, count -> sink.write(buffer, 0, count) }
val file = client.upload(bytes, "photo.jpg", UploadOptions(contentType = "image/jpeg"))
```

签名链接按文件、缩略图尺寸和格式区分，最多缓存 512 项。链接必须使用配置的 RestFS 地址。下载回调按顺序消费缓冲区，跨回调保留数据时需复制。授权过期时 SDK 合并同一凭证的并发刷新，认证失败最多刷新重试一次。权限拒绝不会循环重试。已开始写入的下载不会自动重放。

上传时，未指定的 `UploadRequest.visibility` 为 null，授权提供方应按业务策略确定可见性。显式指定的可见性必须与授权一致。使用 `RestFsBackend.createUploadGrant` 签发时可传入 `visibility`，省略时为 PRIVATE。旧版 Grant 未返回可见性时，SDK 会查询服务端授权范围。

## HTTP 配置

```kotlin
val config = ClientConfig(
    endpoint = endpoint,
    httpClient = sharedClient, // 可省略，由 SDK 创建默认客户端
    capabilitiesTtlMs = 300_000,
    onRetry = { e -> println("重试第 ${e.attempt} 次，错误码 ${e.code}，等待 ${e.delayMs} ms") }
)
```

外部注入的 Ktor 客户端由调用方关闭。SDK 复用其引擎，禁用自动重定向。请勿注入带有其他服务默认认证头的客户端。重试回调只提供方法、状态、错误码、次数与等待时间，不传递请求头或 URL。回调可能在不同协程中并发执行。

指定逻辑空间时实时查询能力。其他能力信息默认缓存 5 分钟，设为 0 可关闭。APP 模式支持 `client.capabilities(forceRefresh = true)`。Grant 模式按存储、桶、可见性区分缓存，仍逐次获取和校验授权。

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

使用 `kotlinx.serialization` 持久化断点。应用需在上传完成后清理断点，恢复时若原文件已删除，SDK 抛出错误码为 `FILE_DELETED` 的 `RestFsException`。

```kotlin
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

val json = Json.encodeToString(checkpoint)
val saved = Json.decodeFromString<UploadCheckpoint>(json)
```

JVM 可调用 `client.download(fileId, path, resumable = true)` 使用 .part 和 ETag 续传。跨端流式接口传 offset 和 etag 时，在 onStart 中仅对 206 追加，200 应截断旧文件。

## 验证

`jvmTest` 会启动隔离的 JVM 运行 Ktor MockEngine 契约测试。真实 RestFS 联调使用仓库根目录的 `tools/stage-sdk.ps1`，会在本地暂存 JVM 和 JS 制品，启动临时 H2 服务并验证跨 SDK 上传授权。
