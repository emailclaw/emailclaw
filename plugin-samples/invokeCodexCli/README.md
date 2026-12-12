# Invoke Codex CLI Plugin Usage & Deployment Guide

The `invokeCodexCli` plugin is an industrial-grade **Tool Plugin** designed for Emailclaw. It enables autonomous AI Agents (built with AgentScope Java) to invoke the Codex CLI via `codex exec [OPTIONS] [PROMPT]` non-interactively and return structured JSON results immediately upon task completion.

---

## 1. Compilation & Packaging

To compile and produce the deployable plugin JAR file, navigate to the `plugin-samples` root directory and execute the Maven Reactor build command:

```sh
# Navigate to the plugin-samples root
cd plugin-samples

# Build and package invokeCodexCli using Maven Reactor
mvn -pl invokeCodexCli -am package
```

> **Important**: Do not execute `mvn clean compile` directly inside the `invokeCodexCli` directory without the parent reactor context, as local artifact resolution requires the reactor.

After packaging succeeds, the standalone shaded plugin JAR will be generated in `invokeCodexCli/target/`:
- **Artifact Path**: `invokeCodexCli/target/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar`
- **Release Path**: `invokeCodexCli/release/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar`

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
cp invokeCodexCli/target/emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar ~/emailclaw/plugins/

# Windows (PowerShell)
Copy-Item invokeCodexCli\target\emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar $HOME\emailclaw\plugins\
```

### Step 3: Verify Activation
- **Dynamic Hot-Loading (No Restart Required)**: Emailclaw's background directory watcher (scanning every 5 seconds) will automatically detect the new JAR, instantiate the plugin, and register the `@Tool` entry into the runtime registry. The console/log will report:
  ```
  INFO: Discovered external plugin: emailclaw-plugin-tool-invokeCodexCli
  INFO: Successfully registered Tool plugin: invokeCodexCli
  INFO: InvokeCodexCliPlugin started
  ```
- **Application Startup Loading**: If Emailclaw is not currently running, `PluginManager` will automatically scan `~/emailclaw/plugins/` and load the plugin during system bootstrap.

---

## 3. How to Use the Plugin in Emailclaw

### 3.1 Autonomous Agent Tool Invocations
Once loaded, `invokeCodexCli` is automatically registered into the Agent's active `Toolkit`.

During chat sessions or automated agent workflows, prompts that require code refactoring, automated coding, file explanation, or CLI execution will trigger the LLM to autonomously call `invokeCodexCli`. For example:
- *"Refactor the authentication module using Codex CLI"*
- *"Run Codex CLI to review recent code changes against the repository"*
- *"Use invokeCodexCli to generate a database migration script"*

The tool executes:
```bash
codex exec --skip-git-repo-check "Refactor the authentication module"
```
in the background with the project working directory set on the process, closes standard input immediately to prevent stdin blocking, extracts clean JSON (supporting JSON objects, arrays, and JSON Lines streams), and returns it directly to the agent.

---

## 4. Configuration Options

If you wish to customize the executable path or default timeout, you can edit Emailclaw's configuration file.

### 4.1 Configuration File Location
- **Linux / macOS**: `~/emailclaw/.config/plugins.json` (or `tools.json` / `global-config.json`)
- **Windows**: `%USERPROFILE%\emailclaw\.config\plugins.json`

### 4.2 Configuration Example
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

### 4.3 Field Descriptions
- `cli_path`: The command name or absolute path of the Codex CLI binary (default `"codex"`).
- `default_timeout`: Default hard wall-clock timeout in seconds (default `1800`, dynamically inherited from `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when running inside an Emailclaw session).
- `default_idle_timeout`: Default inactivity heartbeat timeout in seconds with zero JSONL events before terminating a stalled process (default `180`).
- `continue_last_session`: Whether to continue the external last session by default (default `false` for strict session isolation).

---

## 5. Agent Tool Calling Contract (Tool Schema)

| Parameter | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `prompt` | String | **Yes** | - | Task description or prompt sent to Codex CLI via `codex exec --json [OPTIONS] [PROMPT]`. |
| `cli_path` | String | No | `codex` | Path or binary name for the Codex CLI executable. |
| `model` | String | No | `null` | Optional model for the current Codex CLI session passed via `-m/--model` (e.g. `gpt-5`, `o3-mini`). Omit or leave empty to use the Codex default model. |
| `effort` | String | No | `null` | Optional reasoning effort for the current Codex CLI session passed via `-c model_reasoning_effort="<effort>"` (`none`, `minimal`, `low`, `medium`, `high`, or `xhigh`). Omit or leave empty to use the Codex default effort. |
| `sandbox` | String | No | `null` | Optional sandbox mode policy passed via `-s` (e.g. `read-only`, `workspace-write`, `danger-full-access`). Only applied when starting a new session. |
| `timeout_seconds` | Integer | No | `1800` (or Agent config) | Optional hard wall-clock timeout limit in seconds. Inherits `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when omitted. |
| `idle_timeout_seconds` | Integer | No | `180` | Optional inactivity timeout in seconds without any JSONL event before terminating a stalled Codex process. |
| `extra_args` | String | No | `null` | Additional CLI flags (e.g. `--dangerously-bypass-approvals-and-sandbox`, `--ephemeral`). Do not include `resume` or `--last` unless explicitly requested by the user. |
| `continue_last_session` | Boolean | No | `false` | Whether to pass `resume --last` to continue the globally most recent external Codex session. Defaults to `false` for strict project/session isolation; set `true` ONLY when explicitly requested. |
| `conversation` | String | No | `null` | Optional previous Codex `thread_id` (UUID or thread name) from the current Emailclaw session to resume via `codex exec resume [OPTIONS] <SESSION_ID> [PROMPT]`. Takes precedence over `--last`. |
| `new_session` | Boolean | No | `false` | Set `true` to force a brand-new isolated Codex thread even if the current Emailclaw session already has a cached `thread_id`. |

### Session Isolation & Dual-Layer Timeout Rules
1. **Strict isolation on first call**: On the first call in a new Emailclaw project or session without a cached/historical Codex `thread_id`, neither `resume`, `--last`, nor a session ID is passed, preventing cross-project context pollution and cold-cache token penalties.
2. **Same-session continuation**: As soon as Codex emits its `thread.started` JSONL event containing `thread_id`, the ID is cached per `projectId::sessionId` so subsequent turns (and retries after timeout) automatically pass `codex exec resume <SESSION_ID>`.
3. **Explicit `--last` / `new_session`**: Pass `continue_last_session=true` only when explicitly resuming an external Codex session via `--last`; pass `new_session=true` to reset and start a fresh thread.
4. **Dual-layer timeout & graceful shutdown**: Every JSONL line resets the `idle_timeout_seconds` watchdog while `timeout_seconds` bounds total wall-clock duration. On timeout, `process.destroy()` (`SIGTERM`) is sent first for a 5-second grace period before escalating to `destroyForcibly()` (`SIGKILL`), and any captured `thread_id` (surfaced as `conversation_id`) + `last_stage_summary` are returned for seamless resumption.

---

## 6. Examples

### Agent Invocation Request:
```json
{
  "prompt": "Refactor DatabaseManager.java to optimize connection pooling",
  "model": "gpt-5",
  "sandbox": "workspace-write",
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
