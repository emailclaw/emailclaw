<p align="center">
  <img src="./docs/imgs/logo.jpg" alt="Emailclaw" width="280"/>
</p>

<h1 align="center">Emailclaw</h1>

<p align="center">
  <strong>Email in. Work out. The Ultimate Java-Powered AI Agent for Email Lovers!</strong><br />
  A local-first AI Agent that uses email as its default interactive entry point and subjects as project boundaries.
</p>

<p align="center">
  <a href="https://emailclaw.email/">Official Website (emailclaw.email)</a> ·
  <a href="./docs/Emailclaw-User-Manual.md">Installation & Usage</a> ·
  <a href="./README-zh.md">中文版</a>
</p>

## See It in Action: From Inbox to Automation                                                                                                                                                        
                                                                                                                                                                                                     
<p align="center">
  <img src="./docs/imgs/demo-scheduled-task.gif" alt="Emailclaw Demo" width="100%"/>
</p>

Create tasks and scheduled automation in 5 simple steps:
1. **Get OTP:** Send an email to `otp@emailclaw.email` to get a one-time password.
2. **Configure:** Enter your registration email and OTP in Emailclaw settings. You'll receive your Agent Email (e.g., `YOUR-AGENT@emailclaw.email`).
3. **Send Task:** Send your task to the Agent Email (e.g., "Please tell me the latest global AI technology news").
4. **Confirm:** Reply to the confirmation email with the TaskId to start the work. You will receive the task results.
5. **Schedule:** Reply to the thread to convert it (e.g., "Please convert this task into a scheduled task, with the runtime hours set to 7, 12, 17 and 23"). Emailclaw will automatically run it for


## Strict Isolation: Email In, Work Out                                                                                                        
                                                                                                                                               
<p align="center">                                                                                                                             
  <img src="./docs/imgs/demo-competitive-summary.gif" alt="Project Isolation Demo" width="100%"/>                                              
</p>                                                                                                                                           
                                                                                                                                               
When an email is received, a `projectId` is explicitly passed to the Agent, forcing its sandbox and file tools to bind to a dedicated
     `projects/<projectId>` directory.
                                                                                                                                               
1. **Task Submission:** User sends an email with a new subject and 3 markdown attachments, requesting an analysis.                             
2. **Initialization:** Emailclaw creates a new project based on the "New subject, new project" rule. User confirms.                            
3. **Agent Execution:** The Agent analyzes the materials, generates the result, and replies with the new markdown file attached.               
4. **Physical Isolation:** On the file system, all 3 user files and the 1 generated file are securely stored in the project's exclusive directory,
     completely isolated from other projects.



## Why Emailclaw?

Emailclaw puts AI Agents into an inbox everyone is familiar with. It doesn't treat email as just another chat channel, but rather treats the email subject as a clear boundary for a specific task:

> **New Subject, New Project.**

A new subject email without a valid TaskId will create an independent task session, a project record, and a project directory. The system replies with an email attaching a TaskId; once the user replies directly to this email, subsequent messages, attachments, and Agent work will stay within the same task. To start a different piece of work, simply write a new subject.

This makes Emailclaw especially suitable for email lovers and those who need to maintain clear contextual boundaries between research, writing, code review, reporting, customer replies, and automated tasks.

## Core Features

