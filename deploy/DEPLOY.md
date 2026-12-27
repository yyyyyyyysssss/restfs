# RestFS 部署指南

[快速启动](#start) · [数据与挂载](#data) · [MySQL](#mysql) · [HTTPS](#https) · [WebDAV](#webdav) · [多节点](#cluster) · [备份与恢复](#backup) · [排障](#troubleshoot)

RestFS 从源码构建一个包含 Web 控制台和服务端的镜像。单机默认用 SQLite 和本地磁盘，接入 S3、SMB、SFTP 或 WebDAV 不需要切换数据库。

| 使用场景 | 推荐配置 |
| --- | --- |
| 首次体验、单台服务器 | 默认 Compose，SQLite 和两个命名卷 |
| NAS 或需要指定磁盘 | SQLite 放在本机磁盘，按需挂载文件目录 |
| 已有 MySQL 或运行多个节点 | 外部 MySQL 8.0+，各节点使用相同凭证和所需共享目录 |

以下示例使用 Linux shell、Docker Engine（启用 BuildKit）和 Docker Compose v2.20+。第一次构建需要访问镜像仓库、npm 和 Maven 仓库。请使用空库和独立数据目录。本项目只提供完整的初始化 SQL，启动不会迁移旧表或搬运历史文件。

<a id="start"></a>
## 1. 快速启动

从仓库根目录进入 `deploy/`。**下文所有命令均在这个目录执行**，避免误用仓库根目录的开发环境配置。

```bash
cd deploy
docker compose version
docker compose config -q
docker compose up -d --build --wait --wait-timeout 180
docker compose ps
curl -fsS http://127.0.0.1:7378/actuator/health/readiness
```

默认仅监听宿主机回环地址。就绪检查应返回 `UP`。SQLite 首次启动会建表，并为未指定的主密钥和管理员令牌生成独立随机值。

```bash
docker compose exec restfs cat /data/state/admin-token
```

在 [控制台](http://localhost:7378/console/) 输入令牌，创建应用，选择默认存储后上传一个文件。若显式设置了 `RESTFS_ADMIN_TOKEN`，直接使用配置值，容器不会把它另存为令牌文件。不要在工单或日志里粘贴令牌。

### 修改配置

默认无需 `.env`。需要自定义时，仅首次复制[配置模板](.env.example)。

```bash
umask 077
test -e .env || cp .env.example .env
# 编辑 .env 后检查并应用
docker compose config -q
docker compose up -d --wait --wait-timeout 180
```

[Compose 文件](docker-compose.yaml) 显式列出传入容器的变量。Shell 同名变量优先于 `.env`。密码含 `$` 或 `#` 时请用单引号包裹。不要公开未加 `-q` 的配置输出。修改环境变量后使用 `up -d` 重建容器，修改源码或 Dockerfile 时再加 `--build`。

| 配置 | 默认行为 |
| --- | --- |
| `RESTFS_LISTEN_HOST` | `127.0.0.1`。局域网访问可指定宿主机的局域网 IP，并用防火墙限制来源 |
| `RESTFS_PORT` | 宿主机端口 `7378`，容器内始终使用 `7378` |
| `RESTFS_PUBLIC_URL` | `http://localhost:<宿主机端口>`。远程访问改为用户能访问的外部地址，不带 `/api/v1` 或 `/console/` |
| `RESTFS_CORS_ENABLED`、`RESTFS_CORS_ORIGINS` | 跨域默认关闭。跨域 SDK 需要启用并填写实际前端来源，如 `https://app.example.com` |

<a id="data"></a>
## 2. 数据与挂载

| 容器路径 | 内容 | 默认位置 |
| --- | --- | --- |
| `/data/state` | SQLite 数据库、自动生成的密钥、可选文件日志 | 命名卷 `state` |
| `/data/objects` | LOCAL 文件、分片和暂存数据 | 命名卷 `objects` |
| `/data/tmp` | JVM 临时文件 | 容器可写层，不存放持久数据 |

如需将数据放在宿主机指定目录，先创建**新的专用目录**，保证容器用户 `10001:10001` 有读写和目录遍历权限。

```bash
sudo install -d -m 700 -o 10001 -g 10001 /srv/restfs/objects /srv/restfs/state
```

在 `.env` 设置以下两项。更换挂载源不会复制原卷的数据，已有环境应先停服并备份。

```dotenv
RESTFS_OBJECTS_VOLUME=/srv/restfs/objects
RESTFS_STATE_VOLUME=/srv/restfs/state
```

远程存储按需在控制台「存储」中添加。容器中的 `127.0.0.1` 指容器自身。使用能从容器解析并访问的主机名。可通过 `RESTFS_STORAGE_ALLOWED_HOSTS=minio.example.com,nas.internal` 限制允许接入的主机，填写主机名或 IP，不含协议和端口。

托管文件在桶或映射目录下按 `app-<appId>/` 隔离。S3 直接存放对象，其余内置存储默认多一层两位目录。存储浏览器和 WebDAV 访问真实文件路径。详见[存储与路径](../docs/development.md#多-bucket-与存储实例)。

<a id="mysql"></a>
## 3. 初始化数据库

| 数据库 | 完整 SQL | 镜像默认行为 |
| --- | --- | --- |
| SQLite | [sql/sqlite.sql](sql/sqlite.sql) | 自动执行内嵌 SQL，无需手工导入 |
| MySQL 8.0+ | [sql/mysql.sql](sql/mysql.sql) | 默认不建表，启动前在空库执行一次 |

两份脚本都包含应用空间、WebDAV 模式、独立密码及上传任务等表结构。选择一种数据库即可。更改数据库类型不会自动同步现有记录。

### 使用外部 MySQL

先由 DBA 建库并导入完整 SQL。为 RestFS 准备能从容器网络登录的数据库账户，授予该库的 SELECT、INSERT、UPDATE、DELETE 权限。以下命令只负责初始化数据库，不创建业务账户。

```bash
mysql -h db.example.com -u root -p -e "CREATE DATABASE restfs CHARACTER SET utf8mb4 COLLATE utf8mb4_unicode_ci;"
mysql -h db.example.com -u root -p restfs < sql/mysql.sql
```

全新部署时运行两次以下命令，分别生成主密钥和管理员令牌。两者必须是不同的 43 位无填充 Base64URL 字符串。

```bash
openssl rand -base64 32 | tr '+/' '-_' | tr -d '='
```

填写 `.env`，将尖括号内的示例全部替换。

```dotenv
RESTFS_DB_TYPE=mysql
DB_HOST=db.example.com:3306
DB_NAME=restfs
DB_USERNAME=restfs
DB_PASSWORD='<数据库密码>'
RESTFS_MASTER_KEY=<主密钥>
RESTFS_ADMIN_TOKEN=<管理员令牌>
```

执行第 1 节的启动和就绪检查命令。未显式设置数据库类型时，连接地址和密码同时存在会选 MySQL，只提供其中一个将报错。显式设置 `RESTFS_DB_TYPE=sqlite` 可以固定为 SQLite。

若由服务端初始化已有空库，可改用 `RESTFS_SQL_INIT_MODE=always`，此时应用账户需有建表权限。初始化后恢复 `never`。多节点部署建议统一手工导入一次。

<a id="https"></a>
## 4. HTTPS 与反向代理

[完整 Nginx 示例](nginx.conf.example) 适用于 Nginx 在同一宿主机终止 TLS、外部使用标准 443 端口的场景。

1. 替换示例中的域名、证书和私钥路径，端口变更时同步修改 `proxy_pass`。将配置放入 Nginx 的 `http` 块，运行 `sudo nginx -t` 通过后再执行 `sudo nginx -s reload`。
2. 在 `.env` 设置以下三项，保留 `RESTFS_LISTEN_HOST=127.0.0.1`，再执行 `docker compose up -d --wait`。
3. 用外部 HTTPS 地址登录，检查分享链接、上传和 WebDAV 重命名。示例屏蔽外部 `/actuator/`，健康检查从宿主机或容器内部发起。

```dotenv
RESTFS_PUBLIC_URL=https://files.example.com
RESTFS_CONSOLE_SECURE_COOKIE=true
SERVER_FORWARD_HEADERS_STRATEGY=framework
```

仅在请求都经过可信代理且代理覆盖转发头时启用 `framework`。WebDAV 的 MOVE 和 COPY 会校验绝对目标地址的协议、主机和端口。多层代理应保留真正的外部地址。不要拦截 OPTIONS，也不要剥离 Authorization、Destination、Depth、Overwrite、Range、条件头或 DAV 响应头。

### 上传大小和超时

| 参数 | 默认值 |
| --- | --- |
| `RESTFS_MAX_SIZE` | 单文件 10 GiB，配置值为字节 |
| `RESTFS_MAX_PART_SIZE` | 单片 20 MiB，配置值为字节 |
| `RESTFS_SIMPLE_LIMIT` / `RESTFS_REQUEST_LIMIT` | 普通上传文件 20 MB / 整个 multipart 请求 21 MB |
| `RESTFS_STREAM_TIMEOUT` | 2 小时 |

代理限制针对单个 HTTP 请求。WebDAV 可能一次 PUT 整个文件，因此示例使用 `client_max_body_size 10g`，关闭请求和响应缓冲。按实际需求同步调整上游网关、反向代理、服务端和应用的上限。为并行上传预留足够临时空间。

<a id="webdav"></a>
## 5. WebDAV 挂载

控制台「存储」中的 WebDAV 用于接入外部服务。要从 RaiDrive 等客户端访问 RestFS，请在「应用」中配置 WebDAV 服务端，默认关闭。

| 客户端设置 | 填写内容 |
| --- | --- |
| 服务器 | `https://files.example.com/dav/`，也可直接使用 `/dav/default/` 或已配置的 `/dav/media/` |
| 用户名 | 应用的 `AppId` |
| 密码 | 保存时显示一次的独立密码，或在应用中明确选择使用的 `AppSecret` |

建议先用专用目录和只读模式验证。读写权限允许修改、覆盖和递归删除绑定位置内的物理文件，可能影响其他使用该目录的应用。远程访问请使用 HTTPS。以下命令会交互式提示输入密码，成功时应返回 HTTP 207。

```bash
curl -i -u '<AppId>' -X PROPFIND -H 'Depth: 0' https://files.example.com/dav/
```

### 资源管控

| 控制台入口 | 生效范围 |
| --- | --- |
| 概览 → 节点资源 | 每个 RestFS 进程共享的上下行带宽、并发数、请求频率，以及本地磁盘保护 |
| 应用 → 资源 | 应用在每个节点上的传输限制、跨节点共享的托管配额和 WebDAV 目录权限 |
| 存储 → 限速 | 单个存储实例在每个节点上的传输限制 |

默认留空或填 0 表示不限。管理员保存后本节点立即更新，其他节点每 5 秒刷新配置。已开始的传输继续使用原设置。三层带宽限制同时生效，单位为 KiB/s。两台节点各设 10240 KiB/s，合计可达 20 MiB/s。无需 Redis，数据库不参与传输调速。

- 请求频率针对通过认证的业务 API、公开下载和 WebDAV。管理配置、健康检查不占用业务请求额度。并发按传输请求计算，超限返回 429 和 Retry-After。分片并行数应低于可用名额。
- 分片上传和使用上传凭证的普通上传在读取请求体时同时执行节点、应用与目标存储限速。直接用应用令牌上传且空间由表单指定时，解析后再核算存储额度。下载带宽或下载并发受限时，通过 RestFS 代理文件。已签发的 S3 直链在过期前仍可用。
- 控制台通过 SDK 在本地估算上传速度与进度，按每次分片成功响应校准。进度展示无需会话亲和性。共享带宽、代理缓冲或配置变化会影响估算值，断点续传只使用服务端确认的数据。建议关闭代理请求缓冲，并按限速设置足够的超时。
- 配额以数据库中的托管文件和未结束分片会话为准。创建时按应用串行检查，取消或过期清理完成后释放。超额返回 507。外部引用、存储浏览器直写和 WebDAV 物理文件不计入。对需要严格容量隔离的应用，关闭物理目录写入或同时设置后端配额。
- 本地磁盘保护检查数据、暂存和临时目录所在卷。按已知请求大小预检并在传输中复查，触发时返回 507。它不替并行请求预留磁盘，也不查询远端存储余量，请保留并行上传和合并所需空间。
- WebDAV 默认访问整个绑定空间。「应用专属」映射到各空间的 `dav-<AppId>`，首次写入时创建。「指定目录」需提前在每个空间创建同名相对目录。不要给其他不可信应用授予上级目录访问权。目录切换不搬迁文件。关闭覆盖会阻止对已有文件的分段 PUT，可能影响 RaiDrive。

<a id="cluster"></a>
## 6. 多节点部署

每台主机独立启动一个服务，负载均衡器只向就绪的节点发送请求。各节点使用同一套 MySQL、相同的 `RESTFS_MASTER_KEY` 和 `RESTFS_ADMIN_TOKEN`。设置独立的 `RESTFS_STORAGE_MASTER_KEY` 时也必须保持一致。不要让多个节点共用 SQLite 数据库。

| 场景 | 节点间需要共享的内容 |
| --- | --- |
| LOCAL | 同一份文件目录和未完成的分片 |
| SFTP、WebDAV 存储后端 | SDK 分片先落在本地，必须共享暂存目录，默认分别在 `/data/objects/.staging` 和 `/data/objects/.dav` 下 |
| S3、SMB | 托管上传的分片分别写入对象存储和远端共享，各节点必须能访问相同目标 |
| 存储浏览器直接上传、WebDAV 服务端 | 为 `/data/objects/.direct` 预留暂存空间。直接上传的并发保护在进程内，建议将同一上传固定到一个节点，避免并发写同一目标 |

例如，先将同一个共享文件系统挂载到每台宿主机的 `/mnt/restfs/objects`，再统一配置 `RESTFS_OBJECTS_VOLUME=/mnt/restfs/objects`。不同机器上的同名 Docker 本地卷不会共享数据。也可将 `RESTFS_STAGING_DIRECTORY` 指向容器内已挂载的共享目录，该变量只影响 SFTP 和 WebDAV 后端分片暂存。请在首次写入前确定路径。

存储配置轮询在 MySQL 下默认开启，SQLite 下默认关闭。`RESTFS_STORAGE_REFRESH_INTERVAL` 默认 30 秒。`RESTFS_APP_CACHE_TTL` 默认 30 秒，设为 `0s` 可关闭应用缓存。其他节点可能在缓存更新前继续接受旧凭证。新增存储后先确认各节点都可见，再分配给应用。

<a id="backup"></a>
## 7. 日志、备份与恢复

```bash
docker compose ps
docker compose logs --tail=100 -f restfs
```

容器日志按 20 MB 轮转，最多保留 5 个文件。可选设置 `RESTFS_LOG_FILE_ENABLED=true`，应用会另写 `/data/state/logs/restfs.log`。采样率、慢请求阈值和文件保留参数见[环境变量模板](.env.example)。

**备份时暂停所有节点的写入**，保留同一时间点的数据库、文件和密钥。

- SQLite 停服后备份整个 `/data/state`，包括可能存在的 WAL 文件、`master-key` 和 `admin-token`。MySQL 使用数据库备份工具。
- 备份 `/data/objects`、自定义暂存目录及各外部存储。数据库备份不包含远端文件内容。
- 将显式配置的主密钥、独立存储密钥、令牌和配置文件放入受保护的备份。密钥应另有独立副本。丢失原主密钥后，重新生成无法解密历史凭证。

恢复时保持服务停止，先还原文件、数据库和原密钥，检查目录属主及挂载路径，再启动服务。验证登录、存储连接和抽样下载。不要使用 `docker compose down -v` 清理有用的命名卷。

<a id="troubleshoot"></a>
## 8. 常见问题

| 现象 | 排查入口 |
| --- | --- |
| 其他设备无法访问 | 默认只监听本机。检查宿主机监听地址、防火墙、代理和外部 URL |
| 启动提示没有写权限 | 检查绑定目录是否已创建，以及 UID 10001 的读写和遍历权限 |
| SQLite 提示缺少原主密钥 | 核对状态卷挂载，从备份恢复原密钥，保留现有数据库 |
| MySQL 报缺表 | 确认连接库名，首次部署检查是否已导入完整的 `sql/mysql.sql` |
| 就绪检查失败 | 查看启动日志、数据库连通性，确认 `RESTFS_ACTUATOR_EXPOSURE` 仍包含 `health` |
| 上传返回 413 | 逐层核对网关、Nginx 与应用大小限制，区分整文件 PUT 和分片请求 |
| WebDAV 返回 401 或 403 | 核对客户端保存的密码和应用模式。仅移动或复制失败时检查 HTTPS 转发头及 Destination |
| 更改配置未生效 | 确认在 `deploy/` 运行，排除 Shell 变量覆盖，再执行 `docker compose up -d --wait` |
