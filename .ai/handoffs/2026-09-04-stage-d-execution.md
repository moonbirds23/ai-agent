# 双项目联合上线阶段 D 执行结果

状态：done（本地检查点；E/F 与公网发布未完成）

日期：2026-09-04；执行者：Codex。用户要求的“双服务都在 D 改”已经实施，后续不默认转交 Claude Code。

共享 Sa-Token/Redis、BCrypt、账号身份版本与失效、Backend 资源权限及旧列收缩已实现；AI 完成共享身份、owner 查询约束、会话命名空间/归档、异步与 SSE 身份传播。详细事实、复现命令和边界见 [阶段 D 验收记录](../../../picture-ai-platform/docs/stage-d-validation.md)。

验证：Backend 24 tests 全通过；AI 当前工作区 286 tests、0 failures/errors、3 个原有真实模型手工测试 skipped；双进程 HTTP 123 项检查通过。Redis 停机两端 503、恢复与应用重启后有效 token 可用且退出 token 不复活；V2 BCrypt 升级和 MD5 无损拒绝验证通过。没有使用真实 COS/模型验证，也未修改共享 5432/6379。

两个代码仓库分支均为 `codex/stage-d-shared-identity`。原有 Agent Eval、semantic intent、observability 代码、文档及 `.ai/plans/active/README.md` 不属于 D，继续保留未提交。`.ai/README.md` 仅按 D 变更部分入库，原有 Agent Eval 入口未混入 D 提交。

下一入口是 E：复用 D 身份，收敛 ai Schema、core 图片授权终审、内部生成图保存；随后最小 F 联调。R1/R3 等公网阻断继续保留。
