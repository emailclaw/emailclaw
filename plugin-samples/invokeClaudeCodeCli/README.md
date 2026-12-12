# Invoke Claude Code CLI Plugin Usage & Deployment Guide

The `invokeClaudeCodeCli` plugin is an industrial-grade **Tool Plugin** designed for Emailclaw. It enables autonomous AI Agents (built with AgentScope Java) to invoke Claude Code CLI non-interactively via `claude -p [OPTIONS] [PROMPT]` and return structured JSON results immediately upon task completion.

---

## 1. Compilation & Packaging

To compile and produce the deployable plugin JAR file, navigate to the `plugin-samples` root directory and execute the Maven Reactor build command:

```sh
# Navigate to the plugin-samples root
cd plugin-samples

# Build and package invokeClaudeCodeCli using Maven Reactor
mvn -pl invokeClaudeCodeCli -am package
```

> **Important**: Do not execute `mvn clean compile` directly inside the `invokeClaudeCodeCli` directory without the parent reactor context, as local artifact resolution requires the reactor.

After packaging succeeds, the standalone shaded plugin JAR will be generated in `invokeClaudeCodeCli/target/`:
- **Artifact Path**: `invokeClaudeCodeCli/target/emailclaw-plugin-tool-invokeClaudeCodeCli-1.0.1.jar`
- **Release Path**: `invokeClaudeCodeCli/release/emailclaw-plugin-tool-invokeClaudeCodeCli-1.0.1.jar`

---

## 2. Deployment & Activation

Emailclaw provides **built-in dynamic scanning and hot-reloading** for external plugins. Deployment is straightforward:

### Step 1: Ensure Plugins Directory Exists
The default external plugins directory in Emailclaw is:
- **Linux / macOS**: `~/emailclaw/plugins/`
- **Windows**: `%USERPROFILE%\emailclaw\plugins\`

If this directory does not exist yet, create it:
```sh
mkdir -p ~/emailclaw/plugins
```

### Step 2: Copy the Generated JAR File
Copy the built plugin JAR into the `plugins` directory:

```sh
# Linux / macOS
cp invokeClaudeCodeCli/target/emailclaw-plugin-tool-invokeClaudeCodeCli-1.0.1.jar ~/emailclaw/plugins/

# Windows (PowerShell)
Copy-Item invokeClaudeCodeCli\target\emailclaw-plugin-tool-invokeClaudeCodeCli-1.0.1.jar $HOME\emailclaw\plugins\
```

### Step 3: Verify Activation
- **Dynamic Hot-Loading (No Restart Required)**: Emailclaw's background directory watcher (scanning every 5 seconds) will automatically detect the new JAR, instantiate the plugin, and register the `@Tool` entry into the runtime registry. The console/log will report:
  ```
  INFO: Discovered external plugin: emailclaw-plugin-tool-invokeClaudeCodeCli
  INFO: Successfully registered Tool plugin: invokeClaudeCodeCli
  INFO: InvokeClaudeCodeCliPlugin started
  ```
- **Application Startup Loading**: If Emailclaw is not currently running, `PluginManager` will automatically scan `~/emailclaw/plugins/` and load the plugin during system bootstrap.

---

## 3. How to Use the Plugin in Emailclaw

### 3.1 Autonomous Agent Tool Invocations
Once loaded, `invokeClaudeCodeCli` is automatically registered into the Agent's active `Toolkit`.

During chat sessions or automated agent workflows, prompts that require code refactoring, automated coding, file explanation, or CLI execution will trigger the LLM to autonomously call `invokeClaudeCodeCli`. For example:
- *"Refactor the authentication module using Claude Code"*
- *"Run Claude Code to review recent code changes against the repository"*
- *"Use invokeClaudeCodeCli to generate a unit test suite for UserService"*

The tool executes non-interactively in the background:
```bash
claude -c -p --output-format json "Refactor the authentication module"
```
with the project working directory configured on the process, closes standard input immediately to prevent stdin blocking, extracts clean JSON (supporting JSON objects, arrays, and JSON Lines streams), and returns it directly to the agent.

---

## 4. Configuration Options

If you wish to customize the executable path or default timeout, you can edit Emailclaw's configuration file.

### 4.1 Configuration File Location
- **Linux / macOS**: `~/emailclaw/.config/plugins.json` (or `tools.json` / `global-config.json`)
- **Windows**: `%USERPROFILE%\emailclaw\.config\plugins.json`

### 4.2 Configuration Example
```json
{
  "id": "emailclaw-plugin-tool-invokeClaudeCodeCli",
  "name": "Invoke Claude Code CLI",
  "enabled": true,
  "pluginConfig": {
    "cli_path": "claude",
    "default_timeout": 1800,
    "default_idle_timeout": 180,
    "continue_last_session": false,
    "permission_mode": "bypassPermissions"
  }
}
```

### 4.3 Field Descriptions
- `cli_path`: The command name or absolute path of the Claude Code CLI binary (default `"claude"`).
- `default_timeout`: Default hard wall-clock timeout in seconds (default `1800`, dynamically inherited from `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when running inside an Emailclaw session).
- `default_idle_timeout`: Default inactivity heartbeat timeout in seconds with zero `stream-json` events before terminating a stalled process (default `180`).
- `continue_last_session`: Whether to continue the external last session by default (`-c` / `--continue`, default `false` for strict session isolation).
- `permission_mode`: Default permission mode for automated execution (default `"bypassPermissions"`).