- **Email-first**: Uses IMAP to receive tasks and SMTP to return results. No need to learn or migrate to new instant chat apps.
- **Subject-level Project Isolation**: New Subject, New Project; TaskId binds email threads, session history, and project directories.
- **Local-first**: Configurations, projects, sessions, attachments, workspaces, logs, and plugins are saved on machines you control.
- **Controlled Agent Actions**: Models, tools, Skills, MCP, cron jobs, and plugins can be composed; high-risk tool calls can be approved via a 4-digit confirmation code in email.
- **Dual-Model Orchestrator (`Orchestrator Model` + `Executor Model`)**: Pairs a larger, smarter planning/review model with a faster, cheaper execution model as an orthogonal execution profile across Email, Desktop, CLI, and Cron—supporting isolated `SUBAGENT_DELEGATION` (default, cross-provider safe) and opt-in same-family `IN_SESSION_PHASE_SWITCH`, automatic failure & HITL escalation, background auxiliary offload, collapsible stage cards, and role-attributed Token savings analytics.
- **Rich Terminal Experience (JLine 4.5.0 CLI)**: Full-featured interactive REPL and automation batch runner (`emailclaw cli`, `emailclaw run "<prompt>"`). Engineered on JLine 4.5.0 with real-time thinking/tool-call streaming, slash commands (`/session`, `/agent`, `/model`, `/skills`, `/plan`), tab autocompletion, syntax highlighting, persistent command history (`~/emailclaw/.cli-history`), isolated JUL runtime logging, and interactive Human-in-the-Loop (HITL) tool execution approval.
- **Suitable for Long-running**: Supports Linux headless service mode, boot startup, Cron automation, and log troubleshooting.
- **Universal Bridge to Top AI CLIs**: Uses everyday email as a zero-friction bridge (no extra mobile or desktop apps required) to orchestrate and drive cutting-edge AI coding and agent CLI tools, including **Google Antigravity CLI (`agy`)**, **Anthropic Claude Code CLI (`claude`)**, **OpenAI Codex CLI (`codex`)**, and **OpenCode CLI (`opencode`)**.
- **Hermes Closed-Loop Skill Self-Evolution & Dialectic Memory**: Breaks away from static prompt configurations by implementing an autonomous self-learning closed loop: *Experience Distillation → Skill Creation (with Security Promotion Gates) → Usage Telemetry → In-Place Live Patching → Background Curator Archiving & LLM Umbrella Consolidation*. Coupled with SQLite FTS5 (CJK-aware) cross-session search and Honcho dialectic user modeling.
- **Extensible**: Based on Java SPI and external JAR plugins; extensible for tools, Providers, hooks, MCP, UI, and channels.
- **Powered by AgentScope Java**: Utilizes AgentScope Java 2.0's Agent, model, event, tool, permission, and Harness capabilities.

## How It Works

```text
Your Inbox
  │  Send a new subject email
  ▼
Emailclaw Channel
  │  Creates session + project, replies with TaskId
  ▼
Reply to the same email (keeping TaskId)
  │
  ▼
Agent reasons in an isolated workspace, calls controlled tools, generates results
  │
  ▼
Results, attachments, or approval requests return to the original email thread
```

The first new subject email is used to establish a stable task boundary; it will not immediately trigger a model call. Please reply to Emailclaw's response email and keep the complete TaskId at the end of the subject.

## Quick Start

### 1. Install Release Package

The release process builds desktop installation packages for the following platforms. Please visit <https://github.com/emailclaw/emailclaw/releases/> to download the latest version installation package:

| Platform | Asset Type | Installation Method |
| --- | --- | --- |
| Windows | `.exe` | Double-click to install after downloading, and follow the setup wizard |
| macOS | `.dmg` | Open the disk image and drag the application to the "Applications" folder |
| Linux Portable Deployment | `.tar.gz` | Execute  `mkdir -p ~/.local/ && cd ~/.local/ && wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.tar.gz && tar -xzf emailclaw-linux-latest.tar.gz -C ~/.local/ --no-same-owner`. Launch **Emailclaw** by running `~/.local/emailclaw/bin/emailclaw` |
| Debian/Ubuntu Linux | `.deb` | Execute `wget https://github.com/emailclaw/emailclaw/releases/latest/download/emailclaw-linux-latest.deb && sudo apt install ./emailclaw-linux-latest.deb`. Launch **Emailclaw** from the application menu or by running `/opt/emailclaw/bin/emailclaw` |

#### Native Linux Automated Installation Script & Docker Compose Deployment

* **Native Linux Automated Install Script** (auto-detects amd64/arm64, installs dependencies, sets up systemd service):
  ```bash
  # Desktop GUI Mode: Install and launch desktop interface immediately
  curl -fsSL https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/install.sh | bash

  # Server Headless Daemon Mode: Install and start as systemd user service (--service)
  curl -fsSL https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/install.sh | bash -s -- --service
  ```

* **Industrial-Grade Docker Compose Deployment** (ideal for 24/7 cloud servers/VPS, Ubuntu 26.04 base, no external JDK required, official Chrome & CJK fonts included, unprivileged non-root user):
  ```bash
  mkdir -p emailclaw-docker && cd emailclaw-docker
  curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/Dockerfile
  curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/docker-compose.yml
  curl -O https://raw.githubusercontent.com/emailclaw/emailclaw/main/deploy/.env.example
  cp .env.example .env
  docker compose up -d
  ```
  See [deploy/README.md](./deploy/README.md) for the complete container deployment guide.

