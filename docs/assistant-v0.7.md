# 企业助手 v0.6 收尾与 v0.7 能力扩展体系设计验收文档

本文档记录 DataAnaAgent 在 v0.6 通用 Agent 内核上的**真实大模型自主决策收尾**，以及 v0.7 首版**能力扩展体系（统一 ToolRegistry / Skills / MCP）**的架构设计、配置方式、扩展规范、验收命令与当前边界。

---

## 1. 整体架构概览

在既有 v0.5 液态玻璃工作台与 v0.6 通用 Agent 编排内核基础上，新增了四层能力：

1. **可插拔真实大模型决策与回答适配器（`AssistantDecider`）**：
   - 复用 `ModelCenterService`（按租户/所有者隔离的模型管理中心）与 `AgentSettings`（OpenAI-compatible 网关配置）。
   - 执行链：**本地确定性安全前置护栏**（`RULE_GUARD`：高风险拦截 `DENY`、本地状态自检 `STATUS`、精确算式 `MATH`，零模型调用） → **显式技能路由**（`SKILL_EXPLICIT`） → **真实大模型结构化决策**（`LLM` / `LLM_REPAIRED`） → **优雅规则回退**（`RULE_FALLBACK`）。
   - 严格校验：单一 JSON 解析（禁止尾随字符）、动作白名单（`ANSWER` / `USE_MEMORY` / `COMPUTE` / `SEARCH_KNOWLEDGE` / `DELEGATE_ANALYSIS` / `ASK_USER`）、工具权限与启用状态检查、服务端硬性护栏（禁止查库、无数据源、过期/不完整证据防误复用）。
   - 失败策略：
     - **未授权动作（如擅自输出 `CALL_TOOL` / `EXEC_SQL`）**：立即 fail-closed（`DENIED_INVALID_ACTION`），零查库。
     - **格式语法错误**：最多执行 1 次带校验反馈的修正重试（`MAX_FORMAT_RETRIES = 1`）；重试仍失败时**严禁因格式错误默认查库**，自动回退至安全非查库路径。
     - **未配置模型或上游网络/5xx 不可用**：优雅回退至本地规则决策与模板回答，保证离线单测与本地演示 100% 可用。
2. **统一工具注册中心（`ToolRegistryService`）**：
   - 统一登记 `BUILTIN`、`SKILL`、`MCP` 三类工具元数据：工具 ID、名称与描述、JSON 参数 Schema、来源类型、风险等级（`L0`–`L4`）、所需权限、超时、只读标记、启停状态。
   - 风险等级模型：
     - `L0`：纯本地无副作用（状态查询、澄清、高风险拦截、算式计算）
     - `L1`：本地记忆、项目知识检索与纯文本草稿
     - `L2`：受控只读数据分析（`ANALYSIS` / `sql.query`）与只读 MCP 工具
     - `L3`：外部写入或状态变更（默认拒绝启用与执行）
     - `L4`：高危不可逆操作（系统级永久拒绝）
   - 持久化状态与审计（Flyway `V6__capabilities_v07.sql`）：`agent_tool_state`（按租户/所有者启停，核心安全工具不可停用）与 `agent_tool_audit`（记录工具 ID、来源、风险、结果、耗时与脱敏详情）。
3. **技能体系（`SkillRegistryService`）**：
   - 标准 Skill 清单：`skillId`、`name`、`summary`、`applicableScenarios`、`triggerKeywords`、`steps`、`requiredTools`、`preferredPlan`、`inputContract`、`outputContract`、`requiredPermissions`、`riskLevel`、`requiresDataSource`、`builtin`、`enabled`。
   - 内置 5 个通用分析与办公场景技能（零业务硬编码）：
     - `business-analysis`（经营指标分析）
     - `metric-diagnosis`（指标波动归因）
     - `report-briefing`（数据解读与汇报整理）
     - `copywriting-draft`（方案策划与文案起草）
     - `knowledge-qa`（业务口径与规则问答）
   - 支持**自动匹配**（`skillId` 省略或为 `auto`）与**用户显式指定**（工作台输入框技能下拉选择器或 API `skillId` 字段），并支持按租户/所有者注册自定义技能与启停管理。
4. **MCP 连接器接入框架（`McpConnectorService` + `LocalMockMcpClient` + `McpToolAdapter`）**：
   - 统一连接器配置：名称、传输类型（`MOCK_LOCAL` / `HTTP_SSE` / `STDIO`）、端点/命令、状态、超时、允许工具白名单、角色隔离、外网访问开关（默认 `false`）。
   - 安全防护：
     - 默认禁止未授权外网 HTTP 请求（仅允许本机回环 `localhost`/`127.0.0.1`/`[::1]`）；永久禁止云元数据地址（`169.254.169.254` / `*.internal`）与 URL 内嵌凭据。
     - 拦截含 Shell 元字符及高危命令的 `STDIO` 配置，当前版本默认禁止任意本机命令执行。
     - 非只读工具标记为 `L3` 且禁止启用与调用（`MCP_MUTATION_FORBIDDEN` / `MCP_TOOL_NOT_WHITELISTED`）。
     - **失败隔离**：单个 MCP 连接器健康检查或调用失败仅标记自身为 `ERROR`，不影响其他连接器与主助手链路。
   - 开箱内置 `本地办公与指标参考 MCP（演示）`（`MOCK_LOCAL`），提供 `calendar_holidays`、`currency_rates`、`kpi_glossary` 3 个只读演示工具，以及 1 个默认被拦截的写操作示例 `notify_broadcast`。

