# Emailclaw User Manual
<a href="https://emailclaw.email/">Official Website (emailclaw.email)</a> ·
<a href="./Emailclaw-User-Manual-zh.md">中文版</a>
## 1. Before You Start

Emailclaw allows you to use AI Agents via email. It is recommended to use a dedicated email account and enable IMAP, SMTP, and an app-specific password/authorization code with that email service provider. Please do not put your personal primary email password, model API keys, or other secrets into the email body or forward them to others.

For the first time use, you need to complete four things: install the application, configure the model Provider, create or confirm the default Agent, and configure and enable the Emailclaw Channel.

## 2. Installation

### 2.1 Using Release Packages (Recommended)

The release process builds desktop installation packages for the following platforms. Please visit <https://github.com/emailclaw/emailclaw/releases/> to download the latest version installation package:

| Platform | Asset Type | Installation Method |
| --- | --- | --- |
| Windows | `.exe` | Double-click to install after downloading, and follow the setup wizard |
| macOS | `.dmg` | Open the disk image and drag the application to the "Applications" folder |
| Linux Portable Deployment | `.tar.gz` | Execute  `mkdir -p ~/.local/ && cd ~/.local/ && wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.tar.gz && tar -xzf emailclaw-linux-latest.tar.gz -C ~/.local/ --no-same-owner`. Launch **Emailclaw** by running `~/.local/emailclaw/bin/emailclaw` |
| Debian/Ubuntu Linux | `.deb` | Execute `wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.deb && sudo apt install ./emailclaw-linux-latest.deb`. Launch **Emailclaw** from the application menu or by running `/opt/emailclaw/bin/emailclaw` |

### 2.2 Native Linux Automated Install Script & Industrial-Grade Docker Compose Deployment

For physical Linux machines, cloud servers (VPS), or NAS devices, automated installer scripts and containerized deployment provide the fastest and most reliable setup:

#### Option A: Native Linux Automated Install Script (Recommended for Personal Linux)

The official automated install script detects the CPU architecture (amd64 / arm64), verifies prerequisites, downloads and extracts the release package to `~/.local/emailclaw`, and optionally registers a systemd user service for auto-start on boot:

```bash
# 1. Desktop GUI Mode: Install and launch desktop interface immediately
curl -fsSL https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/install.sh | bash

# 2. Server Headless Daemon Mode: Install and register as headless background service (--service)
curl -fsSL https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/install.sh | bash -s -- --service

# 3. Install Only Mode: Install without launching immediately
curl -fsSL https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/install.sh | bash -s -- --no-run
```

#### Option B: Industrial-Grade Docker Compose Deployment (Recommended for 24/7 Cloud Servers)

Ideal for cloud instances, VPS, and private servers requiring unattended continuous daemon execution:
* **Self-Contained Minimal Runtime**: Based on standard `ubuntu:26.04`, utilizing the bundled runtime from jpackage. **No external JDK installation is required on the host or in the container**.
* **Headless Browser & CJK Font Support**: Includes pre-installed Google Chrome Stable and multilingual fonts (`fonts-noto-cjk`, Color Emoji), ensuring full compatibility with Playwright web extraction and anti-bot evasions.
* **Production Sandbox & Process Reaping**: Runs as an unprivileged user (`emailclaw:1000`) following least privilege principles. Uses `dumb-init` as PID 1 to gracefully catch `SIGTERM` signals and shut down cleanly without leaving zombie processes.
* **Resource Safeguards**: Pre-allocates `shm_size: 2gb` to avoid Chromium crashes and configures log rotation (50MB per file, 5 files max).

**Quickstart**:

```bash
# 1. Create deployment directory and download deployment files
mkdir -p emailclaw-docker && cd emailclaw-docker
curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/Dockerfile
curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/docker-compose.yml
curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/.env.example
cp .env.example .env

# 2. Build and launch the container daemon
docker compose up -d

# 3. View live runtime logs
docker compose logs -f
```

Container data and configuration files are persisted inside the Docker named volume `emailclaw_data` (mapped to `/data`, corresponding to `EMAILCLAW_HOME`). For complete details, see the [deploy documentation](../deploy/README.md).

### 2.3 Building from Source

Use this section only if you need to compile it yourself. Building requires JDK 25, Maven, and the packaging capabilities of the corresponding platform.

```sh
mvn -B package -DskipTests
```

The build configuration will generate a shaded JAR and use `jpackage` to generate platform installation packages. The default profile for the Linux project will additionally generate an app-image and a `.tar.gz`. GitHub Actions will run the corresponding profiles on Windows, macOS, and Linux respectively when tagging; for local builds, please use an environment consistent with your operating system.

## 3. First Launch and Model Configuration

1. Launch the Emailclaw desktop application.
2. Open **Settings / Models**, configure your model Providers (Base URL, API Key, and allowed model IDs), and select your **Default LLM**.
3. Open **Settings / Agents** to inspect `Default Agent` (fresh installations start cleanly with `Default Agent`; you can also click **+ Create Agent** and optionally pick a preset **Template** such as `Planner`, `Executor`, `Reviewer`, or `Synthesizer`).
4. Choose the Agent's primary model, optional fallback model, and **Execution Mode** (`INHERIT`, `SINGLE`, or `ORCHESTRATOR`), then write its system prompt and responsibilities.
5. Set the Agent as the default Agent; email tasks will be received by the default Agent.

If a fallback Provider/model is configured, the system can retry or fall back according to the Agent settings when the primary model call fails. Please do a simple test using the desktop chat first to confirm that the model credentials and network connection are correct.

### 3.1 Dual-Model Orchestrator Configuration (Orchestrator Model + Executor Model)

Emailclaw supports **Orchestrator Mode** as an orthogonal **Model / Execution Profile** across **Desktop, Email, CLI, and Cron**—pairing a larger, smarter **Orchestrator Model** (planning, design decisions, review, and artifact delivery) with a faster, cheaper **Executor Model** (codebase searches, file edits, builds, tests, and background curation) to achieve top-tier quality for fewer tokens.

#### 1. Four-Tier Routing Precedence

Every turn resolves its effective execution mode and model pair in strict priority order:

| Priority | Scope | Where Configured | Persistence |
| --- | --- | --- | --- |
| **P1 (Highest)** | **Per-Call Override** | `emailclaw run --mode orchestrator --orchestrator-model ... --executor-model ...` | Single invocation |
| **P2** | **Per-Conversation Override** | Chat model picker (**Use Orchestrator** checkbox) or CLI `/model orchestrator` / `/model single` | SQLite `chat_sessions` (never mutates `AgentInfo`) |
| **P3** | **Per-Agent Binding** | **Settings / Agents** → `Execution Mode` + optional Orchestrator/Executor overrides | `~/emailclaw/.config/agents.json` |
| **P4 (Default)** | **Global Orchestrator Settings** | **Settings / Models → Orchestrator Settings** | `~/emailclaw/.config/global-config.json` |

> [!TIP]
> **Graceful Degradation**: If Orchestrator Mode is requested but the configured `Executor Model` (and any `Executor Fallback`) is unavailable or its provider is not authorized, Emailclaw automatically degrades that turn to `SINGLE` mode with an informational hint instead of failing the request.

#### 2. Configuring Orchestrator in the Desktop App

- **Global Setup (`Settings / Models → Orchestrator Settings`)**:
  1. Toggle **Enable Orchestrator by default** if you want all `INHERIT` agents/sessions to use Orchestrator Mode automatically.
  2. Pick your **Orchestrator Model** (and optional reasoning **Effort**: `auto`, `low`, `medium`, or `high`).
  3. Pick your **Executor Model**, or click **Auto-suggest fast model** to automatically select a ready fast/flash/mini model from your authorized providers.
  4. Tune orchestration options as needed:
     - **Delegation**: `STRICT` *(recommended default — answers pure Q&A and lightweight reads directly, while enforcing `executor` delegation for all file edits and shell/build/test commands across all model families)* or `ADAPTIVE` *(retains mutating tools on Orchestrator and lets the model decide when to delegate)*.
     - **Engine**: `SUBAGENT_DELEGATION` *(default, cross-provider safe)* or `IN_SESSION_PHASE_SWITCH` *(same-protocol-family single-stream engine)*.
     - **Escalate after failures** (`1–5`, default `2`): consecutive Executor tool/command failures before tools are stripped and a structured diagnostic report is returned to the Orchestrator.
     - **Max parallel** (`1–6`, default `3`): concurrency cap on parallel `agent_spawn` worker calls.
     - **Route compaction & background curation to Executor Model** *(checked by default)*: automatically offloads conversation compaction, Layer 2 memory curation (`MemoryCuratorService`), Layer 3 dialectic user modeling (`DialecticUserModelingService` & `query_user_model`), skill curation (`EmailclawSkillCuratorService`), and post-turn experience reflection (`ExperienceReflectionService`) to the low-cost Executor Model.
  5. Click **Save Orchestrator Settings** (or **Enable for Current Agent** to immediately enable `ORCHESTRATOR` mode on the active Agent).