### 2. Configure Model and Agent

After launching the desktop application:

1. In **Settings / Models**, configure your model Providers (Base URL, API Key, and model IDs) and set the **Default LLM**.
2. *(Optional)* In the **Orchestrator Settings** card under **Settings / Models**, configure a flagship **Orchestrator Model** (planning, design decisions, and review) and a fast **Executor Model** (searches, edits, builds, tests, and background curation), or toggle **Use Orchestrator** per conversation directly from the Chat model picker.
3. In **Agents**, select `Default Agent` (or create a custom Agent from scratch or from built-in role templates) and verify its model / execution mode.
4. It is recommended to send a simple message in local chat first to verify the model credentials and network availability.

### 3. Configure Emailclaw Channel


Click **Emailclaw Settings** to open the configuration page. You can use your own email, or follow the interface instructions to register if the system-provided email function is available and you are authorized.

### 3.1 Using Your Own Email

Fill in the following items:

- **Email Address**: The email address used by Emailclaw to send and receive tasks.
- **Email Password**: App-specific password, authorization code, or the credentials required by the email service.
- **IMAP Host / Port / SSL / STARTTLS**: Incoming mail server parameters.
- **SMTP Host / Port / SSL / STARTTLS**: Outgoing mail server parameters.
- **Poll Interval**: Inbox polling interval, minimum 5 seconds, default 30 seconds.
- **Allowed Senders**: Email addresses allowed to send tasks to the Agent, one per line.

Common addresses like Gmail, Outlook, iCloud, 163, 126, QQ, Foxmail, Yahoo, etc., will automatically match preset parameters. If your service provider is not among the presets, please query your service provider for IMAP/SMTP parameters and fill them in manually.

After saving the configuration, enable Emailclaw on the channels page. The system will start polling the mailbox in the background. It is strongly recommended to only add addresses you trust to the allowed senders list.

### 3.2 Using the System-Provided Emailclaw Channel Service

The prerequisite is that you have sent an email to `otp@emailclaw.email` to obtain a one-time password (OTP), and you fully agree to the Emailclaw Channel Service Agreement:
1. The Service Provider reserves all rights, and may suspend or change the terms of this agreement at any time without prior notice.
2. The Service Provider provides no quality guarantee for the services provided. The Service Provider shall not be held liable for any direct or indirect damages arising from the use of this service.
3. The Emailclaw Channel only provides email channel services, and does not provide email storage services. All sent or received emails will be completely and irrecoverably deleted from the server after 15 minutes.
4. If a user registers for the Emailclaw Channel service provided by the system but does not use the service for more than 100 consecutive days, the Service Provider will delete the user's service.
5. By using this service, you agree to comply with all applicable local and international laws and regulations.

#### Desktop GUI Configuration
Just fill in the following items:
- **Registration Email**: The email address used to register for the service.
- **One-time Password**: The obtained one-time password credential.

After saving the configuration, enable Emailclaw on the channels page. The system will start polling the mailbox in the background. The allowed sender is simply your own email.

#### Headless Daemon / Service Mode Auto-Registration

When deploying on headless Linux servers (`emailclaw --service`) or in Docker containers without a graphical interface, Emailclaw provides an automated background registration mechanism:

You only need to add `registrantEmail` and `oneTimePassword` to `channels.json` (located at `~/emailclaw/.config/channels.json` or `/data/.config/channels.json` in Docker). During initialization, the system automatically creates a placeholder `"mailboxes" : [ ]` under `emailclaw`, so you can directly insert your credentials into the list:

```json
[
  {
    "id": "emailclaw",
    "name": "Emailclaw",
    "pluginConfig": {
      "mailboxes": [
        {
          "registrantEmail": "your-email@example.com",
          "oneTimePassword": "YOUR_ONE_TIME_PASSWORD"
        }
      ]
    }
  }
]
```

The background daemon's `processOneTimePasswordRegistrations` routine automatically detects these pending credentials. Upon performing the authentication attempt, it immediately removes `oneTimePassword` (completely preventing retry storms), appends `registrantEmail` to `allowlistSenders`, and writes back the allocated Agent email address and password to `channels.json`.

> [!TIP]
> **After manually saving `registrantEmail` and `oneTimePassword` into `channels.json`, the user only needs to wait about one minute (during channel polling and snapshot scheduling) to see the allocated `emailAddress` and `emailPassword` appear directly in `channels.json`!**


