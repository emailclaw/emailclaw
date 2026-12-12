# Invoke Codex CLI 插件使用与部署指南

`invokeCodexCli` 是专为 Emailclaw 设计的工业级 **Agent 工具插件（Tool Plugin）**。它允许基于 AgentScope Java 构建的智能体（AI Agent）通过非交互模式调用 Codex CLI（`codex exec [OPTIONS] [PROMPT]`），并在执行完毕后立即退出且返回结构化 JSON 结果。

---

## 1. 编译与打包

在生成可部署的插件 JAR 文件前，请先进入 `plugin-samples` 根目录，执行 Maven Reactor 多模块打包命令：

```sh
# 进入 plugin-samples 目录
cd plugin-samples

# 使用 Reactor 模式编译并打包 invokeCodexCli 模块
mvn -pl invokeCodexCli -am package
```

> **注意**：请勿直接在 `invokeCodexCli` 目录内单独执行 `mvn clean compile`（单模块缺少父级 Reactor 本地解析依赖会导致报错）。

打包成功后，将在 `invokeCodexCli/target/` 目录下生成独立的 Shaded 插件包：
- **产物路径**：`invokeCodexCli/target/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar`
- **Release 目录**：`invokeCodexCli/release/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar`

---

## 2. 部署与生效步骤

Emailclaw 支持**开箱即用的插件动态扫描与热加载机制**，部署步骤极其简单：

### 步骤 1：确保插件目录存在
Emailclaw 默认的外部插件加载目录为：
- **Linux / macOS**：`~/emailclaw/plugins/`
- **Windows**：`%USERPROFILE%\emailclaw\plugins\`

如果该目录尚不存在，可先手动创建：
```sh
mkdir -p ~/emailclaw/plugins
```

### 步骤 2：拷贝生成的 JAR 文件
将编译生成的插件 JAR 拷贝到 `plugins` 目录下：

```sh
# Linux / macOS
cp invokeCodexCli/target/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar ~/emailclaw/plugins/

