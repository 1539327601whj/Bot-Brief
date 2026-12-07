## 变更概述

<!-- 请简述本次 PR 解决的问题或新增的能力，并关联对应 Issue（如有） -->

## 变更类型

- [ ] 新功能（Feature）
- [ ] 缺陷修复（Bug Fix）
- [ ] 重构 / 性能优化（Refactor / Perf）
- [ ] 文档与工程配置（Docs / Chore）
- [ ] 数据库迁移（SQL Migration）

## 验证与测试清单

- [ ] 后端单元测试通过：`mvn -f backend/pom.xml test`
- [ ] Python 自动化与沙箱测试通过：`python -m unittest discover -s automation/tests -p "test_*.py" -v`
- [ ] 前端类型检查与生产构建通过：`npm --prefix frontend run test && npm --prefix frontend run build`
- [ ] 若改动前端样式：100% 复用 `frontend/src/index.css` 语义色 Token，无硬编码颜色，暗/浅双主题与移动端（390px）均无溢出
- [ ] 若改动投研规则或文案：保持统计诚实性，无违规目标价或收益承诺表述
- [ ] 已确认未包含任何真实密钥、Token 或个人隐私数据

## 截图或效果说明（如涉及 UI 变更）

<!-- 在此粘贴前后对比截图或核心输出 -->
