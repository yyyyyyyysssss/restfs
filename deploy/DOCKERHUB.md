# RestFS

**One API. Any Storage.**

RestFS 是一款可自托管的文件服务，内置 Web 控制台、WebDAV 服务端和多端 SDK（TypeScript / Kotlin），支持本地磁盘、S3 / MinIO、SMB、SFTP 与 WebDAV 存储后端。业务后端负责签发短期凭证，浏览器或 App 直传文件到 RestFS。

- **GitHub 仓库**：https://github.com/yyyyyyyysssss/restfs
- **完整部署指南**：https://github.com/yyyyyyyysssss/restfs/blob/main/deploy/DEPLOY.md
- **开发与 API 文档**：https://github.com/yyyyyyyysssss/restfs/blob/main/docs/development.md

## 支持架构

- `linux/amd64`
- `linux/arm64`

## 快速启动

### 方式一：Docker Run（SQLite + 本地存储）

```bash
docker run -d \
  --name restfs \
  --restart unless-stopped \
  -p 127.0.0.1:7378:7378 \
  -v restfs_objects:/data/objects \
  -v restfs_state:/data/state \
  ys0921/restfs:latest
```

首次启动会自动初始化 SQLite 数据库并生成随机管理员令牌，执行以下命令获取：

```bash
docker exec restfs cat /data/state/admin-token
```

然后访问 `http://localhost:7378/console/` 登录控制台。

### 方式二：Docker Compose

```bash
git clone https://github.com/yyyyyyyysssss/restfs.git
cd restfs/deploy
docker compose up -d --wait --wait-timeout 180
docker compose exec restfs cat /data/state/admin-token
```

## 端口与数据卷

| 路径 / 端口 | 说明 |
| --- | --- |
| `7378` | HTTP 服务、Web 控制台 (`/console/`) 与 WebDAV (`/dav/`) 端口 |
| `/data/objects` | 本地存储文件、分片与暂存数据（容器用户 `10001:10001`） |
| `/data/state` | SQLite 数据库、自动生成的主密钥与管理员令牌、可选文件日志 |

> 挂载宿主机目录时，请确保目录归属 `10001:10001`：
> `sudo install -d -m 700 -o 10001 -g 10001 /srv/restfs/objects /srv/restfs/state`

## 常用环境变量

| 变量 | 默认值 | 说明 |
| --- | --- | --- |
| `RESTFS_PUBLIC_URL` | `http://localhost:7378` | 对外访问根地址（不含 `/api/v1` 或 `/console/`） |
| `RESTFS_ADMIN_TOKEN` | 自动生成 | 管理员控制台登录令牌 |
| `RESTFS_MASTER_KEY` | 自动生成 | 主密钥（备份数据时请妥善保管） |
| `RESTFS_CONSOLE_SECURE_COOKIE` | `false` | HTTPS 反向代理部署时设为 `true` |
| `SERVER_FORWARD_HEADERS_STRATEGY` | `none` | HTTPS 反向代理部署时设为 `framework` |
| `RESTFS_DB_TYPE` | `sqlite` | 数据库类型，支持 `sqlite` 或 `mysql` |

更多配置项（MySQL、HTTPS、多节点、WebDAV、资源限流）请查看 [DEPLOY.md](https://github.com/yyyyyyyysssss/restfs/blob/main/deploy/DEPLOY.md)。

## 开源协议

[Apache License 2.0](https://github.com/yyyyyyyysssss/restfs/blob/main/LICENSE)