### 4. Initiate the First Task

Send a new subject email to the Agent's email address, for example:

```text
Subject: Organize competitor abstract for August product review

Please read the three materials in the attachment and output a one-page abstract in Chinese:
1. Three common trends;
2. Differences of each product;
3. Two suggestions for the product team.
```

Emailclaw will reply and append a TaskId at the end of the subject. Reply directly to this email to start execution; always reply to this thread when continuing the same task. When you need to start a different job, write a new subject email.

## Security Model

Emailclaw's goal is not to give the Agent unrestricted machine access.

- The Agent works within project and workspace boundaries.
- `emailAllowlistSenders` restricts which email addresses can initiate tasks.
- High-risk tool calls can enter a manual approval process via email confirmation codes; timeouts, wrong codes, or replies across sessions will be rejected.
- Permission modes cover `explore` (read-only), `default` (routine confirmation), `accept_edits`, `dont_ask`, and `bypass`. In production environments, please start with `explore` or `default`.
- Third-party plugins, MCP services, and Skills may have file, network, or code execution capabilities. They should only be installed from trusted sources and verified in a low-privilege environment first.

## Linux Background Service

The Linux `.tar.gz` package can be extracted and run directly in your home directory without root privileges. A user-level systemd service (`~/.config/systemd/user/emailclaw.service`) runs the daemon under your own user, sharing the **same `~/emailclaw` data directory** as the desktop app. No config migration is needed.

The `.deb` package installs to `/opt/emailclaw/` (requires `sudo apt install`); the installer creates a symlink at `~/.local/bin/emailclaw` and registers the same user-level service for you.

After installation, enable the background service (no sudo required):

```sh
loginctl enable-linger "$USER"   # keep the daemon running after logout
systemctl --user enable --now emailclaw
systemctl --user status emailclaw
journalctl --user -u emailclaw -f
```

Each Linux user can enable their own independent instance; every instance keeps its own `~/emailclaw` data and configuration. For a complete step-by-step tutorial, see the [User Manual](./docs/Emailclaw-User-Manual.md).

## Rich Terminal Experience (CLI Mode)

Emailclaw provides an industrial-grade Command Line Interface (CLI) built on **JLine 4.5.0**, offering an interactive REPL and automation batch runner alongside the desktop GUI:

```bash
# Launch interactive rich terminal REPL session
emailclaw cli

# Execute a single prompt directly in batch mode
emailclaw run "Summarize my unread emails from today"

# Pipe input from Unix pipelines or shell scripts
cat incident-report.log | emailclaw run -p "Analyze this log and identify root cause"

# Emit structured event outputs for downstream programmatic consumers
emailclaw run "Extract table data from PDF" --json

# Run a complex task using dual-model Orchestrator mode (Planner + fast Executor)
emailclaw run --mode orchestrator \
  --orchestrator-model gemini/gemini-3.1-pro-preview \
  --executor-model gemini/gemini-3-flash-preview \
  "Analyze build failures and fix unit tests"
```

### Key CLI Features:
- **Full Terminal Ergonomics**: Persistent command history stored in `~/emailclaw/.cli-history/history` with duplicate suppression, readline shortcuts, and expansion safety for prompt characters like `!`.
- **Slash Commands, Multi-Provider & Orchestrator Switching**: Tab completion and syntax highlighting for `/help`, `/session` (list, new, switch), `/agent` (list, switch), `/model` (lists all configured providers as `providerId (providerName)` and their models), `/model status`, `/model switch` (`<modelId>`, `<providerId>/<modelId>`, or `<providerId>:<modelId>`), `/model orchestrator` (enable per-session Orchestrator or configure global `set-planner` / `set-executor` / `set-engine`), `/model single`, `/model inherit`, `/skills`, `/plan`, `/history`, `/compact`, `/clear`, and `/exit`.
- **Live Stream Visualization**: Real-time rendering of model thinking blocks (`💭 Thinking`), tool execution cards (`🛠️ Tool Execution`), tool result summaries (`✔️ Tool Result`), and color-coded error/hint badges.
- **Human-in-the-Loop (HITL) Security Gate**: Interactive terminal prompt for security-sensitive operations with options to `[Y] Approve Once`, `[A] Always Allow Tool`, or `[N] Reject`.
- **Clean Log Isolation**: Background engine logs from `java.util.logging` are automatically redirected to `~/emailclaw/logs/cli-runtime.log`, keeping the terminal UI pristine.
- **Headless Auto-Detection**: Automatically falls back to CLI mode on headless Linux environments where desktop display servers are absent.