---

## 5. Agent Tool Calling Contract (Tool Schema)

| Parameter | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `prompt` | String | **Yes** | - | Task description or prompt sent to Claude Code CLI via `claude -p --output-format stream-json --verbose [OPTIONS] [PROMPT]`. |
| `cli_path` | String | No | `claude` | Path or binary name for the Claude Code CLI executable. |
| `model` | String | No | `null` | Optional model for the current session passed via `--model` (e.g. `sonnet`, `opus`, `haiku`, `fable`, or a full model name). Omit or leave empty to use the Claude Code default model. |
| `effort` | String | No | `null` | Optional effort level for the current session passed via `--effort` (`low`, `medium`, `high`, `xhigh`, or `max`). Omit or leave empty to use the Claude Code default effort. |
| `permission_mode` | String | No | `null` | Optional permission mode passed via `--permission-mode` (e.g. `bypassPermissions`, `auto`, `plan`, `acceptEdits`, `dontAsk`, `manual`). |
| `timeout_seconds` | Integer | No | `1800` (or Agent config) | Optional hard wall-clock timeout limit in seconds. Inherits `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when omitted. |
| `idle_timeout_seconds` | Integer | No | `180` | Optional inactivity timeout in seconds without any `stream-json` event before terminating a stalled Claude Code process. |
| `extra_args` | String | No | `null` | Additional CLI flags (e.g. `--dangerously-skip-permissions`, `--verbose`, `--bare`). Do not include `-c`, `--continue`, `-r`, or `--resume` unless explicitly requested by the user. |
| `continue_last_session` | Boolean | No | `false` | Whether to pass `-c`/`--continue` to continue the most recent external conversation in the directory. Defaults to `false` for strict project/session isolation; set `true` ONLY when explicitly requested. |
| `conversation` | String | No | `null` | Optional previous Claude Code `session_id` from the current Emailclaw session to pass via `--resume` (*Resume a conversation by session ID or name*). Takes precedence over `-c`/`--continue`. |
| `new_session` | Boolean | No | `false` | Set `true` to force a brand-new isolated Claude Code session even if the current Emailclaw session already has a cached `session_id`. |

### Session Isolation & Dual-Layer Timeout Rules
1. **Strict isolation on first call**: On the first call in a new Emailclaw project or session without a cached/historical Claude Code `session_id`, neither `-c`, `--continue`, `-r`, nor `--resume` is passed, preventing cross-project context pollution and cold-cache token penalties.
2. **Same-session continuation**: As soon as Claude Code emits its `system/init` NDJSON event containing `session_id`, the ID is cached per `projectId::sessionId` so subsequent turns (and retries after timeout) automatically pass `--resume <ID>`.
3. **Explicit `-c` / `new_session`**: Pass `continue_last_session=true` only when explicitly resuming an external Claude Code session via `-c`; pass `new_session=true` to reset and start a fresh session.
4. **Dual-layer timeout & graceful shutdown**: Every NDJSON line resets the `idle_timeout_seconds` watchdog while `timeout_seconds` bounds total wall-clock duration. On timeout, `process.destroy()` (`SIGTERM`) is sent first for a 5-second grace period before escalating to `destroyForcibly()` (`SIGKILL`), and any captured `session_id` (surfaced as `conversation_id`) + `last_stage_summary` are returned for seamless resumption.

---

## 6. Examples

### Agent Invocation Request:
```json
{
  "prompt": "Refactor DatabaseManager.java to optimize connection pooling",
  "model": "sonnet",
  "permission_mode": "bypassPermissions",
  "timeout_seconds": 60,
  "continue_last_session": true
}
```

### Native ToolResultBlock Return:

The tool returns an AgentScope-native `ToolResultBlock` directly, preventing double JSON serialization:
- **`state`**: `ToolResultState.SUCCESS` (successful execution) or `ToolResultState.ERROR` (on failure, timeout, or invalid prompt).
- **`output`**: A `TextBlock` with clean structured JSON for the LLM to inspect:
  ```json
  {
    "status": "completed",
    "modifiedFiles": ["DatabaseManager.java"],
    "summary": "Optimized connection pooling by configuring HikariCP maximumPoolSize and leakDetectionThreshold."
  }
  ```
- **`metadata`**: System and execution metrics for tracing and auditing:
  ```json
  {
    "exitCode": 0,
    "timedOut": false,
    "workingDirectory": "/path/to/your/project"
  }
  ```
