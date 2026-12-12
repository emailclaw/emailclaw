# Invoke Antigravity CLI Plugin Usage & Deployment Guide

The `invokeAntigravityCli` plugin is an industrial-grade **Tool Plugin** designed for Emailclaw. It enables autonomous AI Agents (built with AgentScope Java) to invoke the Google Antigravity CLI (`agy`) in headless print mode (`-p` / `--print`) and return structured JSON results immediately upon task completion.

---

## 1. Compilation & Packaging

To compile and produce the deployable plugin JAR file, navigate to the `plugin-samples` root directory and execute the Maven Reactor build command:

```sh
# Navigate to the plugin-samples root
cd plugin-samples

# Build and package invokeAntigravityCli using Maven Reactor
mvn -pl invokeAntigravityCli -am package
```

> **Important**: Do not execute `mvn clean compile` directly inside the `invokeAntigravityCli` directory without the parent reactor context, as local artifact resolution requires the reactor.

After packaging succeeds, the standalone shaded plugin JAR will be generated in `invokeAntigravityCli/target/`:
- **Artifact Path**: `invokeAntigravityCli/target/emailclaw-plugin-tool-invokeAntigravityCli-1.0.0.jar`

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
cp invokeAntigravityCli/target/emailclaw-plugin-tool-invokeAntigravityCli-1.0.0.jar ~/emailclaw/plugins/

# Windows (PowerShell)
Copy-Item invokeAntigravityCli\target\emailclaw-plugin-tool-invokeAntigravityCli-1.0.0.jar $HOME\emailclaw\plugins\
```

### Step 3: Verify Activation
- **Dynamic Hot-Loading (No Restart Required)**: Emailclaw's background directory watcher (scanning every 5 seconds) will automatically detect the new JAR, instantiate the plugin, and register the `@Tool` entry into the runtime registry. The console/log will report:
  ```
  INFO: Discovered external plugin: emailclaw-plugin-tool-invokeAntigravityCli
  INFO: Successfully registered Tool plugin: invokeAntigravityCli
  INFO: InvokeAntigravityCliPlugin started
  ```
- **Application Startup Loading**: If Emailclaw is not currently running, `PluginManager` will automatically scan `~/emailclaw/plugins/` and load the plugin during system bootstrap.

---

## 3. How to Use the Plugin in Emailclaw

### 3.1 Autonomous Agent Tool Invocations
Once loaded, `invokeAntigravityCli` is automatically registered into the Agent's active `Toolkit`.

During chat sessions or automated agent workflows, prompts that require code inspection, automated testing, or CLI execution will trigger the LLM to autonomously call `invokeAntigravityCli`. For example:
- *"Use invokeAntigravityCli to run unit tests and provide a JSON summary report"*
- *"Run Antigravity CLI to analyze code changes in the current project"*
- *"Execute agy headless mode to generate technical documentation in JSON"*

The tool will execute the CLI command in the background, extract clean JSON, and return it directly to the agent.

---

## 4. Configuration Options

If you wish to customize the executable path, default timeout, or permission policies, you can edit Emailclaw's configuration file.

### 4.1 Configuration File Location
- **Linux / macOS**: `~/emailclaw/.config/plugins.json` (or `tools.json` / `global-config.json`)
- **Windows**: `%USERPROFILE%\emailclaw\.config\plugins.json`

### 4.2 Configuration Example
```json
{
  "id": "emailclaw-plugin-tool-invokeAntigravityCli",
  "name": "Invoke Antigravity CLI",
  "enabled": true,
  "pluginConfig": {
    "cli_path": "agy",
    "default_timeout": 1800,
    "default_idle_timeout": 180,
    "dangerously_skip_permissions": true
  }
}
```

### 4.3 Field Descriptions
- `cli_path`: The command name or absolute path of the Antigravity CLI binary (default `"agy"`).
- `default_timeout`: Default hard wall-clock timeout in seconds (default `1800`, dynamically overridden by `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when running inside an Emailclaw session).
- `default_idle_timeout`: Default inactivity heartbeat timeout in seconds with zero `stream-json` events before terminating a stalled process (default `180`).
- `dangerously_skip_permissions`: Whether to automatically pass `--dangerously-skip-permissions` (default `true`, required for headless non-interactive runs).

---

## 5. Agent Tool Calling Contract (Tool Schema)

