# 企业助手 v0.8 企业知识与文件设计验收文档

本文档记录 DataAnaAgent v0.8 在既有 v0.5–v0.7 基础上的增量演进：企业多作用域知识库、安全文档解析与结构化分块、BM25 + 向量混合检索与引用溯源、文件中心与表格画像、成果文件（MD/CSV/XLSX）导出，以及遵循精简原则的液态玻璃前端联动。

---

## 1. 数据模型与多租户隔离（Flyway `V7__knowledge_files_v08.sql`）

所有新增表均强制包含 `tenant_id` 与 `owner_id`：

| 表名 | 用途 | 隔离规则 |
|---|---|---|
| `agent_knowledge_base` | 知识库（`PERSONAL` / `PROJECT` / `ORG`） | 严格按 `tenant_id` 隔离；`PERSONAL` 仅创建者可见，`PROJECT` 校验项目数据源权限，`ORG` 同租户共享 |
| `agent_knowledge_doc` | 文档元数据、SHA-256、版本号与摘要 | 同文件名重复入库自动递增 `version_no`，仅上传者可删除 |
| `agent_knowledge_chunk` | 结构化分块、章节路径、位置标签、词频与向量 | 检索查询先按可见知识库过滤，杜绝跨租户/越权召回 |
| `agent_uploaded_file` | 上传文件元数据、表格 Schema/统计/预览与磁盘路径 | 严格 `tenant_id + owner_id` 隔离，磁盘路径强制落在 `var/files/<tenant>/<owner>/` 内 |
| `agent_artifact_file` | 导出的分析报告与表格成果（`md`/`csv`/`xlsx`） | 严格 `tenant_id + owner_id` 隔离，支持鉴权下载与删除 |
| `agent_turn_citation` | 助手轮次与命中分块的引用关联记录 | 持久化文档名、版本、章节、页码/行号/Sheet 名、片段与混合得分 |

---

## 2. 文档解析、分块与安全策略（`DocumentIngestionEngine`）

采用纯 JDK 17 标准库实现（零脆弱外部解析依赖，离线编译稳定）：

### 支持格式与位置元信息
- **Markdown（`.md`/`.markdown`）**：维护 `#`–`####` 章节树路径（`headingPath`）与行号范围（`L1-L28`）。
- **纯文本（`.txt`）**：按段落/句界切分并保留行号范围。
- **CSV（`.csv`）**：RFC-4180 解析，自动推断列类型（`NUMBER`/`STRING`）、计算有效/缺失计数与 `min/max/sum/avg`，保留前 20 行预览并按行组分块（`CSV Rows 1-25`）。
- **JSON（`.json`）**：支持对象数组自动识别表格画像，或按顶层键（`$.key`）分块。
- **HTML（`.html`/`.htm`）**：剥离 `<script>`/`<style>`/`<iframe>` 等危险标签并保留标题层级。
- **Excel（`.xlsx`）**：标准 OOXML 读取（`workbook.xml` + `sharedStrings.xml` + `sheet*.xml`），提取表格画像与统计，分块定位到 `Sheet:<名> Rows <起>-<止>`。
- **Word（`.docx`）**：读取 `word/document.xml` 标题样式与正文段落，保留章节路径与段落定位。
- **PDF（`.pdf`）**：基础明文与 `/FlateDecode` 文本流提取（按 `Page N` 定位）；纯扫描图片件或自定义 CMap 字体会标注解析提示，需外部 OCR 扩展。

