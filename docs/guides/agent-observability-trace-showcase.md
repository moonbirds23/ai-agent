# Agent 可观测性 Trace 实测展示

> 待审核草稿。本文档及配图仅保存在本地工作区，尚未提交或上传 GitHub。

## 实测说明

- 实测时间：2026-07-30
- 运行环境：本地 `local` profile，真实 PostgreSQL、Redis、智谱模型、CogView 生图和 MCP Server
- 观测链路：Micrometer Observation → OpenTelemetry/OTLP → Jaeger；Metrics → Prometheus → Grafana
- 请求数量：3
- Mock：无
- 图库写入：无。生图请求显式设置 `saveGeneratedToGallery=false`

本次选择三条互补样本：复杂 RAG 生图链、MCP 外部工具链、流式首 Token 链。Trace ID
来自本地 Jaeger 内存存储；服务重启后 ID 可能无法继续查询，因此本文保留截图和脱敏摘要作为
持久化证据。

## 结果总览

| 场景 | Trace ID | Span | Agent 耗时 | 结果 | 代表性 |
|---|---|---:|---:|---|---|
| RAG + 生图 | `ca56958ab60f5ded538da748bb7062ac` | 25 | 51.07 s | 成功 | 覆盖 Planner、RAG 四阶段、Embedding、生图、Verifier、Memory |
| MCP 图片检索 | `a3cf1640504a0c6e6daf152efd7a73cd` | 18 | 31.51 s | 成功 | 覆盖 Spring AI Tool Calling、MCP SSE 调用及统一 `toolCallId` |
| 流式聊天 | `a8e77c8c676769eac38c72685545c3bb` | 16 | 3.11 s | 成功 | 覆盖 SSE、TTFT、Verifier 和 Memory |

三次请求的 `agent.turn` 均记录：

- `agent.outcome=success`
- 低基数任务类型标签
- 用于单次请求关联的 `chatId`、`turnId` 和 `traceId`

## Trace 1：RAG 空召回后的生图成功链

该请求要求生成极简科技产品海报、启用图库 RAG，但不保存生成结果。实际 Span 顺序为：

```text
agent.turn
├─ agent.planner
│  └─ chat glm-4-flash
├─ agent.rag
│  ├─ agent.rag.rewrite
│  ├─ agent.rag.retrieve
│  │  └─ embedding embedding-2
│  ├─ agent.rag.rerank
│  └─ agent.rag.pack
├─ agent.executor
│  ├─ chat glm-4-flash
│  ├─ tool_call generate-image
│  └─ chat glm-4-flash
├─ agent.verifier
└─ agent.memory.write
```

![RAG 与生图 Trace 瀑布图](../assets/observability/trace-rag-image-stages.png)

关键观测结果：

| 阶段 | 耗时 | 结果 |
|---|---:|---|
| Planner | 20.08 s | 成功 |
| RAG 总耗时 | 8.12 s | 成功 |
| Query Rewrite | 7.76 s | 成功 |
| Retrieve | 336.62 ms | 成功 |
| Embedding | 288.38 ms | 成功 |
| Rerank | 0.35 ms | 成功 |
| Pack | 0.65 ms | 成功 |
| Executor | 22.81 s | 成功 |
| Generate Image | 8.72 s | 成功 |
| Verifier | 4.79 ms | 成功 |
| Memory Write | 18.99 ms | `written` |

这条 Trace 的 RAG 标签为
`agent.rag.path=EMPTY`、`agent.rag.empty=true`、`candidate_count=0`。它展示的是一个真实边界：
图库没有达到阈值的相关候选时，系统完整记录空召回，但不会中断后续生图主链。

## Trace 2：Spring AI Tool Calling 到 MCP

该请求要求从 Pexels 获取图片候选，但不导入图库。实际调用链为：

```text
agent.turn
├─ agent.planner
│  └─ chat glm-4-flash
├─ agent.executor
│  ├─ chat glm-4-flash
│  ├─ tool_call pexels-search-photos
│  │  └─ agent.mcp.call
│  └─ chat glm-4-flash
├─ agent.verifier
└─ agent.memory.write
```

![MCP Tool Calling Trace 瀑布图](../assets/observability/trace-mcp-search-stages.png)

关键观测结果：

- `agent.mcp.call=success`
- `agent.tool.name=pexelsSearchPhotos`
- MCP 传输：SSE
- Tool Span 与 MCP Span 使用同一个逻辑调用标识：
  `gen_ai.tool.call.id=78904da5d251d82f`
- Tool Call：1.71 s
- 整体 Agent Turn：31.51 s

这条 Trace 将“模型决定调用工具”和“后端实际通过 MCP 调用外部能力”放在同一棵 Span
树中，可直接定位耗时发生在 Planner、工具网络调用还是模型结果整理阶段。

## Trace 3：流式 SSE 与首 Token 延迟

流式请求的 Agent Turn 耗时为 3.11 秒，共 16 个 Span；Prometheus 实测：

```text
agent_response_time_to_first_token_seconds_count{agent_outcome="success"} 1
agent_response_time_to_first_token_seconds_sum{agent_outcome="success"} 1.3699747
agent_turn_response_first_token_total{agent_task_type="chat"} 1
```

因此本次请求的首 Token 延迟为 **1.37 秒**。HTTP 指标同时记录
`POST /chat/stream` 状态 200，总耗时约 3.15 秒。

## 聚合指标展示

![Agent 可观测性 Grafana Dashboard](../assets/observability/grafana-agent-overview.png)

本轮三条样本对应的 Prometheus 聚合结果：

- Agent Turn：3，全部成功
- Tool 成功率：100%
- MCP Call：1，`success`
- RAG Request：1，`EMPTY`
- 流式 TTFT：1.37 s

Dashboard 中的平均 Agent 延迟为 28.6 秒，受两条真实模型多阶段请求影响；它说明平均值适合
观察趋势，单次性能分析仍应回到 Jaeger Span 瀑布图。

## 隐私检查

复杂请求中加入了唯一 Canary `TRACE_DEMO_CANARY_20260730`，随后检查：

| 检查位置 | 命中数 |
|---|---:|
| 三条 Jaeger Trace 原始 JSON | 0 |
| AI Agent stdout/stderr | 0 |
| MCP Server stdout/stderr | 0 |

Trace 保留长度、数量、模型、状态、耗时和关联 ID，不记录完整 Prompt、模型回复、工具参数、
搜索词或图片 URL。

## 结论

本次实测证明当前机制可以把 Agent 编排、模型、RAG、Embedding、工具、MCP、Verifier、
Memory、SSE 和 HTTP 请求关联到同一套 Trace/Metrics 体系中；同时，观测后端没有采集
Canary 请求正文。

需要注意：本轮 RAG 样本是“空召回后继续生图”，不能用来证明图库召回质量。若要展示
“RAG 命中并参与 Prompt”的正向样本，应先准备一组语义匹配且已完成向量索引的图库数据，
再单独执行一次受控请求。
