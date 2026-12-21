# Spring Boot 服务

在项目根目录用 JDK 17、Maven 3.9 执行 `mvn verify`，再运行 `./scripts/run-boot.sh`。启动脚本在没有 DEMO_PASSWORD 时使用 OpenSSL 生成临时密码并打印到终端，仅适合本地。直接运行 JAR 时需注入 DEMO_PASSWORD 或完整账号配置。默认使用 127.0.0.1:8080、合成 CSV、内存 H2、两个确定性模拟模型。模拟结果对应示例问题，不能用来回答任意业务问题。

## 中文工作台与本地文件库

在项目根目录执行以下命令。首次构建需准备好 Maven 依赖。文件模式建议用仅当前用户可读的目录。

```bash
umask 077
mvn verify
./scripts/run-boot.sh --spring.profiles.active=file
```

打开 [分析工作台](http://127.0.0.1:8080/)，用 demo 和本次启动的密码登录。选电商交易或 SaaS 订阅，点击“填入示例”和“开始分析”。输入 `[clarify] MRR` 可触发离线澄清。点击结论后的证据编号查看数据、对比图及 SQL。追问沿用会话，默认从同一领域最近成功的任务继承有效条件和可复用证据，会话有效期 24 小时。新建分析会换用新的会话。离线模型使用固定脚本，示例以外的问题也可能得到相同结果。

默认文件为 `var/agent.mv.db`，可用 `SPRING_DATASOURCE_URL` 指向独立 H2 库，账号及密码分别由 `SPRING_DATASOURCE_USERNAME`、`SPRING_DATASOURCE_PASSWORD` 注入。启动脚本生成的是 Web 登录密码，重启后使用新密码即可按相同租户和账号打开历史。不要复用旧账号标识分配给其他人。文件含问题、报告、证据和学习内容，须限制访问，按敏感数据管理备份。默认不加密，避免多个实例同时打开。示例 CSV 仍在独立内存库中加载。

页面由 Boot 同源提供，无需安装前端运行时。静态入口公开，仅展示合成示例。历史接口 `GET /api/runs?offset=0` 每页最多 50 条，只返回当前账号在当前租户下的记录。浏览器只在页面内存保留 Basic 认证信息，刷新或退出后重新登录。使用 HTTPS 或回环地址，避免关闭安全上下文导致随机 ID 不可用。事件通过 fetch 读取，重连发送 Last-Event-ID，切换任务时取消旧订阅。所有模型和查询文本按纯文本显示。

## HTTP

以下命令让 curl 交互式询问密码。复制创建响应中的 runId。所有 POST 都要求 application/json。认证采用无状态 HTTP Basic，未认证返回 401。客户端传入的 ownerId、tenantId 不参与授权。服务端以唯一登录名作为 ownerId，用账号配置决定租户。相同租户的不同用户也无法访问彼此的任务，越权和不存在均返回 404。

```bash
base=http://127.0.0.1:8080/api/runs
curl -u demo "$base" -H 'Content-Type: application/json' \
  -d '{"domainId":"ecommerce","sessionId":"s1","goal":"Why did GMV drop?","clientRequestId":"r1","mode":"standard"}'
read -r id
curl -u demo "$base/$id"
curl -u demo -N "$base/$id/events"
curl -u demo -N -H 'Last-Event-ID: 2' "$base/$id/events"
curl -u demo -H 'Content-Type: application/json' -d '{}' "$base/$id/cancel"
```

创建返回 202。相同租户、用户和 clientRequestId 重试返回原任务，改动问题、领域、模式或会话则返回 409。mode 可选 quick、standard、deep。查询只返回任务标识、领域、会话、状态、待回答问题编号和报告。SSE 的 id 来自提交后的事件序号，Last-Event-ID 优先于 afterSeq，均为排他游标。客户端接到 done 后停止重连。流超时 120 秒，可带上一条序号重连。收到 clarify 时读取 question 和 questionId，回答后从之前的游标继续。

用新的 clientRequestId、domainId 为 saas、goal 为 `[clarify] MRR` 测试等待状态。过期问题返回 409。

```bash
curl -u demo -H 'Content-Type: application/json' "$base/$id/clarify" \
  -d '{"questionId":"替换为实际编号","answer":"Nov to Dec"}'
```

健康检查为 /actuator/health。认证后可查看 /actuator/metrics/agent.advance 和 /actuator/metrics/agent.finished。不要公开指标端点。执行 `python3 scripts/smoke-boot.py` 可用独立随机端口和临时账号验证打包服务，日志在 target/smoke.log。

## 组合和运行边界

- data-agent-app 是 Spring 入口。AgentSettings 绑定 agent.root（包含 examples 和 prompts 的目录）、workers（2 至 32）、poll-ms（至少 100）、lease（至少 3s）、accounts 和模型参数。通过 @Import 加入声明 DomainProvider、AgentTool 或 Plugins.Binding Bean 的配置。按领域 ID、工具名和模型别名自动收集，重复键导致启动失败。新增 SQL 领域还需登记自己的只读数据源。默认工具只查询随附的合成 CSV，和运行库分开。
- 一个 RunScheduler 负责触发及轮询。默认四个工作线程、有界队列 512，满载后由轮询重试。逐步调用 AgentRuntime.advanceOnce，任务状态、预算和证据保存在运行记录中。JDBC 只在建单、抢租约、提交状态及事件等仓储操作内使用短事务。模型和工具调用没有外围 Spring 事务。关闭时停止轮询，工作池最多等待十秒再中断，随后关闭心跳。部署时给 HTTP 排空和工作线程留足时间。
- 成功后评估证据引用和执行结果，仅提取 USER 级候选经验，不自动晋级。未接外部数值核验器。会话和经验使用与任务相同的 JDBC 库。用量监控的进程内汇总会随重启清空，调用审计保留在运行库。当前部署面向单实例。
- Flyway V1 对应 plugins 的 schema/schema.sql，V2 新增 agent_session、agent_experience 和历史索引。禁止同时运行 initializeSchema。可用 SPRING_DATASOURCE_URL 指向专用文件库，例如 jdbc:h2:file:./target/local-agent。已有同结构 H2 库应先备份并核对索引、字段及版本，在副本上确认兼容后按版本 1 做 Flyway baseline。默认不会自动接管非空库。切换 MySQL 或 PostgreSQL 需另配驱动、Flyway 数据库模块和对应方言迁移目录，并实测仓储 SQL，禁止直接套用 H2 脚本。

## 部署示例

从根目录执行，预先通过密钥管理注入 DEMO_PASSWORD。容器示例只绑定宿主回环地址。对外服务需 TLS、可信反向代理、禁用 SSE 缓冲及适当的连接限制。不要开启宽松跨域。多账号可通过外置 application.yml 配置 agent.accounts 列表，每项含 name、tenant、password，密码用环境变量占位符。应用在内存里使用 BCrypt 校验密码。

```bash
docker build -f data-agent-app/Dockerfile -t data-agent:local .
docker run --rm -p 127.0.0.1:8080:8080 -e DEMO_PASSWORD --stop-timeout 45 data-agent:local
```

真实 OpenAI 兼容提供方需同时设置 AGENT_MODEL=openai、AGENT_PLANNER、AGENT_REVIEWER（两个不同模型 ID）、DATA_AGENT_API_BASE_URL（包含版本路径，客户端追加 /chat/completions）和 DATA_AGENT_API_KEY。通过环境注入，不要写入镜像或源码。启用前确认数据出境授权、上下文限制、reasoning_effort 支持及费率。Plugins 中的并发、价格和令牌上限为演示值，需按目标提供方校准。默认测试不访问外部模型。

## 模型调用和验证

推荐用密钥管理器注入 DATA_AGENT_API_KEY 和 DEMO_PASSWORD，确认授权后再设置以下变量。planner 和 reviewer 需要替换为服务支持的两个独立模型。未配置真实服务时保持默认 mock。

```bash
export AGENT_MODEL=openai
export AGENT_PLANNER='<规划模型 ID>'
export AGENT_REVIEWER='<复核模型 ID>'
export DATA_AGENT_API_BASE_URL='https://<已授权主机>/v1'
export AGENT_TIMEOUT_MS=30000 AGENT_CONNECT_MS=5000 AGENT_SEND_EFFORT=false
./scripts/run-boot.sh --spring.profiles.active=file
```

- 请求使用 Bearer 认证、messages 和 max_tokens。默认省略 reasoning_effort。支持 Chat Completions 的文本或 text 数组响应，规划模型应按提示输出 JSON 决策。任务事件为应用 SSE，模型调用本身使用非流式 HTTP。
- 基址仅允许 HTTPS 或回环 HTTP，不能带凭据、查询串或片段。提示会包含问题、领域上下文和证据摘要。配置密钥不等于授权发送数据。
- 单次调用超时还受任务剩余预算约束。认证失败时检查密钥和权限，拒绝请求时检查模型和参数，限流、网络错误或超时可能触发备用模型。空文本、截断和错误 JSON 会给出失败原因。取消时停止等待并取消本地 HTTP 请求，上游可能仍在计费。
- 打包后执行 `python3 scripts/smoke-boot.py`，用随机账号、临时 H2 文件和回环 HTTP 模型验证重启、隔离、规划、独立复核、异常与取消。无需外部模型凭据。
- 浏览器验证需要本地 Chrome 和 Node 22。从根目录执行以下命令。测试在随机端口启动独立内存实例，模拟截断 SSE，验证从序号 2 续传，并把桌面和移动截图保存在 target 下。

```bash
npm install --prefix target/browser --no-audit --no-fund playwright-core
NODE_PATH="$PWD/target/browser/node_modules" node scripts/smoke-web.cjs
```