## Build from Source

Prerequisites: JDK 25, Maven, and the `jpackage` capabilities of the target operating system.

```sh
cd emailclaw
mvn -B package -DskipTests
```

The build will generate a shaded JAR and platform installation packages. GitHub Actions will build `.exe`, `.dmg`, and `.deb` on Windows, macOS, and Linux respectively when pushing `v*` tags, and additionally generate a Linux `.tar.gz`.

Run tests:

```sh
cd emailclaw
mvn -B test
```

## Directory Structure

```text
emailclaw/                 Java application source code and Maven build
plugin-samples/            Plugin development guide & InvokeAntigravityCli tool sample
docs/                      Product features, architecture, and user manual
.github/workflows/         GitHub Release build workflows
```

The default runtime data root directory is `~/emailclaw`, which can be modified via the Java system property `emailclaw.home` or the environment variable `EMAILCLAW_HOME`. Common subdirectories include:

| Path | Purpose |
| --- | --- |
| `.config/` | JSON configurations for Providers, Agents, channels, projects, Cron, etc. |
| `.chat-history/` | Session and message history |
| `projects/` | Project directories created per task |
| `agent-workspace/` | Agent workspaces |
| `skill-pool/` | Skills |
| `plugins/` | External plugins |
| `logs/` | Application logs |

## Extensions and Plugins

Plugins can provide tools, model Providers, startup/shutdown hooks, MCP, UI, or channel capabilities. Please start with the [Plugin Developer Guide](./plugin-samples/PLUGIN-DEVELOPER-GUIDE.md) and [`plugin-samples/invokeAntigravityCli`](./plugin-samples/invokeAntigravityCli). Channel plugins are responsible for external session mapping, message forwarding, and (if needed) the secure delivery of approval requests.

### Bridging 4 Top-Tier AI CLI Tools (Zero-Downtime Hot-Reload)

Emailclaw provides out-of-the-box plugin tools connecting your agent directly with the industry's four leading AI coding and reasoning CLI environments:
- **`invokeAntigravityCli`**: Executes Google Antigravity CLI (`agy`) in headless print mode (`--output-format json`) for automated coding and project workflows, with full support for targeted session resumption (`conversation` / `--conversation`), `-c`/`--continue` fallback, and optional per-session `model` (`--model`) and reasoning `effort` (`--effort`: `low|medium|high|xhigh|max`).
- **`invokeClaudeCodeCli`**: Executes Anthropic Claude Code CLI (`claude -p --output-format json`) for deep code analysis and autonomous editing, with full support for targeted session resumption (`conversation` / `--resume <ID>`), `-c`/`--continue` fallback, and optional per-session `model` (`--model`) and reasoning `effort` (`--effort`: `low|medium|high|xhigh|max`).
- **`invokeCodexCli`**: Executes OpenAI Codex CLI (`codex exec --json`) for automated code generation, reviews, and tests, with full support for targeted thread resumption (`conversation` / `codex exec resume <ID>`), `resume --last` fallback, and optional per-session `model` (`-m`) and reasoning `effort` (`-c model_reasoning_effort="<none|minimal|low|medium|high|xhigh>"`).
- **`invokeOpencodeCli`**: Executes OpenCode CLI (`opencode`) for running open-source and multi-model coding sessions.

**Why this is a game changer:**
- **Email as the Universal Zero-Install Bridge**: You don't need to install terminal emulators, mobile SSH apps, or proprietary chat software on your phone or tablet. Email is the universal communication protocol everyone already has. Whether on a commute or in a meeting, simply send a regular email from any device, and Emailclaw acts as the autonomous bridge—dispatching tasks to the local or server CLI and replying with complete results and artifacts directly to your inbox.
- **Multi-Turn Session Continuity & Per-Session Model/Effort Controls**: `invokeAntigravityCli`, `invokeClaudeCodeCli`, and `invokeCodexCli` automatically return structured JSON/JSONL containing the CLI's session/thread ID (`conversation_id` / `session_id` / `thread_id`). Agents automatically resume the exact prior session via `conversation` when a historical ID exists, fall back to `-c` / `resume --last` when none exists, or start a fresh session when requested—while optionally tuning `model` and reasoning `effort` per call.
- **Effortless Drop-in Deployment with Hot-Reload**: To enable a tool, simply copy the plugin JAR (e.g. `emailclaw-plugin-tool-invokeAntigravityCli-1.0.1.jar`) into `~/emailclaw/plugins`. **No need to restart Emailclaw!** Thanks to built-in dynamic directory watching and hot-reloading (`Hot-Reload`), the new tool is recognized, initialized, and made available to agents immediately at runtime.
- **Industrial-Grade PathResolver Strategy**: Each plugin incorporates intelligent executable discovery that automatically probes `$HOME/.local/bin`, `$HOME/.opencode/bin`, toolchain directories, and the system `PATH`, while enriching the child process execution environment so that nested commands and dependencies run flawlessly even in non-login headless server modes.

