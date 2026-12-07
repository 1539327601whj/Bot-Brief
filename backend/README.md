# BriefMind 后端服务（Spring Boot 3.2）

`backend/` 是 **BriefMind（Bot-Brief）** 的核心业务与投研规则后端，基于 **Java 17 + Spring Boot 3.2 + MyBatis-Plus 3.5 + MySQL 8** 构建，提供 **23 组 REST Controller**，包含 **1,196 项自动化单元测试**。

## 核心能力模块

- **安全与多租户鉴权**：Spring Security + JWT（HS512）无状态认证、管理员/普通用户/只读 Demo 三态隔离、邀请码原子核销、独立 `X-Ingest-Token` 恒定时间入库鉴权。
- **投研规则与本地数仓读取**：代码查询 V2（规则决策卡、六维评分、历史条件收益、ETF 实时 IOPV 溢价与持仓）、ETF/个股低估与前景筛选（防夕阳拦截、24 期 F10 标准财报分析）、零 `clist` 本地行业经营截面、历史筛选快照客观复盘。
- **四层隔离 Python 策略回测引擎**：内置 `src/main/resources/backtest/`（AST 白名单审计、受限 builtins、子进程零凭据隔离、15s 超时与 POSIX `rlimit`），零外呼优先复用本地数仓同源长日线。
- **市场观察六维消息面引擎**：实时大盘脉搏、L1/L2/L3 硬核消息分级、消息面×估值四象限共振、QDII 溢价熔断灯、盘中突发哨兵与 T+1/T+3/T+5 回测账本。
- **AI 简报与双引擎对话**：DeepSeek 证据包约束解读、简报 + 本地数仓客观事实双引擎问答。
- **订阅分发与经营分析**：按主题与时段拼报、CAS 幂等调度、AES-GCM 渠道凭据加密（邮箱/企微/钉钉/飞书）、内容增长与店铺 CSV 预览确认分析。

## 常用命令

```bash
# 运行全部后端单元测试
mvn test

# 启动本地开发服务（默认 http://localhost:8081，健康检查 /api/health）
mvn spring-boot:run

# 构建可执行 JAR
mvn package -DskipTests
```

完整的数据库迁移顺序（`init.sql` + `V2`～`V17`）、独立数仓最小权限授权 SQL、环境变量总表与 Docker 生产编排，请参阅项目根目录 [部署与运维手册](../docs/DEPLOYMENT.md) 与 [系统架构文档](../docs/ARCHITECTURE.md)。