---

## 2. 真实大模型接入配置方式

严禁在代码库、脚本或日志中硬编码或打印任何 API Key。支持以下两种方式接入标准 OpenAI-compatible 模型服务：

### 方式 A：通过环境变量 / 启动参数注入
```sh
export DATA_AGENT_API_BASE_URL="https://your-openai-compatible-host/v1"
export DATA_AGENT_API_KEY="your-secret-key"

bash scripts/run-boot.sh \
  --server.port=18086 \
  --agent.model=openai \
  --agent.planner=your-planner-model \
  --agent.reviewer=your-reviewer-model \
  --agent.timeout-ms=30000 \
  --spring.datasource.url="jdbc:h2:file:./target/assistant-v07;DB_CLOSE_ON_EXIT=FALSE"
```

### 方式 B：在前端「模型管理中心」动态配置（推荐，无需重启）
1. 登录工作台，进入顶部导航 **模型管理中心**。
2. 点击 **+ 添加模型配置**，填写显示名称、Base URL（HTTPS 或本机回环 HTTP）、模型名称、API Key（服务端 AES-256-GCM 加密存储，前端仅显示掩码）与超时。
3. 点击测试连接并启用，助手轮次将自动通过 `ModelCenterService` 路由到当前用户的专属模型配置；若未配置或外部服务中断，将优雅回退至本地规则与模板回答。

---

## 3. 新增与扩展 API 一览

所有接口均受服务端 Basic 认证与租户/所有者隔离保护：

- **助手轮次（扩展 `skillId`）**
  - `POST /api/runs/assistant`：新增可选字段 `skillId`（`auto` 或具体技能 ID）；返回快照新增 `skillId`、`skillName`、`skillMode`（`AUTO`/`EXPLICIT`）、`decisionSource`、`decisionReason`。
- **能力扩展中心（`/api/capabilities`）**
  - `GET /api/capabilities/overview`：返回工具、技能、MCP 连接器、近期审计与真实模型接入状态。
  - `GET /api/capabilities/tools` / `POST /api/capabilities/tools/{toolId}/toggle` / `POST /api/capabilities/tools/validate`
  - `GET /api/capabilities/skills` / `POST /api/capabilities/skills` / `POST /api/capabilities/skills/{skillId}/toggle` / `DELETE /api/capabilities/skills/{skillId}`
  - `GET /api/capabilities/mcp` / `POST /api/capabilities/mcp` / `POST /api/capabilities/mcp/{connectorId}/toggle` / `POST /api/capabilities/mcp/{connectorId}/test` / `POST /api/capabilities/mcp/{connectorId}/invoke` / `DELETE /api/capabilities/mcp/{connectorId}`
  - `GET /api/capabilities/audits?limit=40`

---

## 4. 工作台前端联动

保留 v0.4/v0.5 液态玻璃双主题（冰川亮色 / 深海暗色）与桌面/移动端响应式布局：
- **分析工作台输入框**：新增技能选择器（`技能：自动匹配` / 各已启用技能），发送时自动透传 `skillId`，执行记录摘要展示当前命中的技能名称。
- **能力扩展页签（顶部导航 / 移动端侧栏）**：提供技能库（支持启停与「去工作台使用」一键联动）、统一工具注册表（来源、风险等级 `L0`–`L4`、启停开关）、MCP 连接器管理（测试同步、新增连接器、只读试调用与写操作拦截演示）及调用审计表。

---

## 5. 运行、单测与回归验收命令

```sh
# 1. 全量编译与单元测试（含 v0.6 决策路由 6 类错误契约测试 + v0.7 Tools/Skills/MCP 端到端测试）
mvn test

# 2. 打包可执行 JAR
mvn package

# 3. 后端启动/重启/多租户/本地 OpenAI HTTP 桩回归
python3 scripts/smoke-boot.py

# 4. 桌面端与移动端工作台回归（需本机 Chrome 与 target/node_modules/playwright-core）
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-web.cjs
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-platform-web.cjs
```

---

## 6. 当前限制与下一步演进（v0.8 预告）

- **真实模型联调边界**：本地测试环境未配置线上大模型 API Key，真实 OpenAI-compatible HTTP 决策、格式重试、动作白名单拦截与故障回退链路已通过本机回环 HTTP 桩完成端到端验证；上线前需配置真实模型密钥执行线上抽样复核。
- **MCP 传输边界**：首版内置安全本地 `MOCK_LOCAL` 适配器及 `HTTP_SSE` / `STDIO` 配置与安全策略校验框架；生产级长连接 `HTTP_SSE` 协议客户端与受控沙箱 `STDIO` 子进程托管将在后续迭代按需补齐。
- **下一步（v0.8 企业知识与文件）**：建议在统一 `ToolRegistry` 与 `knowledge-qa` 技能之上，接入企业文档上传/解析/分块索引、混合检索与引用溯源，并与现有多租户隔离体系对齐。