## Hermes Closed-Loop Skill Self-Evolution & Dialectic Memory

Traditional AI agents rely on static, frozen configuration files and prompt lists, making them unable to accumulate operational wisdom or adapt over time. Inspired by [Hermes Agent](https://github.com/nousresearch/hermes-agent), Emailclaw implements an autonomous, production-grade **Closed-Loop Skill Self-Evolution System**:

```text
┌─────────────────────────────────────────────────────────────────────────────┐
│                       Emailclaw Closed-Loop Evolution                       │
│                                                                             │
│   Experience Reflection ──► Draft Creation ──► Security Promotion Gate      │
│            ▲                                           │                    │
│            │                                           ▼                    │
│    In-Place Live Patch  ◄── Telemetry ◄── Progressive Disclosure System     │
│            │                 (Uses/Views)              │                    │
│            ▼                                           ▼                    │
│   Daily Audit Log (.audit/)                  Curator Phase 1 (STALE/ARCHIVED│
│                                              Curator Phase 2 (Umbrella LLM) │
└─────────────────────────────────────────────────────────────────────────────┘
```

1. **Experience to Skill Distillation (`ExperienceReflectionService`)**:
   - Following multi-step problem solving, error recovery, or substantive task delivery, the agent autonomously dispatches an asynchronous reflection sub-agent to distill reusable techniques into `skills/_drafts/<name>/SKILL.md`.
   - Candidate drafts undergo automated `SkillSecurityScanner` inspection (`SAFE`, `CAUTION`, `DANGEROUS`). Safe candidates are seamlessly promoted into the active workspace skill set.
2. **Progressive Disclosure & Telemetry (`SkillVisibilityFilter` & `SkillUsageStore`)**:
   - Instead of stuffing dozens of full-text skills into the prompt and blowing up context windows, Emailclaw exposes only lightweight title and description summaries. Full instructions are loaded on-demand via `read_skill_detail` only when needed.
   - Runtime telemetry (`useCount`, `viewCount`, `patchCount`, `lastUsedAt`) is tracked per skill in `.usage.jsonl`.
3. **In-Place Live Patching & Audit Logging (`SkillManageTool`)**:
   - When operational edge cases or workflow shifts occur, the agent live-patches skill instructions in place with atomic rollback protection. Every mutation is immutably recorded in daily audit logs (`skills/.audit/YYYY-MM-DD.jsonl`).
4. **Background Skill Curator (`EmailclawSkillCuratorService`)**:
   - **Phase 1 (Lifecycle State Machine)**: A scheduled background daemon shifts unused skills (`ACTIVE → STALE → ARCHIVED`), keeping the prompt catalog clean and efficient while archiving inactive skills to `skills/.archive/`.
   - **Phase 2 (LLM Umbrella Consolidation)**: Clusters fragmented sibling skills sharing common prefixes (e.g., `mail-send`, `mail-read`, `mail-filter`) and invokes the configured LLM to synthesize a unified `<prefix>-umbrella` skill, automatically archiving redundant fragments.
5. **Cross-Session SQLite FTS5 (Hybrid CJK Tokenization)**:
   - Full-text search across past email sessions and memory notes powered by SQLite FTS5 with custom overlapping Bigram + Unigram CJK tokenization (`CjkFtsTokenizer`) and BM25 + exponential time-decay scoring.
6. **Honcho Dual-Peer Dialectic User Modeling (`DialecticUserModelingService`)**:
   - Continuously resolves observations through Hegelian dialectics (`Thesis → Antithesis → Synthesis`), maintaining dynamic `USER.md` (user preferences and behavioral traits) and `PROFILE.md` (agent interaction contract) files injected as prompt-cached context snapshots.
7. **Interactive UI Visualization & 1-Click Restore (`SkillsView`)**:
   - Visualizes live skill states with color-coded badges (`ACTIVE`, `STALE`, `ARCHIVED`, `DRAFT`), displays usage counters (`Uses: X · Views: Y · Patches: Z`), offers instant state filtering, and provides a 1-click **Restore** button to seamlessly recover archived skills back into active service.

## Dual-Model Orchestrator (High Quality for Fewer Tokens)

Emailclaw introduces **Orchestrator** as an orthogonal **Model / Execution Profile layer** (inspired by Google Antigravity's Orchestrator Settings) rather than a separate fixed system agent, so any Agent (`Default Agent` or custom agents) across **Email, Desktop, CLI, and Cron** can pair a top-tier reasoning model with a faster, cheaper worker model while preserving unified Hermes cognitive memory and project isolation:

```text
┌──────────────────────────────────────────────────────────────────────────────┐
│                Emailclaw Dual-Model Orchestrator Execution                   │
│                                                                              │
│  4-Tier Precedence: CLI/Call > Conversation Session > Agent > Global Default │
│                                                                              │
│  Orchestrator Model (Planner / Architect / Reviewer)                         │
│    ├── Plans work, makes design decisions, reviews outputs, delivers files   │
│    ├── Delegates heavy loops ──► Executor Model (fast, low-cost worker)      │
│    │     • explorer (read-only)   • executor (edits, shell, builds, tests)   │
│    │     • failure circuit breaker (auto-escalates after N failures)         │
│    │     • HITL approval escalation (Desktop dialog & Email 4-digit code)    │
│    └── Offloads compaction, memory/skill curation & reflection to Executor   │
└──────────────────────────────────────────────────────────────────────────────┘
```

- **Global, Agent, Session, and CLI Controls**: Configure global defaults in **Settings / Models → Orchestrator Settings** (with 1-click **Auto-suggest fast model**); toggle **Use Orchestrator** per conversation from the Chat model menu without mutating Agent defaults (persisted per session in SQLite); or pass `--mode orchestrator` in `emailclaw run` and `/model orchestrator` in `emailclaw cli`.
- **Two Execution Engines**:
  - `SUBAGENT_DELEGATION` *(default, recommended)*: Runs isolated leaf `executor` / `explorer` subagents with full workspace `PathPolicy` reconciliation and cross-provider compatibility (e.g., Anthropic/Gemini Planner + DeepSeek/Flash Executor).
  - `IN_SESSION_PHASE_SWITCH` *(optional)*: Switches models inside a single conversation stream (`PLANNING → EXECUTING → ESCALATED / REVIEWING`) with cross-model `ThinkingBlock` sanitization, aligned compaction windows, and automatic fallback to `SUBAGENT_DELEGATION` for cross-protocol-family pairs.
- **Role-Attributed Observability & Cost Analytics**: Tracks real token usage per `(providerId, modelId, modelRole)` (`orchestrator`, `executor`, `explorer`, `single`), renders default-collapsed subagent stage cards in Desktop Chat (`⚡ executor` / `🔍 explorer` with model pill and tool-call count), and displays an **Orchestrator Efficiency & Token Offload** dashboard in **Settings / Token Usage**.
- **Clean Fresh Installs with Role Templates**: Fresh installations initialize cleanly with `Default Agent`, while the legacy role presets (`Planner`, `Executor`, `Reviewer`, `Synthesizer`) remain available as 1-click templates in **Settings / Agents → + Create Agent** (existing users' persisted agents are preserved untouched).

## Documentation

- [Installation & User Manual](./docs/Emailclaw-User-Manual.md)
- [AgentScope Java 2.0 Docs](https://java.agentscope.io/v2/en/docs/index.html)

## Contributing

We welcome improvements to Emailclaw through clear Issues and reviewable Pull Requests. Before submitting:

1. Do not commit API Keys, email passwords, app authorization codes, or personal data.
2. Add or update tests and documentation for behavioral changes.
3. Run relevant Maven checks using JDK 25.
4. Maintain plugin compatibility: external plugins should generally depend on the Emailclaw core API using `provided` scope.

## License

Emailclaw is licensed under the [MIT License](LICENSE).
