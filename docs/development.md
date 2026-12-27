# RestFS 开发指南

[项目首页](../README.md) · [部署指南](../deploy/DEPLOY.md) · [Java 示例](../examples/java/Upload.java) · [浏览器示例](../examples/javascript/browser.ts) · [Node.js 示例](../examples/javascript/node.mjs)

以下命令在仓库根目录执行。只想体验上传和分享时，可以直接使用 [Docker Compose 快速启动](../README.md#快速启动)。

## 本地开发

1. 准备 JDK 21、Maven 3.9 和一个 MySQL 8 空库。需要运行控制台时再准备 Node.js 22。
2. 仅在根目录没有 `.env` 时复制 [.env.example](../.env.example) 为 `.env`。填写数据库连接，按下节生成主密钥和管理令牌。本地开发使用 MySQL 时，Spring Boot 默认执行内嵌建表 SQL。独立初始化脚本见 [mysql.sql](../deploy/sql/mysql.sql)。Docker 的 MySQL 模式默认由部署者手动建表。
3. 在 IDEA 中选择 `dev` Profile 后启动 `RestFsApplication`。默认的 `prod` 不加载开发用的 `.env`。
4. 控制台开发模式下执行 `npm ci` 和 `npm run dev`，访问 [本地控制台](http://localhost:5173/console/)。Vite 将 API 请求转发到 7378 端口。

也可以打包后运行内嵌控制台的服务端。

```shell
npm ci
npm run build
mvn -Pconsole verify
java -jar restfs-server/target/restfs-server-0.1.0-SNAPSHOT.jar --spring.profiles.active=dev
```

[健康检查](http://127.0.0.1:7378/actuator/health) · [内嵌控制台](http://localhost:7378/console/)

## 应用初始化

仅对全新环境生成密钥。将两条命令的输出分别保存到本机 `.env` 的 `RESTFS_MASTER_KEY` 和 `RESTFS_ADMIN_TOKEN`，重启服务。已有环境请沿用原主密钥，避免已保存的应用凭证无法解密。不要提交密钥。

```shell
java restfs-server/src/main/java/io/restfs/auth/AppSecrets.java --master
java restfs-server/src/main/java/io/restfs/auth/AppSecrets.java --admin-token
```

### 注册应用

打开控制台的「应用」页创建应用，也可以使用管理 API。管理令牌留空时无法登录或注册。

Postman 使用 `POST http://127.0.0.1:7378/api/v1/admin/apps`，在 Authorization → Bearer Token 中填入管理令牌，Body → raw → JSON。仅在本机或受信管理网络开放，远程调用使用 HTTPS。清空管理令牌并重启会同时关闭注册和控制台登录。

```json
{
  "appName": "Atlas",
  "permissions": ["UPLOAD", "READ", "GRANT", "SIGN", "CHECK"],
  "locations": [
    {"space": "default", "storageId": "LOCAL", "bucket": "restfs"},
    {"space": "media", "storageId": "LOCAL", "bucket": "restfs"}
  ],
  "defaultVisibility": "PRIVATE",
  "maxSize": 1073741824
}
```

### 应用逻辑空间

创建应用时，在「默认存储」中选择实例下的桶或目录。例如，选择生产 S3 实例的 restfs 桶后，业务端调用普通上传即可写入该桶。系统默认存储只在创建应用时预填，更改系统默认值不会批量修改应用。

需要按业务分流时，再展开「多存储分流」。每条规则填写 SDK 标识并选择存储目标。例如，将 media 指向 NAS 的电影目录，上传时传入 `space="media"`。标识只负责选路，不参与对象路径。多个标识可以指向同一个目标，查重按应用和物理目标执行。

- 每个应用必须保留一个 `default`，最多增加 63 条规则。标识在应用内唯一，匹配 `[a-z][a-z0-9_-]{0,63}`。省略 space 与显式传 default 等效。未知标识、已移除的规则或停用的目标都会导致新上传失败。
- 切换目标仅影响新上传。已有文件和分片会话保留原位置，应用凭文件 ID 读取和签名时仍须具备相应权限，实际存储也必须可用。移除原目标的所有绑定后，应用无法再向该目标上传、查重、导入或删除文件。管理员仍可按 ID 删除。
- 创建应用时省略 locations 会复制系统默认存储。没有系统默认存储时须显式指定。编辑时省略 locations 保留现有规则，传入列表时须包含 default。要禁止整个应用上传，可移除 UPLOAD、GRANT 和 PUBLIC 权限。
- 上传、查重和直传凭证仅支持可选的 space，业务端不传 storageId 或 bucket。业务后端应校验调用者能使用的标识。上传授权在创建任务时解析目标。续签沿用原 sub、jti、space 和 uploadId。撤销 UPLOAD 或停用应用可阻止继续提交分片。

请使用新数据库和独立存储目录。初始化脚本不会迁移旧表或搬运原有文件。`app_space` 保存应用到存储的路由。`upload_session.space_code` 和 `file_object.space_code` 记录上传时的标识，不依赖当前路由。外部引用文件的标识为空。

有系统默认存储时仅 `appName` 必填。省略其他字段时默认授予 `UPLOAD`、`READ`、`GRANT`、`SIGN` 和 `CHECK`。`DELETE`、`PUBLIC`、`MONITOR` 需要显式授权。传入 `permissions` 时仅授予列表中的权限。省略存储和大小配置时使用默认桶、默认存储后端及全局上传上限。显式指定的桶和存储类型必须已启用，大小单位为字节。每次成功请求都会创建一个独立应用，同名应用也会分配不同的 ID。

成功返回 `201 Created`，响应体包含 `appId` 和 `appSecret`。请立即保存，服务端不提供明文回查。业务后端和下文调试脚本均使用响应中的 `appId`。管理令牌不能调用文件接口，应用令牌不能注册应用。


表中保存 AES-256-GCM 密文，绑定 AppId。不要把主密钥交给应用，不要把密钥或 APP 凭证放进浏览器。多实例共享 MySQL，应用配置在各节点按需加载，`restfs.auth.app-cache-ttl` 默认 30 秒，设为 `0s` 可关闭缓存。禁用应用可将 `status` 改为 `DISABLED`，重新启用为 `ACTIVE`。已公开的文件仍可匿名读取。

应用权限、桶、后端以逗号分隔，空列表禁止访问。`max_size` 单位为字节，另受服务端大小上限约束。按实际需要缩减权限。

| 权限 | 用途 |
| --- | --- |
| UPLOAD | 普通上传和分片任务管理 |
| GRANT | 与 UPLOAD 一起使用，允许签发前端直传凭证 |
| READ | 元数据、原文件和缩略图读取 |
| SIGN | 与 READ 一起使用，允许签发及验证临时下载链接 |
| CHECK | 当前应用内按摘要查重 |
| DELETE | 删除当前应用文件 |
| PUBLIC | 允许显式授权公开上传 |
| MONITOR | 读取已暴露的管理指标 |

### 本地自签名

`Authorization: Bearer <JWT>`。无需访问 RestFS 换取 Token。固定使用 HS256，密钥为 AppSecret 做 Base64URL 解码后的 32 字节。头部仅包含 `alg=HS256`、`typ=JWT` 和 `kid=AppId`。载荷必须含 `iss=AppId`、`iat`、`exp`（Unix 秒）、`type` 和对应的 `aud`。请求缺少或使用无效凭证返回 401，权限不足或签名链接无效返回 403。其他应用的私有资源按 404 处理。

| type | aud | 最长有效期 | 用途 |
| --- | --- | --- | --- |
| APP | restfs-api | 1 小时 | 仅可信后端使用，可缓存到临近过期 |
| UPLOAD | restfs-upload | 1 小时 | 前端用同一凭证完成一次上传 |
| DOWNLOAD | restfs-download | 7 天 | 仅用于 GET 或 HEAD /api/v1/signed/{token} |

Java 示例使用 [AppTokens](../restfs-server/src/main/java/io/restfs/auth/AppTokens.java)。业务后端应先校验用户权限，自己确定逻辑空间、用户、额度、文件 ID 等签名参数。可使用任意兼容 JWT 库。

```java
String app = AppTokens.sign(appId, secret, AppTokens.Type.APP, 600, Map.of());
String upload = AppTokens.sign(appId, secret, AppTokens.Type.UPLOAD, 900, Map.of(
    "sub", "user-42", "jti", grantId, "mode", "MULTIPART",
    "space", "media", "maxSize", 10485760L));
String download = AppTokens.sign(appId, secret, AppTokens.Type.DOWNLOAD, 300,
    Map.of("sub", fileId, "scope", "*"));
```

- UPLOAD 必填 `sub`（业务用户）、`jti`（每次授权生成唯一随机 ID）、`mode`（SIMPLE 或 MULTIPART） 和 `maxSize`。可选 `space` 指定应用逻辑空间。可选 `contentType` 精确匹配声明的类型，不能用于证明文件内容。客户端请求须匹配授权范围。默认仅允许私有上传。凭证若明确允许 PUBLIC，应用也需要具备 PUBLIC 权限。上传凭证不能查重、下载或删除已发布文件。
- 直传以 AppId 和 jti 去重，忽略客户端自选的幂等键。相同请求重试返回原文件或原任务。创建成功后即使文件被删除，原有效凭证也不能再次上传。普通上传已占用授权后若写入失败，请重新授权。`upload_grant` 只在创建时写入，过期记录由保留期任务按索引分批清理。
- 分片续传时由业务后端确认用户与任务归属，复用原 `jti`、`sub` 和范围，增加 `uploadId` 并更新签发及过期时间。新凭证仅可操作该任务。APP 直接上传的幂等键按应用隔离。
- DOWNLOAD 的 `sub` 为文件 ID。`scope=*` 允许原文件和缩略图，限定小图可用 `SMALL` 或 `SMALL-JPEG`，并在链接上附加对应的 `?thumbnail=small` 或 `?thumbnail=small&format=jpg`。签名链接在有效期内可重复使用。
- 默认 `PRIVATE`。普通上传表单和分片创建 JSON 均支持 `visibility`。`PUBLIC` 仅允许匿名 GET/HEAD 文件内容及其缩略图，元数据和管理接口仍需凭证。

## 快速体验

本机 Postman 调试可在 PowerShell 中使用以下脚本。复制 `$token` 的值到 Authorization → Bearer Token。签名下载链接直接使用返回的 URL。

```powershell
$env:RESTFS_APP_SECRET = Read-Host 'AppSecret' -MaskInput  # PowerShell 7
$appId = Read-Host 'AppId'
$token = ./tools/New-AppToken.ps1 -AppId $appId
Remove-Item Env:RESTFS_APP_SECRET
$token  # 仅在本地可信终端查看，供 Postman 临时使用
$headers = @{ Authorization = "Bearer $token" }
```

以下 PowerShell 示例会向当前配置的数据库和存储写入文件。

```powershell
$api = 'http://127.0.0.1:7378/api/v1'
$file = curl.exe -fsS -H "Authorization: Bearer $token" -F "file=@README.md" "$api/files" | ConvertFrom-Json
Invoke-RestMethod -Headers $headers "$api/files/$($file.id)"
curl.exe -i -H "Authorization: Bearer $token" -H "Range: bytes=0-15" $file.contentUrl
$link = Invoke-RestMethod -Headers $headers -Method Post -Uri "$api/files/$($file.id)/signed-urls" -ContentType 'application/json' -Body '{"expiresIn":300}'
curl.exe -I $link.url
```

### 本地磁盘分片示例

以 5 字节文件演示乱序上传。S3 多片上传的非末片至少为 5 MiB。

```powershell
New-Item -ItemType Directory -Force -Path target | Out-Null
$task = Invoke-RestMethod -Headers $headers -Method Post -Uri "$api/uploads" -ContentType 'application/json' -Body '{"filename":"sample.txt","contentType":"text/plain","totalSize":5,"partSize":3}'
$path = "$api/uploads/$($task.uploadId)"
[IO.File]::WriteAllBytes("$PWD/target/part-2", [Text.Encoding]::ASCII.GetBytes('de'))
[IO.File]::WriteAllBytes("$PWD/target/part-1", [Text.Encoding]::ASCII.GetBytes('abc'))
curl.exe -fsS -H "Authorization: Bearer $token" -X PUT -F "file=@target/part-2" "$path/parts/2"
Invoke-RestMethod -Headers $headers $path
curl.exe -fsS -H "Authorization: Bearer $token" -X PUT -F "file=@target/part-1" "$path/parts/1"
do {
    Start-Sleep -Milliseconds 300
    $progress = Invoke-RestMethod -Headers $headers $path
} while ($progress.status -in 'UPLOADING','MERGING','RECOVERING')
if ($progress.status -ne 'COMPLETED') { throw "Upload failed $($progress.errorCode)" }
$stored = $progress.file
curl.exe -fsS -H "Authorization: Bearer $token" $stored.contentUrl
```

## 多 Bucket 与存储实例

实例 ID 区分大小写。`GET /api/v1/storages` 返回可用的逻辑空间和物理实例。普通上传、分片上传、查重和上传授权均可省略目标。显式指定存储实例时仍须满足应用授权。

在 Console「存储」中新建实例，填写实例名称和连接参数即可。保存时验证连接，由服务端自动生成并返回稳定的 `storageId`。编辑时保留该标识和版本号，改名不会改变文件位置或应用绑定。每个实例可以包含一个或多个存储空间，首项为默认空间。移除空间或更改目录映射前必须解除应用关联并清理相关文件和上传记录。修改连接地址或根目录不会迁移文件。禁用当前系统默认实例会同时清除默认标记，删除前必须解除应用关联并清理文件和任务记录。Local 数据目录由服务端决定。

- S3 需要预建桶和 HeadBucket 权限，MinIO 通常使用 Path Style。浏览还需要 ListBucket。
- S3 下载默认使用 `downloadMode=PROXY`。在控制台选择“302 直连对象存储”启用 `REDIRECT`。可填写独立的 `publicEndpoint`，留空使用存储 Endpoint。签名使用该地址及实例的 Region、Path Style 和凭证。建议使用独立的 HTTPS 域名，配置了主机白名单时需同时允许内外网地址。连接测试验证后端桶访问，客户端还需能访问签名地址。
- “测试直连”可在保存配置前独立运行。服务端在第一个桶的 `.restfs-probe/` 下写入 32 字节随机对象，浏览器通过签名 URL 请求第 2～9 个字节，核对 206、Content-Range、ETag、长度和内容。成功或失败都会请求删除测试对象。需要写入、读取和删除权限，版本桶还需允许删除指定版本。页面关闭后服务端会尝试清理，建议为该前缀配置生命周期规则以覆盖意外停机。
- 直连只用于已授权的托管原文件 GET 和单段 Range。附件强制下载，内联预览仅允许常用图片、音频和视频格式。外部引用、HTML、SVG、PDF 和未知格式的预览保留代理保护。HEAD、条件请求、多段 Range 及缩略图仍由 RestFS 处理。`presignExpireSeconds` 默认 900，范围 1～604800 秒。通过 SignedLink 访问时，直连有效期受原链接剩余时间限制，不足一秒时走代理。预签名 URL 在有效期内可重复使用，撤销 RestFS 权限不能立即收回已签发的地址。过期后重新从 RestFS 请求，勿长期缓存跳转目标。
- 对象存储需支持 S3 签名和响应头覆盖。浏览器跨域读取时在桶上允许客户端来源、GET 和 Range，并暴露 Content-Range、ETag 等所需响应头。302 后的数据传输不计入 RestFS 下载流量，传输失败时客户端需重新发起请求。旧版不跟随 302 的 SDK 请先升级或保持代理。
- JS SDK 对原文件 GET 加上 `redirect=manual`。若可直连，RestFS 返回 `204` 和 `Location`，避免浏览器隐藏手动 302 的响应头。代理下载仍为 200 或 206。SDK 仅跟随一跳，保留 Range，去掉 RestFS 凭证，拒绝 HTTPS 降级。浏览器使用直连前请先升级服务端，跨域反代须向浏览器暴露 Location。普通链接继续返回 302。
- `previewCacheSeconds` 默认 0，范围 0～604800 秒。正值启用私有预览缓存，响应使用 `private, must-revalidate` 和绝对 Expires，过期时间取配置与当前签名期限的较早者。附件和跳转响应始终请求禁用缓存。对象存储对 206 的响应头覆盖支持可能不同，请在实际端点检查。
- SMB 使用 SMB 2/3。新实例 `signingRequired` 默认 false，按服务端要求协商签名。旧实例未记录此选项时保持强制签名。填写主机、端口（默认 445）、用户名、密码及可选域。共享名可留空。
- 留空时点击“获取共享列表”，或直接点击“测试连接”自动枚举。控制台通过 `POST /api/v1/admin/storages/smb-shares` 使用当前凭据，经 `IPC$` 和 `srvsvc` 查询可见磁盘共享，过滤隐藏共享、打印机和系统共享。勾选 1～32 个共享后验证并保存，每个共享对应一个空间。根目录应用于每个选中的共享。枚举不代表有访问权限，保存时会连接每个共享。重启和重连使用已保存的选择，不会自动接入新增共享。
- 若 NAS 禁止枚举、需要隐藏共享，或要将一个共享内的多个子目录映射为空间，请手动填写共享名。例如 `//nas/media/photos` 对应主机 `nas`、共享名 `media`、根目录 `/photos`。根目录须已存在，`/` 表示共享根目录。使用具有列目录、读写、改名和删除权限的专用账户，不支持访客、DFS 或重解析点。建议仅在受信任的内网或 VPN 中使用。
- 每个 SMB 实例最多同时执行 16 个操作，读取流持有名额直到关闭，排队和等待建连共用 15 秒预算。同一共享的并发请求复用连接，各共享共用实例的并发上限。重连时只有一个请求发起建连。共享失效后优先复用空闲的可用会话。旧会话在最后一个使用者释放后清理。连接类故障下，探测、元数据查询、目录浏览和打开文件最多重试一次。读取中断允许恢复一次，仅在文件索引非零且索引、大小、创建时间、最后写入时间和变更时间都一致时继续。无法确认时中止读取。写入及改名不自动重放。
- SMB 托管分片按 `(分片号 - 1) × 标准分片大小` 并发写入共享上的同一份 `.upload` 文件，允许乱序和断点续传。所有分片确认后独占打开、检查长度、同目录改名。无需 RestFS 分片暂存目录或二次上传。HTTP multipart 解析仍可能使用临时磁盘。登记前顺序读回一次，逐片核对 SHA-256 并计算整文件摘要。登记失败后按原对象键恢复，重新校验。
- SMB、S3 外部引用下载时重新查询大小和版本，并按版本读取。SMB 缺少文件索引时不发送 ETag，也不按旧 If-Range 续传。
- 更换存储的物理位置请新建实例。仅允许已停用且没有引用的实例修改位置。SMB 共享可能按账号映射主目录，因此更换用户名或域也按更换位置处理。可直接更新密码。
- SFTP 需要已存在的根目录、密码和可信 SHA256 主机指纹。可直接使用根目录，或将根目录下的多个子目录分别设为存储空间。
- 独立 Local 实例可以使用自己的根目录或一级子目录。系统内置 Local 的根目录还包含暂存和其他实例的数据，只能选择子目录。Local、SMB 和 SFTP 子目录支持中文和空格，不能填写绝对路径或多级路径。
- 业务应用使用逻辑空间标识 `space`。管理端用 `storageId` 和 `bucket` 指定物理位置。S3 的 bucket 指真实桶，Local、SMB、SFTP 和 WebDAV 通过 `folders` 映射到物理目录。SMB 未指定 share 时映射到共享名。独立目录实例可配置一个空映射表示根目录。
- WebDAV 根据服务端的认证挑战自动选择 Digest 或 Basic，两者均可用时优先 Digest。建议使用 HTTPS。填写完整根目录 URL，浏览器从该地址开始浏览。可使用根目录或映射多个子目录。分片在本地暂存，合并时顺序流式 PUT。目录响应以流式 XML 解析。
- 存储快照由 `restfs.storage.refresh-enabled` 控制定时同步，MySQL 默认开启，SQLite 默认关闭。`restfs.storage.refresh-interval` 默认 30 秒。节点检查实例 ID、版本、启用状态和默认标记，复用未变的客户端，不在文件读写时额外查询配置。
- 托管上传（应用、SDK 和常规上传入口）将随机对象 ID 与原始文件的安全后缀组合，支持 .tar.gz 等复合后缀。没有可用后缀时按常见 MIME 类型补全，未知类型允许无后缀。文件 ID 和原始名称独立保存。托管文件默认使用一级分片 `app-<appId>/<对象 ID 前两位>/<对象名>`，S3 直接使用 `app-<appId>/<对象名>`。新存储可覆盖 `StorageProvider.managedLayout()`，返回 `ManagedLayout.FLAT` 或 `new ManagedLayout(n)` 指定目录层数，每层使用两位。已写入数据的存储变更布局需要另行迁移。管理员可以在存储浏览器中直接访问该目录，看到真实的目录和文件名。
- 控制台通过 `GET /api/v1/admin/storages/{id}/objects?bucket=...&path=...&limit=100` 读取目录。每页 1～100 条，默认 100。将响应的 `next` 原样作为下一次请求的 `cursor` 参数并进行 URL 编码，未返回有效游标时结束。手动刷新传 `refresh=true`。
- S3 使用原生分页。Local、SMB、SFTP、WebDAV 首次请求扫描整个目录，按名称排序，在当前节点缓存 60 秒。每个节点的目录缓存总权重为 64 MiB，单目录元数据估算超过 16 MiB 时只保留本页及一条后续记录，翻页会再次扫描。写入和配置修改会清理本节点相关缓存，外部修改和其他节点的写入可通过手动刷新查看。
- 存储浏览器的“上传到此处”按原名写入当前目录，重名跳过，不自动入库。管理员接口为 `PUT /api/v1/admin/storages/{id}/objects?bucket=...&path=...&name=...`，需要控制台会话和 CSRF 请求头。path 是相对目录，根目录传空字符串，name 是单个文件名。请求体为原始文件字节，须提供 Content-Length，受 RESTFS_MAX_SIZE 和存储端单次写入上限限制。控制台对超过 8 MiB 的文件进行 SHA-256 校验并按 8 MiB 分片上传，传入 offset、total、checksum。中间请求返回 202 和 Upload-Offset，最后返回 201。中断后在同一位置重新选择相同文件可继续上传。Server 在本地数据目录的 .direct 中暂存内容，按小时清理超过 24 小时未更新的临时文件。应预留完整文件的暂存空间，Server 到存储端仍为单次写入。
- 在「文件」「传输」拖入目录时，文件平铺上传到当前应用。在「浏览器」拖入目录会保留相对路径，空文件夹不会上传。头像菜单可选择重名处理方式，默认跳过。选择覆盖需确认，仅本次页面会话有效。覆盖会直接更改物理内容。
- 切换应用只影响接下来发起的上传。工作区选择属于管理员界面的操作上下文，存储浏览器仍是全局管理功能。
- 存储浏览器仅按需请求目录。引用导入不复制文件，按原路径创建私有文件记录，在“文件”页删除引用记录会保留原件。存储浏览器按物理路径执行重命名、覆盖和删除，不检查或更新文件记录。操作托管文件、缩略图、分片临时文件或已引用的原件，可能导致应用无法读取文件或完成上传。需要同时清理托管文件记录及缩略图时，请在「文件」中按文件 ID 删除。引用文件不生成缩略图，不跟踪外部变更。原件移动或变化后请重新导入。

管理接口均位于 `/api/v1/admin`，使用 Console 会话，写请求携带 X-RestFS-CSRF。GET /storages 返回脱敏列表，POST /storages/test 测试，POST /storages 新增或编辑。编辑提交当前 version，POST /storages/{id}/{enable|disable|default|clear-default|delete}?version=... 修改实例状态。GET /storages/{id}/objects 支持 bucket、path、cursor，子路径 /content 提供预览或下载，POST /import 接收 appId、bucket、path。

## HTTP API

所有路径以 `/api/v1` 开头。文件 ID 和上传任务 ID 均为 22 位、区分大小写的 Base64URL 字符串。请按原样保存和传递。数据库内部通过自增 BIGINT 主键关联，存储对象键独立生成，使用 32 位小写十六进制。JSON 直接返回资源，文件内容直接返回字节流。文件元数据包含 id、space、filename、contentType、size、etag、checksumAlgorithm、checksum、createdAt、contentUrl。时间使用 UTC，大小以字节计。

| 方法与相对路径 | 行为 |
| --- | --- |
| GET /storages | 返回 defaultSpace 和 spaces |
| GET /upload-capabilities | 返回 maxFileSize、maxSimpleUploadSize、maxPartSize、maxParts、checksumAlgorithms 和 spaces 中每条路由的 space、minPartSize（字节）、uploadRateLimit（字节/秒）及 maxParallelUploads（并发请求数）。后两项取节点、应用和存储的有效上限，0 表示未配置。单片任务不受最小分片限制 |
| POST /files | multipart 字段 file，可选表单字段 space，返回 201 和文件元数据 |
| GET /files/{id} | 获取元数据 |
| GET 或 HEAD /files/{id}/content | GET 支持单段及多段字节范围和条件请求，HEAD 返回完整表示的响应头。附加 ?download=true 强制下载 |
| POST /files/check | JSON 传 checksum（小写 SHA-256 十六进制）、size 和可选 space，返回 found 和 fileId |
| POST /files/{id}/signed-urls | JSON 传 expiresIn（1 到 604800 秒）和可选的 thumbnail、format，返回 201、url 和 expiresAt |
| GET /signed/{token} | 访问临时链接，响应禁用缓存 |
| DELETE /files/{id} | 幂等删除，返回 204 |
| POST /uploads | JSON 传 filename、totalSize、partSize 和可选 contentType、space、checksum。totalSize 和 partSize 均须为正，空文件走普通上传。返回 201、uploadId 和进度，服务端计算总片数 |
| PUT /uploads/{id}/parts/{number} | multipart 字段 file，序号从 1 开始，支持请求头 X-Part-SHA256。成功只确认本片已持久化，返回 partNumber、checksum 和 etag |
| GET /uploads/{id} | 返回 filename、contentType、space、partSize、checksum（预期整文件摘要）、status、errorCode、totalParts、totalSize、uploadedBytes、uploadedParts、expiresAt、fileId 和 file。完成后 file 与普通上传的返回结构一致，直接使用 file.contentUrl |
| POST /uploads/{id}/complete | 显式尝试同步完成或获取已完成的元数据。已有合并进行时返回 409，客户端可查询进度 |
| DELETE /uploads/{id} | 取消未完成任务并清理分片，重复取消返回 204。合并中或已完成返回 409 |

错误使用 HTTP 状态码，常规错误体为 `{"code":"CONFLICT","message":"Upload is incomplete"}`。参数错误 400，签名无效或过期 403，资源不存在 404，状态冲突 409，超出大小限制 413，前置条件失败 412，无法满足的范围 416（带 Content-Range），存储或数据库暂不可用 503。

### 上传重试与断点续传

- 普通上传和创建任务均可带 `Idempotency-Key`。每个逻辑请求生成独立的随机值，限 1 到 128 个非空格可打印 ASCII 字符。同一接口的键在实例共享的数据库中全局唯一，文件删除或任务记录清理后不再保留。重试时复用原键和原请求。未传键的普通上传重试可能产生新文件。
- 重放成功返回原 ID。相同键搭配不同参数或文件内容返回 409 `IDEMPOTENCY_CONFLICT`。普通上传尚未就绪时返回 409 `UPLOAD_IN_PROGRESS`，可退避重试。普通上传可用 `X-Checksum-SHA256` 校验整文件。
- 所有 SHA-256 均使用 64 位小写十六进制。分片 PUT 带 `X-Part-SHA256` 时，SMB 在写入共享前验证摘要，其他后端边写边校验，失败不累计进度，按原摘要重传正确数据。已登记的编号不能更换摘要。如果声明的摘要本身有误，请取消并重建任务。
- 创建分片任务传 `checksum` 可启用整文件校验。合并后校验通过才发布，摘要不符返回任务状态 `FAILED` 和 `CHECKSUM_MISMATCH`，可取消清理。省略该字段时，服务端无法判断不同编号是否来自同一源文件。SDK 应保存 uploadId 和源文件指纹，恢复时先验证文件未变化。
- 进度里的 uploadedParts 是已确认的编号列表。按 partSize 和从 1 开始的编号计算偏移，只补传缺片。全部提交后轮询进度，遇到 MERGING 或 RECOVERING 退避等待，看到 COMPLETED 后从 file.contentUrl 取得稳定地址。私有文件仍需应用读取权限，浏览器可向业务后端申请签名链接。顶层 fileId 保留兼容，等于 file.id。FAILED、EXPIRED、ABORTED 应停止上传。任务完成后文件被删除时 file 和 fileId 为空。

### 缩略图

上传、分片完成和文件查询不再返回 width、height。上传完成时无需回读图片头。首次请求默认格式时按内容识别文件类型，生成缩略图时再读取尺寸和方向。

业务只需保存原始 contentUrl。GET 和 HEAD 共用原地址，示例使用浏览器的 URL API 保留已有查询参数。

```js
const preview = new URL(file.contentUrl, location.origin)
preview.searchParams.set("thumbnail", "medium")
image.src = preview.href
```

| 参数 | 最长边 |
| --- | --- |
| 无 thumbnail | 原文件，字节不变 |
| thumbnail=small | 128 px |
| thumbnail=medium | 320 px |
| thumbnail=large | 800 px |

缩略图等比缩小，不放大。默认按文件内容识别格式，JPEG（读取 EXIF 方向）、PNG、BMP、TIFF、WBMP 保留格式，GIF 按原有规则取首帧输出 PNG。多帧图片仅读取第一帧。缩略图会重新编码，原文件保持不变。

`GET /api/v1/files/{id}/content?thumbnail=small&format=jpg` 将缩略图输出为 JPEG。可选 `format` 使用 JDK 21 ImageIO，支持 `jpeg`（`jpg`）、`png`、`gif`（静态）、`bmp`、`tiff`（`tif`）、`wbmp`（黑白二值）。JPEG、BMP 和 WBMP 用白色填充透明区域。规格和格式忽略大小写，参数重复、空值、未知值（如 webp）或单独使用 format 均返回 400。

无法解码返回 415。原图超过 32 MiB、4000 万像素或单边 32768 像素时缩略图请求返回 413，不影响原文件下载。每个实例同时最多生成两张，繁忙时返回 503，可稍后重试。

首次访问时生成，缓存在原存储后端同一 Bucket，按尺寸和实际输出格式区分，例如 `.thumb-128.jpg` 和 `.thumb-128.png`。别名和默认请求命中同一输出格式时共享缓存。单实例合并同规格同格式的并发生成，多实例首次请求可能重复计算。删除原文件时一并清理，失败沿用 DELETING 重试。缩略图有独立 ETag，Range 针对返回的缩略图字节，支持 download=true。

原图签名链接可追加 thumbnail 和可选的 format。只分享小图时，向 `POST /api/v1/files/{id}/signed-urls` 提交 `{"expiresIn":300,"thumbnail":"small"}`，使用返回的完整 URL。限定格式时可提交 `{"expiresIn":300,"thumbnail":"small","format":"jpeg"}`。缩略图签名绑定规格和所选格式，去掉规格、添加未签发的格式或更改格式会返回 403。普通下载与签名签发均受应用权限控制。

删除图片时，只匹配原图键对应的已知尺寸和格式，保留同前缀的其他文件。本地和 SFTP 读取原图所在目录，SFTP 在一次连接借用内完成清理。S3 按原图键加 `.thumb-` 前缀列举，存在缩略图时与原图一起批量删除，否则仅删除原图。批量响应中任一对象失败都会保留 DELETING 状态。

建议 S3 允许 ListBucket，SFTP 允许读取目录。缺少列举权限时，为避免遗漏历史缩略图，S3 会将全部候选键和原图一起批量删除，SFTP 会逐个尝试删除候选键。不支持批量删除的 S3 端点返回 405 或 501 时退回逐个删除。

### HTTP 字节范围

普通下载和签名下载使用相同的范围处理逻辑。例如从文件开头取 16 字节，同时取最后 8 字节：

```powershell
curl.exe -i -H "Authorization: Bearer $token" -H "Range: bytes=0-15,-8" $file.contentUrl
```

- 支持闭区间（`0-15`）、开放区间（`100-`）、后缀（`-8`）及其组合。位置从 0 开始，结束位置包含在内。超过文件末尾的结束位置会被截断。
- 忽略集合中越界的不可满足项，重叠或重复区间合并。剩一个区间时返回单段 206 和顶层 Content-Range。剩多个区间时按请求顺序返回 206 和 `multipart/byteranges`，每段有独立的 Content-Type 和 Content-Range，总 Content-Length 包括边界及分段头。
- 每次请求最多接受 100 个非空区间。格式错误、超过上限或没有任何可满足区间时返回 416 和 `Content-Range: bytes */文件大小`。未知单位忽略，HEAD 忽略 Range。
- 先判断 If-Match、If-Unmodified-Since、If-None-Match 和 If-Modified-Since，可能直接返回 412 或 304。If-Range 须匹配强 ETag 或与 Last-Modified 精确匹配的 HTTP 日期，否则返回完整内容和 200。
- 本地、SMB、SFTP 和 S3 均逐段读取。S3 每个输出区间发起一次范围读取，连续数据优先请求单段。

## 上传与摘要

| 上传方式 | 存储行为 | 完整文件 SHA-256 |
| --- | --- | --- |
| 普通上传 | 本地、SMB 和 SFTP 在同目录写入临时文件后重命名，S3 调用 PutObject | 写入时同步计算，SDK 重试重新计算 |
| 单片任务 | 沿用分片状态机 | 复用已校验的分片摘要 |
| 本地和 SFTP 多片 | 按序合并 | 合并写入时同步计算 |
| SMB 分片及恢复 | 改名后读回，逐片比对摘要，全部通过后登记 | 同次读取计算整文件 SHA-256 |
| S3 多片或恢复时对象已存在且缺少摘要 | 校验对象大小后登记 | 提供 checksum 时在发布前读回验证，否则后台补算 |

普通上传不创建 upload_session 或 upload_part 记录。写入前预登记一条 WRITING 文件记录，成功后改为 READY。失败时转为 DISCARDING 并清理临时和最终对象。维护任务重试清理失败的记录，回收超出 restfs.upload.expiration 的 WRITING 记录。关闭清理任务后不会自动回收。

文件可用但摘要尚未就绪时，checksum 为空，下载、签名和缩略图仍可用。查重只匹配已经有摘要的文件，期间可能出现重复上传。通过 GET /api/v1/files/{id} 可查询最新摘要。未声明分片摘要时，服务端会预读分片以检查重复提交。S3、SMB 多片完整摘要需要额外读取一次对象，存储端可能产生读取和流量费用。

### Actuator 与 Micrometer

默认开放健康检查及存活、就绪探针。业务应用读取指标需有 MONITOR 权限，Prometheus 还可使用独立的 RESTFS_METRICS_TOKEN。本机调试可在 `.env` 中设置 `RESTFS_ACTUATOR_EXPOSURE=health,metrics` 并重启。指标与业务 API 使用同一端口，部署时限制管理端点的访问范围。无需另装指标服务即可查看当前实例的聚合数据。

```powershell
$metrics = "http://127.0.0.1:7378/actuator/metrics"
Invoke-RestMethod -Headers $headers $metrics
Invoke-RestMethod -Headers $headers "$metrics/http.server.requests?tag=uri:/api/v1/files&tag=method:POST"
Invoke-RestMethod -Headers $headers "$metrics/restfs.storage.upload?tag=storage:S3"
Invoke-RestMethod -Headers $headers "$metrics/restfs.upload.bytes"
```

Spring Boot 自动采集 HTTP 请求、JVM 和连接池指标。下列业务指标在首次发生相应操作后出现。耗时指标使用 Micrometer Observation，按 `storage` 和 `error` 聚合，成功时 error 为 none。请求整体失败看 HTTP 状态，例如存储写入成功后数据库发布仍可能失败。

| 指标 | 统计范围 |
| --- | --- |
| restfs.storage.upload | 普通上传的存储写入，含 SDK 内部重试 |
| restfs.storage.download | 每个实际读取的区间，从打开流到传输和关闭，包含响应输出等待。302 跳转、HEAD、空内容和直接返回新生成的缩略图不计入 |
| restfs.upload.part | 新分片获得租约后的存储写入、校验与进度提交，不含预读、占位和合并 |
| restfs.upload.merge | 获得合并租约后的合并或恢复，含发布。重复获取已完成结果不计入 |
| restfs.thumbnail.generate | 缓存未命中后尝试生成缩略图 |
| restfs.upload.bytes | 按存储类型累计已发布的普通上传字节和已确认的分片字节。重复请求和合并不重复累计，后来取消的分片不扣减 |

指标按进程统计，重启后重新累计。单次请求使用响应头 X-Request-Id 关联访问摘要、存储耗时和后台合并。详见 [服务端日志配置与排障](../deploy/DEPLOY.md#backup)。指标端点展示计数、总耗时和最大值等聚合值，不直接返回 P95 或 P99。

## 一致性与故障恢复

- 数据库保存真实进度。本机最多缓存 4096 个任务的固定路由和分片参数。常规新片以一条 INSERT SELECT 校验任务并占位。存储写入在事务外执行，之后用一个短事务原子更新计数和分片状态。冷启动或缓存未命中时补查任务。重复上传相同内容不重复计数，写入中或内容不一致返回 409。
- 最后一片提交后交给后台合并，默认 4 个工作线程，队列最多 256 项，队满时提交线程参与合并以限制积压。进程中断后，维护任务可接管全部分片已提交的任务以及租约过期的合并。关闭维护任务后可通过 complete 显式恢复。
- 本地存储按片暂存，合并后原子移动。多片合并应预留约两倍文件大小的磁盘空间，并确保目标文件系统支持原子移动。S3 使用原生分片接口。ETag 与 SHA-256 分开保存。完整对象的摘要策略见上表。
- 合并重试先检查固定对象键。登记文件与完成任务在同一个数据库事务中提交。失败后由维护任务重试，默认累计 5 次后转 FAILED，可取消或等待过期清理。清理使用数据库记录定位资源，不扫描未知对象。建议给 S3 存储桶配置未完成分片生命周期规则，处理刚初始化后进程退出等极端情况。
- 删除先将文件标记为 DELETING，使查询和签名访问失效，再删除对象和元数据。维护任务重试未完成的删除。已开始的下载无法撤回。

## 配置

详见 [application.yaml](../restfs-server/src/main/resources/application.yaml)。

| 配置项 | 默认行为 |
| --- | --- |
| RESTFS_BIND、SERVER_PORT、RESTFS_PUBLIC_URL | 127.0.0.1、7378、http://localhost:7378。对外基础地址不含 /api/v1，返回链接动态生成 |
| RESTFS_ROOT | 本地数据根目录，默认 ./data/objects |
| RESTFS_BUCKET、RESTFS_BUCKETS | 首次初始化 LOCAL 的默认桶和附加桶 |
| RESTFS_STORAGE_MASTER_KEY | 可选独立存储加密密钥，默认使用 RESTFS_MASTER_KEY |
| RESTFS_STORAGE_ALLOWED_HOSTS | 可选主机白名单 |
| RESTFS_MASTER_KEY | 必填，32 字节随机值的无填充 Base64URL 编码，仅 RestFS 实例持有 |
| restfs.upload | 默认单文件总量上限 10 GiB，最多 10000 片，单片和普通上传默认上限 20 MiB。调大时同步修改 spring.servlet.multipart 和网关限制 |
| restfs.upload.expiration、lease | 默认不活跃 24 小时后过期，写入及合并租约 15 分钟，合并每隔租期的三分之一续约。租期应覆盖单片写入时间 |
| RESTFS_MERGE_WORKERS | 后台合并并发数，默认 4 |
| restfs.checksum.interval、batch-size | 摘要任务独立于清理开关，默认每 10 秒轮询一次，上一批未结束时跳过本轮，每批最多 10 个文件。以 checksum_due_at 抢占任务，失败或进程退出后在 restfs.upload.lease 到期时可重试。租约应覆盖最大文件的完整读取时间 |
| restfs.recovery | 每 30 秒按状态各查最多 50 条，接管租约到期的合并以及分片齐全后超过 30 秒未合并的任务，复用合并线程池 |
| restfs.cleanup | 每 5 分钟按状态各查最多 100 条，回收过期任务、异常上传和删除失败的文件。保留期由 restfs.cleanup.retention 配置，默认 7 天 |
| restfs.retention | 每小时按终态分别批量删除过期记录，每批 500 条，每个状态最多 20 批。服务端在同一事务内先删除关联分片，再删除上传会话，保留正式文件 |

三个任务分别支持 enabled、interval、batch-size。为兼容旧配置，recovery 和 retention 未显式指定 enabled 时沿用 restfs.cleanup.enabled。使用当前默认虚拟线程配置时，各任务独立调度，单实例内同一任务若上一轮未结束则跳过本轮。


多实例需共用数据库、对象存储、主密钥及一致的时间设置。本地后端需共享同一文件系统。切换存储配置不会搬迁已有文件。旧版接口、历史链接与数据不兼容。