| Parameter | Type | Required | Default | Description |
| :--- | :--- | :--- | :--- | :--- |
| `prompt` | String | **Yes** | - | Task description or prompt sent to Antigravity CLI (`--output-format stream-json` is passed automatically unless overridden in `extra_args`). |
| `cli_path` | String | No | `"agy"` | Optional executable path for the `agy` binary. |
| `working_directory` | String | No | Project Base / `.` | Directory in which the CLI process executes. |
| `model` | String | No | `null` | Optional model for the current CLI session (`--model`, e.g. `gemini-2.5-pro`). Omit or leave empty to use the `agy` default model. |
| `effort` | String | No | `null` | Optional reasoning effort for the current CLI session (`--effort`: `low`, `medium`, `high`, `xhigh`, or `max`). Omit or leave empty to use the `agy` default effort. |
| `timeout_seconds` | Integer | No | `1800` (or Agent config) | Optional hard wall-clock timeout limit in seconds. Inherits `AgentConfiguration.effectiveTaskExecutionTimeoutSeconds()` when omitted. |
| `idle_timeout_seconds` | Integer | No | `180` | Optional inactivity timeout in seconds without any `stream-json` event before terminating a stalled CLI process. |
| `dangerously_skip_permissions` | Boolean | No | `true` | Whether to automatically pass `--dangerously-skip-permissions`. |
| `extra_args` | String | No | `null` | Additional CLI flags (e.g. `--verbose`). Do not include `-c` or `--continue` unless explicitly requested by the user. |
| `continue_last_session` | Boolean | No | `false` | Whether to pass `-c`/`--continue` to continue the globally most recent external `agy` conversation. Defaults to `false` for strict project/session isolation; set `true` ONLY when explicitly requested. |
| `conversation` | String | No | `null` | Optional previous `agy` `conversation_id` from the current Emailclaw session to pass via `--conversation` (*Resume a previous conversation by ID*). Takes precedence over `-c`/`--continue`. |
| `new_session` | Boolean | No | `false` | Set `true` to force a brand-new isolated `agy` session even if the current Emailclaw session already has a cached `conversation_id`. |

### Session Isolation & Dual-Layer Timeout Rules
1. **Strict isolation on first call**: On the first call in a new Emailclaw project or session without a cached/historical `agy` `conversation_id`, neither `-c`, `--continue`, nor `--conversation` is passed, preventing cross-project context pollution and cold-cache token penalties.
2. **Same-session continuation**: As soon as `agy` emits its first `stream-json` event containing `conversation_id`, the ID is cached per `projectId::sessionId` so subsequent turns (and retries after timeout) automatically pass `--conversation <ID>`.
3. **Explicit `-c` / `new_session`**: Pass `continue_last_session=true` only when explicitly resuming an external `agy` session via `-c`; pass `new_session=true` to reset and start a fresh session.
4. **Dual-layer timeout & graceful shutdown**: Every NDJSON line resets the `idle_timeout_seconds` watchdog while `timeout_seconds` bounds total wall-clock duration. On timeout, `process.destroy()` (`SIGTERM`) is sent first for a 5-second grace period before escalating to `destroyForcibly()` (`SIGKILL`), and any captured `conversation_id` + `last_stage_summary` are returned for seamless resumption.

---

## 6. Examples

### Agent Invocation Request:
```json
{
  "prompt": "Run unit tests and return summary metrics as JSON",
  "working_directory": "/home/user/workspace/project-alpha",
  "model": "gemini-2.5-pro",
  "timeout_seconds": 120,
  "dangerously_skip_permissions": true
}
```

### Native ToolResultBlock Return:

The tool returns an AgentScope-native `ToolResultBlock` directly, preventing double JSON serialization:
- **`state`**: `ToolResultState.SUCCESS` (successful execution) or `ToolResultState.ERROR` (on failure, timeout, or invalid prompt).
- **`output`**: A `TextBlock` with clean structured JSON for the LLM to inspect:
  ```json
  {
    "test_suite": "user-service",
    "total": 42,
    "passed": 42,
    "failed": 0,
    "duration_ms": 1540
  }
  ```
- **`metadata`**: System and execution metrics for tracing and auditing:
  ```json
  {
    "exitCode": 0,
    "timedOut": false,
    "workingDirectory": "/home/user/workspace/project-alpha"
  }
  ```

