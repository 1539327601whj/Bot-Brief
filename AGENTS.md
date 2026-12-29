---
description: BriefMind / Bot-Brief 项目自动推送部署与 CI 监控规则
---

# BriefMind / Bot-Brief 项目级 Agent 规则

> 完整项目背景、目录职责、环境变量与已知陷阱请同步阅读仓库根目录 `CLAUDE.md`。

## 默认自动提交、推送与远程部署监控

在本仓库（`Bot-Brief`）完成任意功能开发或缺陷修复，且**本地验证无误**（前端至少通过 `npm run test` 与 `npm run build`；后端至少通过相关 `mvn test`；Python 至少通过相关 `unittest`/`pytest`）后：

1. **无需再次询问用户是否推送/部署**（除非用户明确要求“先不推送/仅本地修改”或处于调研/纯方案讨论阶段），直接按清晰规范的 commit message 提交本次改动并 `git push origin main` 触发远程自动部署流水线。
2. 推送完成后，**必须主动跟踪 GitHub Actions 串行流水线直至结束**：
   - 先跟踪 `市场数据链路测试`（CI 门禁）确认全部 Job 通过；
   - 再跟踪自动触发的 `Deploy on server`（腾讯云 self-hosted 生产发布）确认构建、容器重建与健康检查全部通过。
3. 若任一环节失败，立即拉取失败日志定位根因并修复，直到部署恢复绿灯；部署成功后，在最终回复中明确汇报：
   - 本次提交 SHA 与改动摘要；
   - `市场数据链路测试` 与 `Deploy on server` 的运行链接、发布范围（`frontend` / `backend` / `automation`）及线上新镜像版本。
