# 安全策略（Security Policy）

BriefMind（Bot-Brief）高度重视凭据安全、数据隔离与服务端策略沙箱执行边界。

## 内置安全防线

- **无状态鉴权与角色隔离**：Spring Security + JWT（HS512）无状态认证，严格隔离管理员（`ADMIN`）、普通用户（`USER`）与只读演示账号（`DEMO`）；普通用户注册强制邀请码原子核销（防 TOCTOU 竞态）。
- **四层隔离 Python 策略执行沙箱**：自定义回测策略仅限管理员触发，执行前经过 AST 白名单静态审计、受限 `__builtins__` 运行时、子进程清空所有宿主敏感环境变量，以及 15 秒墙钟超时与 POSIX `rlimit` 硬限制。
- **敏感凭据保护**：
  - 第三方推送渠道 Webhook 与加签密钥使用 **AES-GCM** 加密落库，接口永不返回明文；
  - 自动化入库接口通过独立 `X-Ingest-Token` 并采用**恒定时间比对**防止时序侧信道攻击；
  - 投研数仓容器（`warehouse`）使用独立最小权限 MySQL 账号（仅限 `md_*` 表读写，无 DDL/DELETE 权限），轮询容器（`poller`）零数据库凭据。
- **前端防 XSS 与安全渲染**：外部新闻与原文链接经过 `safeHttpUrl` 协议白名单校验（拦截 `javascript:` 等危险协议），生产 Nginx 附带安全响应头。

## 生产部署强制安全基线

1. 必须覆盖默认 `JWT_SECRET`（建议 ≥ 32 字节高熵随机串）与默认 `ADMIN_PASSWORD`。
2. 必须配置独立的 `REPORT_INGEST_TOKEN`、`PUSH_CHANNEL_ENCRYPTION_KEY` 与 `WAREHOUSE_DB_USER` / `WAREHOUSE_DB_PASSWORD`。
3. 公开演示（`DEMO_ENABLED=true`）仅允许使用合成/只读数据，禁止放开真实写操作、自定义策略执行或第三方真实凭据。
4. 切勿将包含真实密钥的 `.env`、日志或数据库导出文件提交到版本控制。

## 报告安全漏洞

如果你在本项目中发现了潜在的安全漏洞（如权限绕过、沙箱逃逸、凭据泄漏或注入风险），**请勿直接提交公开 Issue**。

请通过以下方式私密反馈：
1. 使用 GitHub 仓库的 **Security → Report a vulnerability**（Private Vulnerability Reporting）通道；或
2. 直接联系仓库维护者并在标题中注明 `[SECURITY]`。

请尽量附上复现步骤、受影响的模块/接口以及潜在影响范围，我们将在确认后第一时间评估并修复。
