# 企业助手 v0.6 本地验收

本分支基于液态玻璃界面 9bb0afa，包含未提交的工作台、V4 与 V5 迁移。请使用独立 H2 文件，避免把开发迁移应用到其他工作区。

```sh
mvn package
bash scripts/run-boot.sh --server.port=18086 --spring.datasource.url="jdbc:h2:file:./target/assistant-preview;DB_CLOSE_ON_EXIT=FALSE"
```

打开 http://127.0.0.1:18086 ，使用 demo 和启动终端生成的临时密码。默认使用演示模型，仅提供有限的问候、概念解释和草稿模板。开放式问答需在模型中心配置可用的 OpenAI 兼容模型并启用，模型必须按提示返回仅含 answer 字符串的 JSON 对象。无数据源模式不会创建分析子任务。

## 验收路径

1. 通用模式输入“帮我写春节活动公告”，追问“12*25”，检查文本导出与历史。询问“为什么只有部分结果”可本地读取上一轮执行记录。
2. 新建会话，选择电商交易，输入“统计 GMV 并写活动方案和推送文案”。执行记录依次显示取证、方案、文案。追问“总结刚才的结论”，再输入“换成折线图”。可从历史成果卡重开原报告。
3. 选择自建 CSV，发起统计请求，点击确认后才启动助手的只读分析。取消会转发至关联任务。遇到缺少字段、超时或模型格式错误，可检查已完成步骤，再选择重试。重启需使用相同数据库和账号配置。
4. 分别运行以下回归。浏览器需本机 Chrome 与 playwright-core。

```sh
python3 scripts/smoke-boot.py
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-web.cjs
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-platform-web.cjs
```

## 接口和限制

- 在 /api/runs/assistant 创建轮次，提交 domainId、sessionId、clientRequestId、goal，可选 mode、replyToTurnId、evidenceTurnId。general 表示无数据源。相同作用域内请求号重放返回原轮次，参数冲突返回 409。按轮次 ID 读取快照或 POST confirm、cancel、clarify、retry。身份由服务端 Basic 认证决定，项目按 domainId 隔离。
- 账号可设 agent.accounts[0].assistant-tools 列表。可选 REPLY、PROPOSAL、MATH、KNOWLEDGE、MEMORY、EDIT、ANALYSIS。省略沿用已登录分析员能力。状态、拒绝和澄清始终可用。该配置控制助手工具，平台级管理接口需另行管控。
- 按中文规则规划，状态与算式本地执行，知识仅来自已注册知识提供者。编辑按精确分类值筛选，使用首个可用数值指标，忽略合计行。复用检查行数、截断、缺口和 15 分钟窗口，明确引用已有历史可使用旧快照。无法识别的复杂维度、口径和时间表达需人工核对。模型生成内容需审核。
- 单进程调度，最多 6 项计划、10 次步骤尝试、2 次手工重试，每次执行窗口 120 秒，文本模型单次最多 30 秒。已知成本达到 1 美元后停止后续收费步骤，分析子任务另有 1 美元检查。计费依赖模型报价与用量回传，单次调用和无报价模型可能超出预算。未实现分布式租约、严格预扣费、外部写操作或生产级审批流。
- 回归使用本地样例、临时 CSV 和本地 HTTP 模型桩。未验证线上模型、生产业务库或多实例竞争。