- **Per-Conversation Toggle (`ChatView` Model Picker)**:
  - Open the model button in the Chat toolbar. The pinned top **Orchestrator** card displays the active `Planner -> Executor` pair, a **Use Orchestrator** checkbox, and an **Orchestrator Settings** button.
  - Checking **Use Orchestrator** and clicking **OK** enables Orchestrator Mode for the **current conversation only** (without altering the Agent's default model or other sessions). Clicking any single model in the **FREE** / **PRO** list automatically unchecks **Use Orchestrator** and switches that conversation to single-model mode.
  - To change the global Orchestrator or Executor models, click **Orchestrator Settings** in the same card.
- **Per-Agent Binding (`Settings / Agents`)**:
  - Edit any Agent to set **Execution Mode** (`INHERIT`, `SINGLE`, or `ORCHESTRATOR`) and optional per-agent Orchestrator/Executor model overrides.

#### 3. Execution Engines & Guardrails

| Engine | Best For | How It Works | Safety & Compatibility |
| --- | --- | --- | --- |
| **`SUBAGENT_DELEGATION`** *(Default)* | Cross-provider pairs (e.g., Gemini/Claude Planner + DeepSeek/Flash Executor) & long tasks | Orchestrator delegates to isolated leaf `executor` and strictly read-only `explorer` subagents (overrides built-in `general-purpose`). | Full `PathPolicy` & toolkit reconciliation on every worker; leaf subagents cannot spawn nested agents or call `deliver_artifact`; `CTX_FORCE_SYNC` guarantees email/cron turns wait for all workers before replying. |
| **`IN_SESSION_PHASE_SWITCH`** *(Optional)* | Same-protocol-family pairs (e.g., Gemini Pro + Gemini Flash, OpenAI Pro + Mini, DashScope Max + Flash) | Switches models inside a single conversation stream (`PLANNING → EXECUTING → ESCALATED / REVIEWING`) with zero subagent cold-start. | Enforces same-protocol-family validation (auto-falls back to `SUBAGENT_DELEGATION` across vendors), strips cross-model `ThinkingBlock` signatures, pins `PlanMode` to Orchestrator, and aligns compaction window to `min(orchestratorWindow, executorWindow) - 20k`. |

#### 4. Subagent Stage Cards & Token Savings Analytics

- **Collapsible Stage Cards (`ChatView`)**: During Orchestrator runs, contiguous subagent thinking and tool-call blocks are grouped into default-collapsed stage cards showing the worker badge (`⚡ executor` or `🔍 explorer`), model pill, tool-call count, and status (`✓ Done` or `⚠ Review`). Click any card to inspect nested tool calls and file diffs without cluttering the main conversation.
- **Role-Attributed Token Dashboard (`Settings / Token Usage`)**: Every model call is attributed to its real `(providerId, modelId, modelRole)` (`orchestrator`, `executor`, `explorer`, or `single`) in SQLite. The **Orchestrator Efficiency & Token Offload** card summarizes Orchestrator vs. Executor/Explorer token share, worker offload percentage, and conservative estimated flagship cost savings alongside role-tagged trend lines.

## 4. Configuring the Emailclaw Channel

Find **Emailclaw** in **Channels** and open the configuration page. You can use your own email, or follow the interface instructions to register if the system-provided email function is available and you are authorized.

### 4.1 Using Your Own Email

Fill in the following items:

- **Email Address**: The email address used by Emailclaw to send and receive tasks.
- **Email Password**: App-specific password, authorization code, or the credentials required by the email service.
- **IMAP Host / Port / SSL / STARTTLS**: Incoming mail server parameters.
- **SMTP Host / Port / SSL / STARTTLS**: Outgoing mail server parameters.
- **Poll Interval**: Inbox polling interval, minimum 5 seconds, default 30 seconds.
- **Allowed Senders**: Email addresses allowed to send tasks to the Agent, one per line.

Common addresses like Gmail, Outlook, iCloud, 163, 126, QQ, Foxmail, Yahoo, etc., will automatically match preset parameters. If your service provider is not among the presets, please query your service provider for IMAP/SMTP parameters and fill them in manually.

After saving the configuration, enable Emailclaw on the channels page. The system will start polling the mailbox in the background. It is strongly recommended to only add addresses you trust to the allowed senders list.

### 4.2 Using the System-Provided Emailclaw Channel Service

The prerequisite is that you have sent an email to otp@emailclaw.email to obtain a one-time password, and you fully agree to the Emailclaw Channel Service Agreement:
1. The Service Provider reserves all rights, and may suspend or change the terms of this agreement at any time without prior notice.
2. The Service Provider provides no quality guarantee for the services provided. The Service Provider shall not be held liable for any direct or indirect damages arising from the use of this service.
3. The Emailclaw Channel only provides email channel services, and does not provide email storage services. All sent or received emails will be completely and irrecoverably deleted from the server after 15 minutes.
4. If a user registers for the Emailclaw Channel service provided by the system but does not use the service for more than 100 consecutive days, the Service Provider will delete the user's service.
5. By using this service, you agree to comply with all applicable local and international laws and regulations.

Just fill in the following items:

- **Registration Email**: The email address used to register for the service.
- **One-time Password**: The obtained one-time password credential.

After saving the configuration, enable Emailclaw on the channels page. The system will start polling the mailbox in the background. The allowed sender is simply your own email.

### 4.3 Configuration File Location (For Service Mode or Troubleshooting)

The default application home directory is:

- Linux/macOS: `~/emailclaw`
- Windows: `%USERPROFILE%\emailclaw`

It can be changed via the Java system property `emailclaw.home` or the environment variable `EMAILCLAW_HOME`. Channel configurations are located in `.config/channels.json`; Providers, Agents, projects, and cron jobs are also saved in the same `.config/` directory. It is preferred to use the graphical interface to modify configurations. Before manually editing, please back up and stop concurrent modifications.

### 4.4 Manually Modifying the Configuration File channels.json (Headless Service / Docker Mode)

On headless Linux servers (`emailclaw --service` mode) or in containerized Docker environments where no GUI is available, all email channel configurations are managed by directly editing `~/.emailclaw/.config/channels.json` (or `/data/.config/channels.json` inside containers).

#### 1. Using Your Own Email
When using a personal or corporate mailbox (such as Gmail, Outlook, QQ, 163, etc.), declare the connection parameters inside the `mailboxes` list:
```json
{
  "emailclaw": {
    "mailboxes": [
      {
        "id": "my-mailbox-01",
        "name": "Work Email",
        "enabled": true,
        "emailAddress": "your-account@example.com",
        "emailPassword": "YOUR_APP_PASSWORD",
        "imapHost": "imap.example.com",
        "imapPort": 993,
        "imapSsl": true,
        "smtpHost": "smtp.example.com",
        "smtpPort": 465,
        "smtpSsl": true,
        "allowlistSenders": ["admin@example.com"]
      }
    ]
  }
}
```

#### 2. Using the System-Provided Emailclaw Channel Service (Automated Background Registration)

If you wish to use the dedicated `@emailclaw.email` service provided by the system (having obtained an OTP from `otp@emailclaw.email` and agreed to the Service Agreement), you do not need any complex CLI interaction. The system automatically initializes `channels.json` with a placeholder `"mailboxes" : [ ]` under `emailclaw`. Simply insert your `registrantEmail` and `oneTimePassword` into the list:

```json
[
  {
    "id": "emailclaw",
    "name": "Emailclaw",
    "pluginConfig": {
      "mailboxes": [
        {
          "registrantEmail": "your-personal@example.com",
          "oneTimePassword": "YOUR_ONE_TIME_PASSWORD"
        }
      ]
    }
  }
]
```

During service startup or routine scheduled polling cycles, the daemon's `processOneTimePasswordRegistrations` routine automatically handles the registration:
1. **Retry Storm Elimination**: Before making the authentication request, the background service unconditionally purges `oneTimePassword` from the configuration map. Even if the network times out or the OTP is invalid, it will never repeatedly hammer the authentication endpoint.
2. **Automatic Allowlist Authorization**: Upon successful authentication, the system automatically appends your `registrantEmail` to the mailbox's `allowlistSenders` list, granting you immediate access to dispatch instructions to the Agent.
3. **Account Allocation & Preset Binding**: Once the allocated credentials are confirmed, the daemon populates `emailAddress` (e.g., `user***@emailclaw.email`) and the secure random `emailPassword`, automatically binding standard IMAP (993) and SMTP (465) configurations via built-in presets.
4. **State Persistence Write-Back**: The daemon marks the configuration snapshot as modified and automatically persists the updated structure back to `channels.json` on disk.

> [!IMPORTANT]
> **Automated Credential Write-Back Note**:
> After manually saving `registrantEmail` and `oneTimePassword` into `channels.json`, **you only need to wait about one minute** (the daemon's background polling and snapshot verification cycle is approximately 30 to 60 seconds) to see the automatically populated `emailAddress` and `emailPassword` appear directly in `channels.json`. No daemon restart is required—the channel becomes active and ready for work immediately!

## 5. The Most Important Usage: New Subject Means New Project

### 5.1 Initiating a Task

1. Send an email with a **brand new subject** from an allowed sender email to the email configured for Emailclaw.
2. State the goal, background, deliverables, and constraints in the email body; you may attach a single attachment up to 10 MB when materials are needed.
3. Upon receiving it, the system will create an independent task session and project, and reply with an email containing a TaskId at the end of the subject.
4. Reply directly to this email, **keeping the TaskId at the end of the subject**, and supplement with "start execution" or further instructions.
5. The Agent works in the same thread and emails the results back; please continue to reply in this thread for follow-up inquiries.

Example:

```text
To: my-agent@example.com
Subject: Organize competitor abstract for August product review

Please read the three materials in the attachment and output a one-page abstract in Chinese:
1. Three common trends;
2. Differences of each product;
3. Two suggestions for the product team.
```

After receiving the TaskId, please reply to the system email instead of re-entering the same subject. Sending a new subject without a TaskId will create another project, which is exactly how different tasks are isolated.

### 5.2 Continuing, Switching, and Ending Tasks

- **Continue the same task**: Reply to the email with the original TaskId, writing only the new requirements in the body.
- **Start another task**: Create a new email and write a new subject. It gets a new session, project directory, and context.
- **Forward an email**: Forwarded content is usually identified as a blockquote; please clearly write the action you want the Agent to complete this time at the top of the email.
- **Attachment delivery**: When the Agent generates files to send, the result email can include attachments. Keeping the project makes it easier to view files and history later in the local interface.

## 6. Email Approval: Let the Agent Ask Before Doing

When an Agent is about to execute a sensitive tool call, Emailclaw can send an approval email. The email will specify the tool, parameter summary, risk description, and a four-digit confirmation code.

- Only replying with the corresponding four-digit code in the email indicates consent to this operation.
- No reply, replying with wrong content, replying in other threads, or waiting for a timeout will all be considered a rejection.
- The approval code itself will not be sent to the model as a regular question, so it will not pollute the task context.

For initial deployment, it is recommended to set the Agent's permission mode to `default` or `explore`. Only after fully understanding the tool behavior should you consider `accept_edits` or higher permissions; do not use `bypass` for untrusted email inputs.

In **Orchestrator Mode** under `default` or `accept_edits` permissions, guarded tool calls triggered inside an `executor` subagent never deadlock in background confirmation: Emailclaw's `SubagentApprovalEscalationMiddleware` intercepts unapproved `ASK` actions, returns an `[APPROVAL_REQUIRED]` report to the parent Orchestrator, and lets the parent invoke the guarded action on the main session—triggering the native 4-digit email approval flow (or Desktop approval dialog) and persisting approved `ALLOW` rules for subsequent subagent steps.

## 7. Projects, Files, and Automation

### Projects and Files

Each new subject task has a corresponding project. You can view the project directory, session logs, and attachments in **Projects** and **Files**. Please place the files that need to be modified by the Agent in the authorized project/workspace; if the files are not within the allowed directories, the system may deny access, which is part of the security boundary.

### Cron Jobs

Create scheduled tasks in **Cron Jobs / Automations**, select the project, Agent, task prompt, and Cron expression. You can set the maximum concurrency and the execution count countdown to prevent slow tasks from piling up. Common 6-field expression examples:

```text
0 0 9 * * ?       # Every day at 09:00
0 0/30 * * * ?    # Every 30 minutes
0 0 17 ? * FRI    # Every Friday at 17:00
```
For users unfamiliar with Cron expressions, a fully graphical interface is provided for easy operation. In addition, the system provides a skill named Cron (by default all Agents have this skill), and you can also tell the Agent to configure Cron for the current Task in the Task conversation (note: not Chat conversation).

Cron jobs usually read the latest configuration and reschedule; after modifications, you should still check the task list and execution history to confirm they actually took effect.

## 8. Skills, MCP, and Plugins

Enable suitable operational instructions for tasks in **Skills**, add vetted tool services in **MCP**, and manage extensions in **Plugins**. Plugins can add tools, models, hooks, interfaces, or extra channels, but the default product workflow remains centered around the Emailclaw Channel.

Third-party plugins have the potential for code execution and network access. Install only from trusted sources, read their permissions and configuration instructions, and verify them first on a test account or a low-privilege Agent. Developers can refer to the `plugin-samples/PLUGIN_DEVELOPER_GUIDE.md` and `plugin-samples/invokeAntigravityCli` examples in the repository.

### 8.1 Bridging Four Top-Tier AI CLI Tools (Email as the Sole Universal Bridge)

Emailclaw natively integrates with the industry's four premier AI coding and reasoning command-line tools via modular plugins:
- **`invokeAntigravityCli`**: Executes Google Antigravity CLI (`agy`) in headless print mode (`--output-format json`) for automated coding and project generation, supporting `conversation` (`--conversation`), `model` (`--model`), and `effort` (`--effort`: `low|medium|high|xhigh|max`).
- **`invokeClaudeCodeCli`**: Executes Anthropic Claude Code CLI (`claude -p --output-format json`) for automated code analysis, debugging, and precision refactoring, supporting `conversation` (`--resume <ID>`), `model` (`--model`), and `effort` (`--effort`: `low|medium|high|xhigh|max`).
- **`invokeCodexCli`**: Executes OpenAI Codex CLI (`codex exec --json`) for autonomous non-interactive coding and reviews, supporting `conversation` (`codex exec resume <ID>`), `model` (`-m`), and `effort` (`-c model_reasoning_effort="<none|minimal|low|medium|high|xhigh>"`).
- **`invokeOpencodeCli`**: Executes OpenCode CLI (`opencode`) for running open-source and multi-model coding sessions.

#### Core Advantage: Email Is the Universal Bridge Everyone Already Has (Zero Extra Apps)
Traditional AI CLI tools require developers to remain in front of a terminal or configure complex mobile SSH keys, terminal emulators, and network tunneling. Emailclaw completely redefines this workflow:
1. **Zero App Overhead**: Everyone already has an email app on their smartphone, tablet, or work laptop. You never need to install proprietary chat apps, remote desktop viewers, or terminal software.
2. **Asynchronous & Anywhere**: When traveling or in meetings, simply send an email to your Agent's address (e.g., *"Please invoke the invokeAntigravityCli tool to analyze dependencies and write a parser script"*). Emailclaw invokes the CLI inside an isolated project directory on your machine or cloud server, packages the results, and returns complete output and code artifacts straight to your inbox thread.

#### Installation: Drop In to Enable, Zero-Downtime Hot-Reload
Enabling these tools is as simple as copying the compiled plugin JAR:
```bash
# Copy the tool plugin JAR files into your runtime plugins directory:
cp emailclaw-plugin-tool-invokeAntigravityCli-1.0.1.jar ~/emailclaw/plugins/
cp emailclaw-plugin-tool-invokeClaudeCodeCli-1.0.1.jar ~/emailclaw/plugins/
cp emailclaw-plugin-tool-invokeCodexCli-1.0.1.jar ~/emailclaw/plugins/
cp emailclaw-plugin-tool-invokeOpencodeCli-1.0.1.jar ~/emailclaw/plugins/
```
> [!IMPORTANT]
> **No Need to Restart Emailclaw!**
> Emailclaw features dynamic filesystem monitoring for plugins. Once a JAR file is copied into `~/emailclaw/plugins`, the system automatically hot-loads, parses SPI registrations, and enables the new tool in seconds—whether running the graphical desktop application or the headless background systemd daemon.

#### Industrial-Grade PathResolver and Environment Enrichment
Official installation scripts for CLI tools frequently place executables in user-specific locations such as `$HOME/.local/bin` (e.g. `agy`, `claude`) or `$HOME/.opencode/bin` (e.g. `opencode`). These paths are often missing from the default `PATH` of non-login shells and systemd services.
- **Automated Discovery**: Every CLI plugin includes a dedicated `PathResolver` strategy that expands tilde (`~`), inspects system environment variables, scans the system `PATH`, and probes well-known candidate directories.
- **Subprocess PATH Enrichment**: Before launching the process, the runner enriches the subprocess environment `PATH` with the executable's directory and standard local bin paths, guaranteeing that internal toolchains (such as Node, Python, and Git) resolve without `error=2: No such file or directory` issues.

#### Session Continuity (`conversation`) and Optional `model` / `effort` Controls
`invokeAntigravityCli`, `invokeClaudeCodeCli`, and `invokeCodexCli` all support structured multi-turn session management and optional per-session model and reasoning-effort overrides (all three parameters may be omitted or left blank to use CLI defaults):

| Tool | Session Resumption (`conversation`) | Default Fallback (`continue_last_session=true`) | Model Override (`model`) | Reasoning Effort (`effort`) | Structured Output & Returned ID |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **`invokeAntigravityCli`** | `--conversation <ID>` (*Resume a previous conversation by ID*) | `-c` (equivalent to `--continue`) | `--model <MODEL>` | `--effort <low\|medium\|high\|xhigh\|max>` | `--output-format json` (`conversation_id`) |
| **`invokeClaudeCodeCli`** | `--resume <ID>` (*Resume a conversation by session ID or name*) | `-c` (equivalent to `--continue`) | `--model <MODEL>` | `--effort <low\|medium\|high\|xhigh\|max>` | `--output-format json` (`session_id`) |
| **`invokeCodexCli`** | `codex exec resume [OPTIONS] <ID> [PROMPT]` | `codex exec resume --last` | `-m <MODEL>` | `-c model_reasoning_effort="<none\|minimal\|low\|medium\|high\|xhigh>"` | `--json` JSONL (`thread_id`) |

**Session selection rules enforced across these tools:**
1. **New session requested**: When you explicitly ask the agent to start a new CLI session, the tool omits `-c`/`--continue`/`--conversation` (for `agy`), `-c`/`--continue`/`-r`/`--resume` (for `claude`), or `resume`/`--last`/`<SESSION_ID>` (for `codex`) by setting `continue_last_session=false` and omitting `conversation`.
2. **Resume by historical CLI session ID**: When you do not request a new session and a session/thread ID returned by `agy` (`conversation_id`), `claude` (`session_id`), or `codex` (`thread_id`) is present in conversation history, the agent passes it via `conversation`, which takes precedence over `-c` / `resume --last` (and automatically strips conflicting `-c`/`--continue`/`--last` flags from `extra_args`).
3. **Continue most recent session**: When you do not request a new session and no historical CLI session ID exists, the tool defaults to `continue_last_session=true` (`-c` for `agy` and `claude`; `resume --last` for `codex`).

### 8.2 Hermes Closed-Loop Skill Self-Evolution System

Traditional AI agents rely on static, manually written skill definitions and fixed prompts. They cannot learn from operational mistakes, adapt to new project workflows, or accumulate domain expertise over time. Emailclaw introduces an industrial-grade **Closed-Loop Skill Self-Evolution System** inspired by [Hermes Agent](https://github.com/nousresearch/hermes-agent), transforming the agent from a static tool-caller into a continually evolving system that gets smarter, cleaner, and faster the longer you use it.

```text
┌────────────────────────────────────────────────────────────────────────────────────────┐
│                        Hermes Closed-Loop Evolution Flow                               │
│                                                                                        │
│   ┌────────────────────────┐      ┌────────────────────────┐      ┌──────────────────┐ │
│   │ 1. Turn Execution      │─────►│ 2. Post-Turn Reflection│─────►│ 3. Draft Staging │ │
│   │ (Multi-step / Recovery)│      │    (Sub-Agent Distill) │      │ skills/_drafts/  │ │
│   └────────────────────────┘      └────────────────────────┘      └────────┬─────────┘ │
│                                                                            │           │
│                                      Security Scan (SAFE) ◄────────────────┘           │
│                                                │                                       │
│                                                ▼                                       │
│   ┌────────────────────────┐      ┌────────────────────────┐                           │
│   │ 5. In-Place Live Patch │◄─────│ 4. Progressive Catalog │                           │
│   │    & Daily Audit Log   │      │    & Runtime Telemetry │                           │
│   └────────────────────────┘      └────────────┬───────────┘                           │
│                                                │                                       │
│                                                ▼                                       │
│   ┌────────────────────────────────────────────────────────────────────────────────┐   │
│   │ 6. Background Skill Curator Daemon (Scheduled Execution)                       │   │
│   │    • Phase 1: Lifecycle State Machine (ACTIVE ──► STALE ──► ARCHIVED)          │   │
│   │    • Phase 2: LLM Umbrella Consolidation (Prefix Clustering ──► Umbrella Skill)│   │
│   └────────────────────────────────────────────────────────────────────────────────┘   │
└────────────────────────────────────────────────────────────────────────────────────────┘
```

#### 8.2.1 The Closed-Loop Self-Evolution Lifecycle

1. **Autonomous Experience Reflection (`ExperienceReflectionService`)**:
   - Following every conversational turn or email task execution, the system evaluates task complexity (multi-step tool sequences, exception recovery traces, and substantive artifact generation).
   - If significant reusable experience is detected and the per-agent reflection cooldown has elapsed, Emailclaw dispatches an asynchronous reflection sub-agent equipped with `propose_skill` and `skill_manage`.
   - The sub-agent synthesizes the workflow into a clean, standardized Markdown skill saved in `skills/_drafts/<skill-name>/SKILL.md`.

2. **Security Promotion Gate (`SkillPromotionGate` & `SkillSecurityScanner`)**:
   - Candidate skill drafts do not immediately execute in production. Every draft is automatically scanned by `SkillSecurityScanner` for malicious constructs, dangerous system commands, and privilege escalation vulnerabilities.
   - Verdicts are categorized into `SAFE`, `CAUTION`, and `DANGEROUS`. Only drafts with a `SAFE` verdict are promoted into the active workspace directory (`skills/<skill-name>/SKILL.md`), registered in `.emailclaw-skill.json`, and enabled.

3. **Progressive Disclosure & Telemetry Tracking (`SkillVisibilityFilter` & `SkillUsageStore`)**:
   - Traditional agents dump thousands of tokens of skill bodies into the system prompt, causing prompt pollution and excessive token costs. Emailclaw uses **Progressive Disclosure**: only skill names, brief descriptions, and trigger tags are injected into the system prompt.
   - When the agent determines a task requires a specific skill, it invokes the built-in `read_skill_detail` tool to load the complete instruction body on-demand.
   - Every view, execution, and patch is tracked inside `skills/.usage.jsonl`:
     - `useCount`: Number of times the skill was called by the agent.
     - `viewCount`: Number of times the skill definition was inspected via progressive disclosure.
     - `patchCount`: Number of live patches applied to the skill.
     - `lastUsedAt`: Timestamp of the latest invocation.

4. **In-Place Live Patching & Immutable Audit Logging (`SkillManageTool`)**:
   - If a skill definition encounters an edge case, API change, or outdated instruction during task execution, the agent can live-patch the skill directly using the `skill_manage` tool (`action="patch"`).
   - Patch operations perform atomic file replacements with automatic backup rollbacks. Every mutation is immutably logged into daily audit files at `skills/.audit/YYYY-MM-DD.jsonl` for enterprise accountability and compliance.

5. **Background Curator Daemon (`EmailclawSkillCuratorService`)**:
   Emailclaw runs a background curator daemon (`emailclaw-skill-curator-daemon`) across all agent workspaces to maintain workspace hygiene:
   - **Phase 1 (Lifecycle State Machine)**: Evaluates usage telemetry from `.usage.jsonl`. Skills with zero uses exceeding `staleAfterDays` (default: 14 days) transition from `ACTIVE` to `STALE`. Skills remaining stale beyond `archiveAfterStaleDays` (default: 14 days) are automatically transitioned to `ARCHIVED` and moved to `skills/.archive/<name>-<timestamp>`.
   - **Phase 2 (LLM Umbrella Consolidation)**: When an agent accumulates multiple fragmented sub-skills sharing a common hyphenated prefix (e.g. `hermesmail-draft`, `hermesmail-send`, `hermesmail-search`, `hermesmail-verify`), the Curator groups them and prompts the LLM to synthesize a unified `<prefix>-umbrella` skill. The redundant sub-skills are cleanly moved into `.archive/`, dramatically reducing catalog clutter while expanding agent capability.

#### 8.2.2 Cross-Session SQLite FTS5 Search (Hybrid CJK Tokenization)

Emailclaw integrates a high-performance cross-session retrieval engine powered by SQLite FTS5:
- **Zero-Dependency Hybrid CJK Tokenizer (`CjkFtsTokenizer`)**: Breaks Chinese, Japanese, and Korean text into overlapping bigrams (e.g. `"邮件代理"` → `"邮件 件代 代理"`) alongside boundary unigrams and normalized alphanumeric tokens. This enables accurate, instant substring and phrase matching in SQLite FTS5 without requiring external C libraries or native dictionary binaries.
- **BM25 with Exponential Time-Decay Scoring**: Search results from `session_messages_fts` and `memory_notes_fts` are ranked using an industrial-grade composite score:
  $$\text{FinalScore} = \text{BM25Score} \times 0.5^{\Delta t_{\text{days}} / 30.0}$$
  Recent conversations receive higher ranking priority while preserving deep historical relevance.
- **On-Demand Search Tools**: The agent is provided with `@Tool(name = "session_search")` and `@Tool(name = "memory_search")` to recall historical decisions, configurations, and past email outcomes across months of usage.

#### 8.2.3 Honcho Dual-Peer Dialectic User Modeling

To ensure the agent adapts deeply to each user's unique habits, tone, and implicit preferences, Emailclaw integrates a Honcho-inspired dual-peer Hegelian dialectic modeling engine (`DialecticUserModelingService`):
- **Hegelian Dialectic Loop**: Atomic observations from conversational interactions are recorded as claims (`USER` and `AGENT` peers). When opposing signals emerge, the service resolves them into a higher-order synthesis (`Thesis → Antithesis → Synthesis`).
- **Dynamic Context Snapshots**: The resolved syntheses are automatically rendered into prompt-cache-friendly Markdown documents:
  - `USER.md`: Captures user communication preferences, coding conventions, project constraints, and domain terminology.
  - `PROFILE.md`: Captures the agent's behavioral contract, tone guidelines, and operational boundaries.
- These files are persisted in the agent's workspace and dynamically injected into the system prompt inside `<user_peer_profile>` and `<agent_peer_contract>` tags.

#### 8.2.4 Managing Skill Lifecycle in the Desktop Interface (SkillsView)

In the Emailclaw desktop UI, navigate to the **Skills** tab to manage the full self-evolution lifecycle:
- **Lifecycle Badges**: Each skill card displays a distinctive color-coded badge:
  - <span style="background-color:#dcfce7;color:#15803d;padding:2px 8px;border-radius:4px;font-weight:600;">ACTIVE</span>: The skill is healthy, frequently used, and active in the agent's catalog.
  - <span style="background-color:#fef3c7;color:#b45309;padding:2px 8px;border-radius:4px;font-weight:600;">STALE</span>: The skill has not been used within the decay threshold and is pending potential archiving.
  - <span style="background-color:#f3f4f6;color:#6b7280;padding:2px 8px;border-radius:4px;font-weight:600;">ARCHIVED</span>: The skill was retired by the Curator and moved to `.archive/`. The card is displayed with dimmed opacity.
  - <span style="background-color:#dbeafe;color:#1d4ed8;padding:2px 8px;border-radius:4px;font-weight:600;">DRAFT</span>: Newly synthesized candidate skill under staging.
- **Telemetry Counter Row**: Displays live statistics directly on the card: `Uses: X · Views: Y · Patches: Z`.
- **State Filter Dropdown**: Easily filter the view by choosing `All States`, `ACTIVE`, `STALE`, `ARCHIVED`, or `DRAFT`.
- **1-Click Restore Action**: For any skill marked as `ARCHIVED`, the card's toggle button automatically changes to **Restore**. Clicking **Restore** immediately moves the skill directory out of `.archive/` back into active workspace storage, resets its state to `ACTIVE`, and re-enables it for task execution without requiring any manual terminal operations.

## 9. Linux Background Service: A Complete Installation Guide for PC Beginners

This section applies to Ubuntu, Debian, and other Debian-based Linux distributions using **systemd**. The background service is suitable for users who want their computer to automatically receive task emails after booting: it has no desktop window, but runs the Emailclaw Channel, cron jobs, and Agents continuously. You still interact with it via email.

> This section applies to the `.tar.gz` and `.deb` files in the release package. It does not apply to macOS, Windows, nor to minimal containers without systemd or some WSL environments. If you only want to use it by opening a graphical window on your own computer, please skip this section and install it in the standard desktop manner.

### 9.1 Understand What Happens After Installation First

| Item | What Happens |
| --- | --- |
| Program | Installs to `/opt/emailclaw/`; a symlink is created at `~/.local/bin/emailclaw` |
| Account | No dedicated system account; the service runs under your own Linux user |
| Service | Creates the user-level unit `~/.config/systemd/user/emailclaw.service` |
| Data Directory | Uses the same `~/emailclaw` directory as the desktop app; no separate service directory |
| Boot Startup | Enables `loginctl enable-linger` and registers the service for the installing user |

This means the service configuration and the `~/emailclaw` you use when you log into the desktop are **the same directory**. Configurations made in the desktop interface are automatically available to the service; no copying or ownership changes are needed.

### 9.2 Pre-installation Checklist

Prepare the following:

1. A 64-bit Ubuntu/Debian computer or server, with internet access.
2. The Linux `.tar.gz` or `.deb` file downloaded from the project Release, e.g., `emailclaw-linux-latest.tar.gz` or `emailclaw-linux-latest.deb`.
3. A dedicated email account with IMAP and SMTP enabled, and the **app-specific password/authorization code** for that email.
4. A usable model Provider's API Key.

The method to open the terminal is usually pressing <kbd>Ctrl</kbd> + <kbd>Alt</kbd> + <kbd>T</kbd>. In the commands below, the `$` at the beginning is just a prompt, **do not type the `$` itself**.

First, confirm the system uses systemd:

```sh
ps -p 1 -o comm=
```

If the output is `systemd`, you can continue. If not, please use the normal desktop mode or seek assistance from someone familiar with Linux service management for deployment.

### 9.3 Install the Package

**Method A — `.tar.gz` (recommended, sudo-free)**

Download and extract the archive to your home directory:

```sh
mkdir -p ~/.local/ && cd ~/.local/
wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.tar.gz
tar -xzf emailclaw-linux-latest.tar.gz -C ~/.local/ --no-same-owner
```

The archive contains a `~/.local/emailclaw/` directory with the binary at `~/.local/emailclaw/bin/emailclaw`. You can run the desktop application directly:

```sh
~/.local/emailclaw/bin/emailclaw
```

To set up the **headless background service**,  passes --service parameter to activate Service mode and create the systemd unit manually:

```sh
mkdir -p ~/.config/systemd/user

cat > ~/.config/systemd/user/emailclaw.service << EOF
[Unit]
Description=emailclaw Background Daemon Service
After=network.target

[Service]
Type=simple
Environment="JAVA_OPTS=-Xms256m -Xmx512m -XX:+UseG1GC"
ExecStart=$HOME/.local/emailclaw/bin/emailclaw --service
TimeoutStopSec=20
Restart=on-failure
RestartSec=5s
LimitNOFILE=65535

[Install]
WantedBy=default.target
EOF
```

**Method B — `.deb` (requires sudo)**

The `.deb` installer runs the same steps automatically (symlink, systemd unit, linger):

```sh
cd ~/Downloads
wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.deb
sudo apt install ./emailclaw-linux-latest.deb
```

Please do not delete the installation package, at least keep it until the service test passes. Launch **Emailclaw** from the application menu or by running `/opt/emailclaw/bin/emailclaw`.

### 9.4 Prepare Configuration with the Desktop Interface (Recommended and Best for Beginners)

If installed on a computer with a desktop environment, first launch **Emailclaw** from the application menu or by running `~/.local/emailclaw/bin/emailclaw` (Method A) or `/opt/emailclaw/bin/emailclaw` (Method B), and complete the steps from the earlier sections of this manual:

1. In **Providers**, add the model service, API Key, and model ID.
2. In **Agents**, select or create the default Agent, and choose the model.
3. In **Channels → Emailclaw**, fill in the dedicated email, app password, IMAP/SMTP parameters, and allowed senders; save and enable the channel.
4. Close desktop Emailclaw.

These configurations are saved to `~/emailclaw`, which is the **same directory** the background service uses, so you do not need to copy anything.

### 9.5 Enable the Background Service

All commands below require **no sudo**. Enable and start the service:

```sh
loginctl enable-linger "$USER"
systemctl --user daemon-reload
systemctl --user enable --now emailclaw
```

The first command keeps the service running even when you log out, and makes it start automatically at boot. The second reloads the user manager to pick up the new unit file. The third registers the service to start on boot and starts it immediately.

If you used Method A (tar.gz), the daemon is now ready. If you used Method B (`.deb`), the installer already ran these commands for you.

Confirm the configuration is in place:

```sh
ls -la ~/emailclaw/.config
```

Normally you will see `providers.json`, `agents.json`, `channels.json`, etc., because the desktop configuration you made in section 9.4 is already stored here.

If your machine has multiple users, each of them can enable their own independent instance with the same commands; every instance keeps its own `~/emailclaw` configuration and data.

### 9.6 Start, Verify, and Test the Service

Check the status (if you ran the enable command in section 9.5, the service is already running):

```sh
systemctl --user status emailclaw
```

Seeing `Active: active (running)` means the service has started. Confirm it starts at boot:

```sh
systemctl --user is-enabled emailclaw
```

An output of `enabled` means it will automatically start when the computer reboots. To view the real-time runtime log, execute:

```sh
journalctl --user -u emailclaw -f
```

Keep this terminal window open, and send an email with a **new subject** from an allowed sender email to the Agent's email. You will receive a reply for the first time with a TaskId creating the file; reply to this email without altering the TaskId at the end of the subject. Once you confirm you can receive the Agent's result email, just press <kbd>Ctrl</kbd> + <kbd>C</kbd> to stop the "view log" command, **it will not stop the Emailclaw service**.

The Emailclaw email channel actively connects to the IMAP/SMTP server, so you do not need to open inbound ports in your router or cloud firewall to receive emails; but the computer must be able to access your model Provider and email service provider.

### 9.7 Daily Management Commands

All commands are **sudo-free**:

| What you want to do | Command |
| --- | --- |
| Check if running | `systemctl --user status emailclaw` |
| Start | `systemctl --user start emailclaw` |
| Stop | `systemctl --user stop emailclaw` |
| Restart (recommended after modifying configuration) | `systemctl --user restart emailclaw` |
| View the last 100 lines of log | `journalctl --user -u emailclaw -n 100 --no-pager` |
| View log in real-time | `journalctl --user -u emailclaw -f` |
| Disable start on boot | `systemctl --user disable emailclaw` |
| Enable start on boot | `systemctl --user enable emailclaw` |

After modifying the configuration in `~/emailclaw`, running `systemctl --user restart emailclaw` is the easiest way to ensure the settings are reloaded.

### 9.8 Common Troubleshooting: Check in this order

1. `status` shows `failed`: First run `journalctl --user -u emailclaw -n 100 --no-pager`, look from the bottom up for `ERROR`, `authentication`, `permission denied`, or network errors.
2. Log shows email authentication failed: Check if IMAP/SMTP is enabled, if the app-specific password is used, and if the email address matches the server/port/SSL settings.
3. Service runs but does not process emails: Check if the channel is enabled in `~/emailclaw/.config/channels.json`, if the sender email is in the allowed list, and confirm the configuration exists in your own `~/emailclaw/`.
4. Log shows model authentication or model does not exist: Check the API Key, Base URL, and model ID in `~/emailclaw/.config/providers.json`, and if the default Agent selected the correct Provider/model.
5. `Failed to connect to bus` or `Unit emailclaw.service could not be found`: The user manager may not be running or the service is not enabled for this user. Run `loginctl enable-linger "$USER"` and retry `systemctl --user enable --now emailclaw`. If the unit file itself is missing, check that the installation extracted files correctly: for `.tar.gz` the binary should be at `~/.local/emailclaw/bin/emailclaw`, for `.deb` it should be at `/opt/emailclaw/bin/emailclaw`.

### 9.9 Update, Backup, and Uninstall

Back up your data before updating. The backup file will be placed in your home directory:

```sh
systemctl --user stop emailclaw
tar -czf ~/emailclaw-backup.tar.gz ~/emailclaw --no-same-owner
systemctl --user start emailclaw
```

To update, extract the new `.tar.gz` over the existing `~/.local/emailclaw/` directory (for Method A), or reinstall the `.deb` (for Method B, which updates `/opt/emailclaw/`), then restart:

```sh
systemctl --user restart emailclaw
```

A regular uninstall stops and unregisters the service, but does not delete your data in `~/emailclaw`. If you installed via `.deb`:

```sh
sudo apt remove emailclaw
```

To permanently delete all Emailclaw data after uninstalling:

```sh
rm -rf ~/emailclaw
```

Note: `sudo apt purge emailclaw` only removes package files and leftover files from older versions. Because your data lives in your own home directory, purge does **not** delete `~/emailclaw`; delete it manually as shown above if needed.

## 10. Rich Terminal Experience: CLI Interactive Entrypoint & Automation Engine

While Emailclaw provides a rich desktop GUI and an unattended headless daemon (`--service`), many power users, developers, and sysadmins operate in remote servers, cloud containers, or SSH environments without X11/Wayland desktop displays. Emailclaw includes an industrial-grade **Command Line Interface (CLI)** powered by **JLine 4.5.0**, providing an interactive conversational REPL alongside headless batch-processing capabilities.

### 10.1 Quick Start & Launch Modes

The unified `emailclaw` executable supports dual execution paradigms:

| Launch Command | Mode | Primary Use Case |
| --- | --- | --- |
| `emailclaw cli` (or `-c`) | **Interactive REPL** | Full conversational terminal with JLine 4, autocomplete, and live streaming |
| `emailclaw run "<prompt>"` | **One-Off Batch Run** | Scripting, single-turn execution, CI/CD automation |
| `emailclaw run -p "<prompt>" --json` | **Structured Output** | Emits response event stream as structured JSON for programmatic pipelines |
| `emailclaw` (in headless Linux) | **Auto-Detection** | Automatically falls back to CLI mode when no desktop display server is found |

#### Command-Line Options:
```text
Usage:
  emailclaw [options]             Launch interactive desktop GUI (or CLI if headless)
  emailclaw cli [options]         Launch interactive CLI REPL session (JLine 4)
  emailclaw run <prompt>          Execute single prompt in non-interactive batch mode
  emailclaw service               Run in background headless daemon mode

Options:
  -p, --prompt <text>             Specify the prompt text to execute
  -a, --agent <id>                Target specific agent ID
  -s, --session <id>              Resume or attach to an existing session ID
  --mode <single|orchestrator>    Override execution mode for this run
  --orchestrator-model <p/m>      Override Orchestrator (planner) model for this run
  --executor-model <p/m>          Override Executor (worker) model for this run
  -q, --quiet                     Suppress headers and decorations in run mode
  --json                          Output response events as structured JSON
  -h, --help                      Show help and usage message
  -v, --version                   Show version information
```

---

### 10.2 Interactive REPL Ergonomics & Command History

When launched via `emailclaw cli`, the session opens with an informative welcome banner detailing the active version, agent, model, and workspace:

```text
  ╔═══════════════════════════════════════════════════════════════════╗
  ║                     EMAILCLAW AGENT CLI                           ║
  ║      The Ultimate Autonomous AI Agent for Modern Workflows        ║
  ╚═══════════════════════════════════════════════════════════════════╝

  Version:   v26.10.26   Agent: default   Model: qwen-max
  Workspace: /home/user/emailclaw
  Commands:  Type /help for commands, <TAB> for autocomplete, or /exit to quit.

emailclaw:default(main) > 
```

#### Terminal Capabilities:
- **Persistent Command History**: All inputs are automatically persisted in `~/emailclaw/.cli-history/history` with duplicate suppression (`HISTORY_IGNORE_DUPS`) and history expansion safety (`DISABLE_EVENT_EXPANSION`), ensuring that exclamation points (e.g. `!important`) are not misinterpreted as Bash history expansion.
- **Line Editing**: Full POSIX readline keybindings, including <kbd>Ctrl</kbd> + <kbd>A</kbd> (home), <kbd>Ctrl</kbd> + <kbd>E</kbd> (end), <kbd>Alt</kbd> + <kbd>F</kbd>/<kbd>B</kbd> (word forward/back), and <kbd>Ctrl</kbd> + <kbd>R</kbd> (reverse history search).
- **Graceful Interruption**: Pressing <kbd>Ctrl</kbd> + <kbd>C</kbd> during an active LLM generation or tool execution cancels the running turn cleanly via `ChatService.cancelRun` without killing the CLI process. Pressing <kbd>Ctrl</kbd> + <kbd>D</kbd> at the prompt cleanly saves history and exits.

---

### 10.3 Built-in Slash Commands

The CLI includes a built-in slash command interpreter. Commands are intercepted locally and never forwarded to LLMs:

| Slash Command | Parameters | Description |
| --- | --- | --- |
| `/help` (or `/?`) | None | Displays the formatted list of all available slash commands |
| `/session list` | None | Lists all conversation sessions for the current active agent |
| `/session new` | None | Creates and immediately switches to a fresh conversation session |
| `/session switch` | `<sessionId>` | Switches active context to an existing session ID |
| `/agent list` | None | Lists all configured agents and highlights the active one |
| `/agent switch` | `<agentId>` | Switches the current default agent |
| `/model list` (or `/model`) | None | Lists all configured providers as `providerId (providerName)` and their models |
| `/model status` | None | Displays active execution mode, Orchestrator/Executor model pair, engine strategy, and precedence source |
| `/model switch` | `<modelId>` or `<providerId>/<modelId>` or `<providerId>:<modelId>` | Switches model (and provider if qualified or auto-resolved) for current agent |
| `/model orchestrator` | `[<planner>] [<executor>]` or `settings` / `set-planner` / `set-executor` / `set-engine` | Enables Orchestrator mode for current session (with optional model overrides) or updates global Orchestrator settings |
| `/model single` | `[<providerId>/<modelId>]` | Switches current session to single-model mode (session-scoped) |
| `/model inherit` | None | Clears current session model overrides to inherit Agent/Global defaults |
| `/skills` | None | Inspects workspace-specific and shared pool skills |
| `/plan` | None | Displays current plan, overall goal, and subtask execution status |
| `/history` | `[count]` | Displays the last `n` messages from the active session (default: 5) |
| `/compact` | None | Requests active conversation memory compaction |
| `/clear` | None | Clears the terminal screen |
| `/exit` (or `/quit`) | None | Saves command history to disk and gracefully terminates the session |

#### Tab Autocompletion & Syntax Highlighting:
- Pressing <kbd>Tab</kbd> on `/` surfaces interactive candidate menus grouped by command category;
- Subcommands (such as `/session switch`, `/agent switch`, `/model switch`) support contextual second-word and argument autocompletion;
- Commands are highlighted in bold cyan, subcommands in yellow, and parameter strings in standard text in real time.

#### 10.3.1 Model Inspection & Switching Syntax (`/model`, `/model list`, `/model switch`)

Emailclaw's CLI provides first-class support for multi-provider environments. You can inspect all configured providers and models, or switch models either within the current provider or across different providers in a single command.

##### 1. Listing Configured Providers and Models (`/model` or `/model list`)
Executing `/model` or `/model list` queries all model providers configured in `~/emailclaw/.config/providers.json`. Each provider is displayed with its unique `providerId` followed by its human-readable `providerName`:

```text
── Configured Model Providers & Models ─────────────────────────
▶ Provider: aliyun (Alibaba Cloud DashScope) [Active Provider]
    * qwen-max                      | Name: Qwen Max
      qwen-plus                     | Name: Qwen Plus
      qwen-turbo                    | Name: Qwen Turbo
      qwen-coder-plus               | Name: Qwen Coder Plus
  Provider: deepseek (DeepSeek)
      deepseek-chat                 | Name: DeepSeek Chat (V3)
      deepseek-reasoner             | Name: DeepSeek Reasoner (R1)
  Provider: openai (OpenAI)
      gpt-4o                        | Name: GPT-4o
      gpt-4o-mini                   | Name: GPT-4o Mini
      o3-mini                       | Name: o3-mini

Syntax: /model switch <modelId>
        /model switch <providerId>/<modelId>
        /model switch <providerId>:<modelId>
```
- **Active Provider & Model**: Marked with `▶ Provider:` / `[Active Provider]` and a leading asterisk `*` in bold green.
- **Provider Header Format**: Clearly exposes `providerId (providerName)` (e.g., `aliyun (Alibaba Cloud DashScope)` or `deepseek (DeepSeek)`), allowing you to immediately identify the exact `providerId` needed for explicit provider switching.

##### 2. Model Switching Syntax (`/model switch`)
The parameter after `/model switch` supports three syntax variants:

###### Variant A: Plain Model ID (`/model switch <modelId>`)
When you supply a plain model ID without any provider prefix:
```bash
/model switch qwen-plus
```
1. **Current Provider Match**: The CLI first checks if `<modelId>` exists in the active agent's current provider. If matched, the agent switches to this model while staying on the current provider.
2. **Cross-Provider Auto-Resolution**: If the model is not found in the current provider, the CLI automatically searches across all other configured providers:
   - If the model uniquely belongs to another provider (for example, switching to `deepseek-chat` while the active provider is `aliyun`), the CLI **automatically switches both the agent's provider to `deepseek (DeepSeek)` and model to `deepseek-chat`**!
   - If the model exists under multiple providers (for example, if both `aliyun` and a custom gateway declare `gpt-4o`), the CLI halts and prints an error listing all candidate providers, prompting you to disambiguate using Variant B or C.
3. **Unlisted / Custom Model**: If the model is not found in any provider's model catalog, Emailclaw allows it as a custom model under the current provider and issues an informational notice.

###### Variant B: Slash Delimiter (`/model switch <providerId>/<modelId>`)
Explicitly specify both the target provider and model using a forward slash `/`:
```bash
/model switch deepseek/deepseek-chat
/model switch aliyun/qwen-coder-plus
/model switch openai/gpt-4o
```
The CLI verifies that `providerId` exists in your configured providers (case-insensitively). Upon match, it updates both `providerId` and `modelId` on the active agent, immediately persisting changes to `~/emailclaw/.config/agents.json`.

###### Variant C: Colon Delimiter (`/model switch <providerId>:<modelId>`)
Alternatively, specify the target provider and model using a colon `:` delimiter:
```bash
/model switch deepseek:deepseek-reasoner
/model switch aliyun:qwen-max
```
Both Variant B (`provider/model`) and Variant C (`provider:model`) follow the same rigorous validation and atomic configuration persistence.

##### 3. Tab Autocompletion for Models
Pressing <kbd>Tab</kbd> after `/model switch `, `/model orchestrator `, or `/model single ` dynamically inspects all configured providers and models in real time, offering Orchestrator subcommands (`settings`, `set-planner`, `set-executor`, `set-engine`) alongside both qualified (`providerId/modelId`) and plain (`modelId`) model suggestions.

#### 10.3.2 Managing Dual-Model Orchestrator Mode in CLI

Use the `/model` subcommands inside `emailclaw cli` to toggle Orchestrator Mode per session or update global defaults without editing JSON manually:

```bash
# Inspect active mode, resolved Planner/Executor models, engine strategy, and override source
/model status

# Enable Orchestrator Mode for the current session (inheriting global/agent pair)
/model orchestrator

# Enable Orchestrator Mode for the current session with a custom Planner (and optional Executor)
/model orchestrator gemini/gemini-3.1-pro-preview
/model orchestrator gemini/gemini-3.1-pro-preview deepseek/deepseek-chat

# Switch the current session back to single-model mode or clear session overrides
/model single gemini/gemini-3-flash-preview
/model inherit

# View or update global Orchestrator Settings
/model orchestrator settings
/model orchestrator set-planner gemini/gemini-3.1-pro-preview
/model orchestrator set-executor gemini/gemini-3-flash-preview
/model orchestrator set-engine subagent      # or: in-session
```

---

### 10.4 Real-time Streaming & Visual Cards

The CLI renders `ChatMessagePart` streaming events directly to the terminal using custom box-drawing characters:
- **Thinking Blocks**: Real-time reasoning tokens are rendered with a `💭 Thinking:` prefix in faint, italicized styling;
- **Tool Invocations**: Rendered as highlighted visual cards with input parameters:
  ```text
  ╭─ 🛠️  Tool Execution: shell_exec
  │  Input: {command=ls -la /tmp}
  ╰─────────────────────────────────────────────────────────────
  ```
- **Tool Results**: Completed tool outputs are summarized with timing and truncation protection:
  ```text
  ╭─ ✔️  Tool Result: shell_exec
  │  total 0
  │  drwxr-xr-x 2 user user 40 Nov  8 01:00 .
  ╰─────────────────────────────────────────────────────────────
  ```
- **Agent Text Output**: Smooth, typewriter-style token streaming with Turn latency summaries (e.g., `[Turn completed in 1.84s]`).

---

### 10.5 Human-in-the-Loop (HITL) Security Governance in Terminal

When the Agent attempts a sensitive operation (such as modifying critical configuration files or executing destructive commands), `GovernanceService` intercepts the action and pauses inference. The CLI immediately displays an interactive warning card:

```text
  ╔═══════════════════════════════════════════════════════════════════╗
  ║         ⚠️  SECURITY APPROVAL REQUIRED (Human-in-the-Loop)         ║
  ╠═══════════════════════════════════════════════════════════════════╣
  ║ Tool Name:  shell_exec                                            ║
  ║ Parameters: {command=rm -rf ./cache/*}                            ║
  ║ Session ID: sess_20261108_001                                     ║
  ╚═══════════════════════════════════════════════════════════════════╝
  [Y] Approve Once  [A] Always Allow Tool  [N] Reject
  Please confirm [y/a/N]: _
```

Entering `y` approves the single execution; entering `a` creates a session-wide allowance rule; entering `n` rejects the invocation. Inference resumes immediately with the decision recorded in audit logs.

---

### 10.6 Shell Scripting, Unix Pipelines & Headless CI/CD

The `run` subcommand allows Emailclaw to be embedded into shell scripts, CI/CD pipelines, and terminal pipes:

```bash
# 1. Pipe input from files or commands
cat build-error.log | emailclaw run -p "Analyze these compile errors and suggest fixes"

# 2. Quiet mode: Output only the agent's text response without banner or metadata
SUMMARY=$(emailclaw run "Extract bullet points from notes.txt" --quiet)

# 3. Structured JSON mode: Emit raw ChatMessagePart events for downstream JSON parsers (jq)
emailclaw run "List current project status" --json | jq '.[-1].text'

# 4. Dual-Model Orchestrator mode: Override planner & executor models for a single batch run
emailclaw run --mode orchestrator \
  --orchestrator-model gemini/gemini-3.1-pro-preview \
  --executor-model gemini/gemini-3-flash-preview \
  "Inspect failing unit tests, apply minimal fixes, and verify the Maven build"
```

---

### 10.7 Logging Isolation & Troubleshooting

To maintain a clean interactive screen, the CLI uses `JulLogIsolator` to strip console handlers from Java Util Logging (JUL) upon startup. All background logs (from Cron jobs, message buses, and polling routines) are safely redirected to:

```text
~/emailclaw/logs/cli-runtime.log
```

If you encounter unexpected behavior during a CLI session, inspect the runtime log file in another terminal:

```sh
tail -f ~/emailclaw/logs/cli-runtime.log
```

## 11. Frequently Asked Questions

### Why didn't the first email directly get a model answer?

Because it is used to create an independent session and project, and return a TaskId. Please reply to that email (keeping the TaskId) to start execution; this allows the same subject to reliably return to the same context.

### The Agent didn't process my email?

Check sequentially: whether the channel is enabled, if the sender is in the allowed list, if the mailbox allows IMAP/SMTP, if the app password is valid, if the server parameters are correct, and if there are authentication or network errors in the logs.

### Why is my reply considered a new task?

The TaskId at the end of the subject might have been deleted, modified, or line-wrapped/truncated by the email client. Directly reply to the system's reply and keep the entire subject intact; do not manually overwrite the UUID at the end.

### Why can't the Agent modify a certain file or execute a command?

It might not be within the authorized scope of the current project/workspace, or the current permission mode requires approval. Check the project directory and permission settings first, then explicitly authorize it under careful consideration.

### Can I use my own Provider?

Yes. When creating a Provider, fill in the Base URL, API Key, and model ID provided by the service provider. Ensure the selected model is compatible with the required tool calls, streaming output, or multimodal capabilities.

### How does the Agent autonomously create and improve skills over time?

Emailclaw runs the Hermes closed-loop self-evolution pipeline. When an agent completes a complex task or recovers from errors, an asynchronous reflection sub-agent distills the workflow into a candidate skill in `skills/_drafts/`. After passing the automated `SkillSecurityScanner`, the draft is promoted to active workspace skills. During execution, the agent can live-patch skills when instructions become outdated, while the background Curator automatically retires unused skills and consolidates fragmented sub-skills into unified umbrella skills.

### Where do archived skills go, and how do I restore them?

Inactive skills retired by the background Curator are moved to `<workspace>/skills/.archive/<name>-<timestamp>`. You can view them in the desktop application under **Skills** by selecting `ARCHIVED` in the state filter. To re-enable any archived skill, simply click the **Restore** button on its card; Emailclaw will automatically move it back to the active `skills/` directory, update its state to `ACTIVE`, and make it immediately available for future tasks.

### Can I use Emailclaw on remote servers or inside Docker containers without a desktop interface?

Yes! Emailclaw supports running as an unattended background service via `emailclaw service` (or registered as a systemd user daemon), or operating interactively in the terminal via `emailclaw cli`. You can also trigger one-off script runs with `emailclaw run "<prompt>"`. All sessions, workspaces, and configurations are shared under `~/emailclaw`.

### When should I choose `SUBAGENT_DELEGATION` vs `IN_SESSION_PHASE_SWITCH` for Orchestrator Mode?

Keep **`SUBAGENT_DELEGATION`** (the default) for most workloads: it isolates worker context to keep KV prompt caches clean, works across any combination of providers (such as a Gemini or Claude Planner paired with a DeepSeek or Flash Executor), and strictly separates read-only `explorer` and mutating `executor` workers. Choose **`IN_SESSION_PHASE_SWITCH`** only when both models belong to the **same protocol family** (for example, Gemini Pro + Gemini Flash) and you want zero subagent cold-start inside a single shared stream; if you configure cross-vendor providers with `IN_SESSION_PHASE_SWITCH`, Emailclaw automatically falls back to `SUBAGENT_DELEGATION` with an informational note.

### Where did the pre-seeded `planner`, `executor`, `reviewer`, and `synthesizer` agents go on fresh installations?

Because any Agent (including `Default Agent`) can now run in dual-model **Orchestrator Mode**, fresh installations start cleanly with only `Default Agent`. The 4 specialized role definitions (`Planner`, `Executor`, `Reviewer`, `Synthesizer`) are available as built-in presets in **Settings / Agents → + Create Agent → Template**. Existing installations with a persisted `agents.json` retain all of their existing agents completely untouched.

## 12. Security Checklist

- Use a dedicated email and an app-specific password.
- Only allow trusted senders; do not set the whitelist to public sources.
- API Keys are only stored in protected configurations, not written in emails or screenshots.
- Start with `explore` or `default` permission mode, keeping manual approval.
- Only install trusted Skills, MCP services, and plugins.
- Regularly back up `.config/`, projects, and important sessions, and check `logs/`.