### 安全防护基线
1. **文件大小与白名单**：单文件上限 `10 MB`，仅允许 `md/markdown/txt/csv/json/html/htm/xlsx/docx/pdf`。
2. **路径穿越防御**：拒绝含 `..`、`/`、`\`、控制字符的文件名；磁盘读写路径严格校验 `target.startsWith(baseDir)`。
3. **魔数与内容校验**：`.xlsx`/`.docx` 校验 `PK\x03\x04` 文件头；`.pdf` 校验 `%PDF-` 文件头；文本类拒绝含二进制 NUL 字节的伪装文件。
4. **防 ZIP 炸弹**：限制最大条目数 `500`、解压总上限 `20 MB`、单文件压缩比上限 `100x`；PDF `FlateDecode` 限制解压总字节上限 `8 MB`。
5. **禁用 XXE 与注入**：XML 解析强制开启 `disallow-doctype-decl=true` 与 `FEATURE_SECURE_PROCESSING=true`；CSV/Excel 导出对 `=`、`+`、`-`、`@` 开头单元格自动加单引号前缀防御公式注入。

---

## 3. 混合检索与可选 Embedding 配置（`HybridRetrievalService`）

- **词法召回（BM25）**：中英文混合分词（英文词元 + 中文单字/双字/三字 n-gram + 通用分析同义词归一），采用 Okapi BM25（`k1=1.5, b=0.75`）。
- **语义向量**：默认使用本地确定性 128 维 L2 归一化特征哈希向量，**无外部密钥时 100% 离线可用**。
- **可选外部 Embedding API**：若配置以下环境变量（仅允许 HTTPS 或本机回环 HTTP），自动优先调用 `/embeddings`，异常时无感回退本地向量：
  - `DATA_AGENT_EMBEDDING_BASE_URL`
  - `DATA_AGENT_EMBEDDING_API_KEY`（严禁硬编码或打印）
  - `DATA_AGENT_EMBEDDING_MODEL`（默认 `text-embedding-3-small`）
- **融合重排**：`0.60 × 归一化 BM25 + 0.35 × 余弦相似度 + 0.05 × 标题/章节命中加权`。

---

## 4. Agent 内核联动与接口汇总

- **工具注册（`ToolRegistryService`）**：新增 `builtin.kb.search`、`builtin.file.read`、`builtin.file.export`（均 `L1` 只读/低风险，纳入调用审计）。
- **技能联动（`SkillRegistryService`）**：升级 `knowledge-qa` 并新增通用内置技能 `document-file-assistant`（文档解读与表格处理）。
- **对话引用溯源（`Assistant`）**：`POST /api/runs/assistant` 新增可选 `fileIds`（附加已上传文件）；`KNOWLEDGE` 执行链同时检索多租户知识库、附件统计/摘录与项目 `KnowledgeProvider`，持久化 `agent_turn_citation` 并在轮次快照返回 `citations`。
- **新增 REST API**：
  - 知识库：`GET/POST /api/knowledge/bases`、`DELETE /api/knowledge/bases/{kbId}`、`GET /api/knowledge/docs`、`POST /api/knowledge/bases/{kbId}/docs`、`POST /api/knowledge/bases/{kbId}/upload`、`GET/DELETE /api/knowledge/docs/{docId}`、`POST /api/knowledge/search`
  - 文件与导出：`GET /api/files`、`POST /api/files/upload`、`GET/DELETE /api/files/uploaded/{fileId}`、`GET /api/files/uploaded/{fileId}/download`、`POST /api/files/artifacts/export`、`GET /api/files/artifacts/{artifactId}/download`、`DELETE /api/files/artifacts/{artifactId}`

---

## 5. 前端工作台联动（遵循 UI 精简原则）

保留 v0.4/v0.5 液态玻璃亮暗双主题与响应式布局，主界面仅展示必要操作与核心列表，次要信息（分块原文、SHA-256 校验值、引用详情、表格 Schema/统计与前 20 行预览）均通过点击在浮层弹窗按需查看：
- **工作台输入框**：新增附件上传按钮（📎）与已附加文件标签。
- **对话回答**：命中知识库或附件时展示可点击引用角标（`[1] 文档名 · 位置`），点击展开原文片段与版本章节；提供「导出 Excel / Markdown」一键导出并归档至文件中心。
- **顶部导航 / 移动端侧栏**：新增 **知识库** 与 **文件** 精简视图。

---

## 6. 验收命令与当前限制

```sh
# 1. 全量编译、单测与打包（含 KnowledgeFilesV08Test）
mvn package

# 2. 启动/重启/多租户/HTTP 桩回归
python3 scripts/smoke-boot.py

# 3. 桌面端与移动端工作台回归
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-web.cjs
NODE_PATH="$PWD/target/node_modules" node scripts/smoke-platform-web.cjs
```

### 当前限制与 v0.9 建议
- **PDF 解析边界**：内置纯 Java 解析器支持标准明文与 `FlateDecode` 文本流 PDF；扫描图片件、加密 PDF 或复杂 CMap 字体需后续接入外部 OCR/PDF 解析服务。
- **本地存储与向量索引**：当前文件存储于工作区本地 `var/files/`、向量检索为内存扫描重排，适合中小规模团队；大规模文档集建议后续接入对象存储与专用向量索引（如 pgvector）。
- **下一步（v0.9 企业级管理）**：建议聚焦 RBAC 细粒度权限与审批流、组织/成员管理、全局预算配额与成本看板、操作审计检索导出及生产级分布式部署治理。