# Windows (PowerShell)
Copy-Item invokeCodexCli\target\emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar $HOME\emailclaw\plugins\
```

### 步骤 3：验证插件生效
- **动态热加载（无需重启）**：Emailclaw 内置后台目录监听器（默认每 5 秒扫描一次），检测到新放入的 JAR 文件后会自动加载并完成 `@Tool` 工具注册，控制台/日志将输出：
  ```
  INFO: Discovered external plugin: emailclaw-plugin-tool-invokeCodexCli
  INFO: Successfully registered Tool plugin: invokeCodexCli
  INFO: InvokeCodexCliPlugin started
  ```
- **随系统启动载入**：若 Emailclaw 处于未启动状态，启动应用时 `PluginManager` 会自动扫描 `~/emailclaw/plugins/` 并完成装载。

---

## 3. 在 Emailclaw 中使用本插件

### 3.1 供 AI Agent 自动调用
本插件生效后，`invokeCodexCli` 工具会自动汇聚到 Agent 的可用工具库（`Toolkit`）中。

当您在 Emailclaw 聊天界面中与 Agent 交互时，只需下发相关代码重构、代码审查或生成指令，Agent 即可自动决策并调用该工具，例如：
- *“使用 Codex CLI 重构项目认证鉴权模块”*
- *“调用 Codex CLI 对当前仓库代码变更进行评审”*
- *“使用 invokeCodexCli 生成数据库变更脚本”*

Agent 将自动在后台以非交互模式执行以下命令（工作目录自动设置为当前工程根目录）：
```bash
codex exec --skip-git-repo-check "使用 Codex CLI 重构项目认证鉴权模块"
```
工具自动关闭标准输入杜绝管道挂起，抽取纯净结构化 JSON（支持 JSON 对象、数组与 JSON Lines 流），并直接回传给 Agent。

---

## 4. 插件配置说明

如果需要自定义 Codex CLI 的执行路径或默认超时时间，可编辑配置文件。

### 4.1 配置文件位置
- **Linux / macOS**: `~/emailclaw/.config/plugins.json`（或 `tools.json` / `global-config.json`)
- **Windows**: `%USERPROFILE%\emailclaw\.config\plugins.json`

### 4.2 配置示例
在配置文件的对应条目中设置 `pluginConfig`：

```json
{
  "id": "emailclaw-plugin-tool-invokeCodexCli",
  "name": "Invoke Codex CLI",
  "enabled": true,
  "pluginConfig": {
    "cli_path": "codex",
    "default_timeout": 1800,
    "default_idle_timeout": 180,
    "continue_last_session": false
  }
}
```

### 4.3 字段说明
- `cli_path`：Codex CLI 可执行文件命令或路径（默认 `"codex"`；若未配置环境变量可填写绝对路径如 `"/usr/local/bin/codex"`）。
- `default_timeout`：默认硬超时上限（单位：秒，默认 `1800`，在 Emailclaw 会话内运行时自动继承 `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()`）。
- `default_idle_timeout`：默认无活动空闲超时（单位：秒，默认 `180`，连续未收到任何 JSONL 事件达到该时长即判定卡死）。
- `continue_last_session`：是否默认继续外部最近一次会话（默认 `false` 以确保严格隔离）。

---

## 5. Agent 工具调用契约（Tool Schema）

| 参数名 | 类型 | 必填 | 默认值 | 说明 |
| :--- | :--- | :--- | :--- | :--- |
| `prompt` | String | **是** | - | 发送给 Codex CLI 的任务 Prompt（通过 `codex exec --json [OPTIONS] [PROMPT]` 传递，自动流式返回含 `thread_id` 的 JSONL 事件）。 |
| `cli_path` | String | 否 | `codex` | 指定 Codex CLI 可执行路径。 |
| `model` | String | 否 | `null` | 可选的当前会话模型覆盖（通过 `-m/--model` 传递，如 `gpt-5`、`o3-mini`），为空时使用 Codex 默认模型。 |
| `effort` | String | 否 | `null` | 可选的当前会话推理强度（通过 `-c model_reasoning_effort="<effort>"` 传递，可选值：`none`、`minimal`、`low`、`medium`、`high`、`xhigh`），为空时使用 Codex 默认强度。 |
| `sandbox` | String | 否 | `null` | 指定沙箱安全策略（通过 `-s/--sandbox` 传递，如 `read-only`、`workspace-write`、`danger-full-access`）。仅在新建会话时生效。 |
| `timeout_seconds` | Integer | 否 | `1800`（或继承 Agent 配置） | 单次执行总硬超时上限（秒）。未显式传入时自动继承 `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()`。 |
| `idle_timeout_seconds` | Integer | 否 | `180` | 无任何 JSONL 事件活动的空闲超时上限（秒）。 |
| `extra_args` | String | 否 | `null` | 附加 CLI 参数（如 `--dangerously-bypass-approvals-and-sandbox`、`--ephemeral`）。除非用户明确要求，请勿包含 `resume` 或 `--last`。 |
| `continue_last_session` | Boolean | 否 | `false` | 是否传递 `resume --last` 续接全局最近一次外部 Codex 会话。默认为 `false` 以确保严格的项目/会话隔离；仅当用户明确要求 `--last` 时设为 `true`。 |
| `conversation` | String | 否 | `null` | 可选的当前 Emailclaw 会话历史 Codex `thread_id`（UUID 或线程名），映射为 `codex exec resume [OPTIONS] <SESSION_ID> [PROMPT]`，优先级高于 `--last`。 |
| `new_session` | Boolean | 否 | `false` | 设为 `true` 时强制开启全新隔离的 Codex 线程，即使当前 Emailclaw 会话已有缓存的 `thread_id`。 |

### 会话隔离与双层超时规则
1. **新项目/新会话严格隔离**：当 Emailclaw 新项目或新会话首次调用 `invokeCodexCli` 且无历史 `thread_id` 时，默认不传递 `resume`、`--last` 或会话 ID，彻底避免跨项目上下文污染与冷缓存 token 惩罚。
2. **同会话自动续接与即时缓存**：在收到 `thread.started` 含 `thread_id` 的 JSONL 事件时即刻按 `projectId::sessionId` 缓存，同一会话后续调用或超时重试均自动通过 `codex exec resume <SESSION_ID>` 续接。
3. **显式 `--last` 与 `new_session`**：仅当用户明确要求续接外部会话时才将 `continue_last_session` 设为 `true`（传入 `resume --last`）；设置 `new_session=true` 可显式重置并新开线程。
4. **双层超时与优雅退出**：任意 JSONL 事件均会刷新 `idle_timeout_seconds` 心跳窗口，同时受 `timeout_seconds` 总硬超时保护。超时发生时先发 `process.destroy()`（`SIGTERM`）宽限 5 秒后再兜底 `destroyForcibly()`（`SIGKILL`），并一并返回已捕获的 `conversation_id`（`thread_id`）与最后阶段摘要（`last_stage_summary`）。

---

## 6. 交互示例

### Agent 调用入参：
```json
{
  "prompt": "重构 DatabaseManager.java 以优化连接池配置",
  "model": "gpt-5",
  "sandbox": "workspace-write",
  "timeout_seconds": 60,
  "continue_last_session": true
}
```

### 工具执行返回（原生 ToolResultBlock 格式）：

工具执行完毕后直接返回 AgentScope 原生 `ToolResultBlock`，避免二次 JSON 转义：
- **`state`**：`ToolResultState.SUCCESS`（执行成功）或 `ToolResultState.ERROR`（执行失败/超时/参数错误）。
- **`output`**：包含纯净结构化 JSON 内容的 `TextBlock`，供大模型直接理解：
  ```json
  {
    "status": "completed",
    "modifiedFiles": ["DatabaseManager.java"],
    "summary": "Optimized connection pooling by configuring HikariCP maximumPoolSize and leakDetectionThreshold."
  }
  ```
- **`metadata`**：供系统监控与追踪审计的执行元数据：
  ```json
  {
    "exitCode": 0,
    "timedOut": false,
    "workingDirectory": "/path/to/your/project"
  }
  ```
