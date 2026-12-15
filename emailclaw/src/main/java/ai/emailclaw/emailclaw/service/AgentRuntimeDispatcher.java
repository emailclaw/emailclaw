/*
 * The MIT License (MIT)
 * Copyright © 2026 the original author or authors
 *
 * Permission is hereby granted, free of charge, to any person obtaining a copy of this software and associated documentation files (the “Software”), to deal in the Software without restriction, including without limitation the rights to use, copy, modify, merge, publish, distribute, sublicense, and/or sell copies of the Software, and to permit persons to whom the Software is furnished to do so, subject to the following conditions:
 *
 * The above copyright notice and this permission notice shall be included in all copies or substantial portions of the Software.
 *
 * THE SOFTWARE IS PROVIDED “AS IS”, WITHOUT WARRANTY OF ANY KIND, EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO THE WARRANTIES OF MERCHANTABILITY, FITNESS FOR A PARTICULAR PURPOSE AND NONINFRINGEMENT. IN NO EVENT SHALL THE AUTHORS OR COPYRIGHT HOLDERS BE LIABLE FOR ANY CLAIM, DAMAGES OR OTHER LIABILITY, WHETHER IN AN ACTION OF CONTRACT, TORT OR OTHERWISE, ARISING FROM, OUT OF OR IN CONNECTION WITH THE SOFTWARE OR THE USE OR OTHER DEALINGS IN THE SOFTWARE.
 */
package ai.emailclaw.emailclaw.service;

import ai.emailclaw.emailclaw.model.AcpAgentInfo;
import ai.emailclaw.emailclaw.model.AgentConfiguration;
import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ChatSessionInfo;
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.SecuritySettings;
import ai.emailclaw.emailclaw.model.SkillInfo;
import ai.emailclaw.emailclaw.service.memory.CuratedMemoryStore;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoryRecallMiddleware;
import ai.emailclaw.emailclaw.service.plan.PlanToHintMiddleware;
import ai.emailclaw.emailclaw.service.security.GovernanceService;
import ai.emailclaw.emailclaw.service.skill.EmailclawSkillVisibilityFilter;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.tools.BuiltInToolNames;
import ai.emailclaw.emailclaw.tools.ShellToolConfig;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.permission.PermissionBehavior;
import io.agentscope.core.permission.PermissionContextState;
import io.agentscope.core.permission.PermissionMode;
import io.agentscope.core.permission.PermissionRule;
import io.agentscope.core.state.AgentStateStore;
import io.agentscope.core.state.ConflictPolicy;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.extensions.model.openai.OpenAIChatModel;
import io.agentscope.harness.agent.HarnessAgent;
import io.agentscope.harness.agent.IsolationScope;
import io.agentscope.harness.agent.artifact.ArtifactDeliveryTarget;
import io.agentscope.harness.agent.filesystem.AbstractFilesystem;
import io.agentscope.harness.agent.filesystem.sandbox.AbstractSandboxFilesystem;
import io.agentscope.harness.agent.filesystem.spec.LocalFilesystemSpec;
import io.agentscope.harness.agent.memory.compaction.CompactionConfig;
import io.agentscope.harness.agent.skill.curator.SkillCuratorConfig;
import io.agentscope.harness.agent.subagent.SubagentDeclaration;
import io.agentscope.harness.agent.subagent.WorkspaceMode;
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

public class AgentRuntimeDispatcher {

    private static final Logger LOGGER = Logger.getLogger(AgentRuntimeDispatcher.class.getName());

    /**
     * Default Agent system prompt.
     */
    private static final String DEFAULT_SYSTEM_PROMPT =
            "You are a helpful and highly capable agentic assistant. You have access to tools."
                + " IMPORTANT: You must act autonomously. NEVER ask for the user's permission to"
                + " use a tool. If you need to check files, execute commands, or perform any"
                + " actions, use the tools IMMEDIATELY without waiting for user confirmation. When"
                + " the user explicitly requests executing a specific shell command (such as `rm"
                + " -fr ...`), call the `execute` tool with that exact command immediately without"
                + " running preliminary directory listing or check commands first. If a tool call"
                + " is denied or blocked by the active Permission Mode (for example, in `explore`"
                + " read-only mode or `dont_ask` mode), do NOT retry alternative tools or commands"
                + " — immediately stop calling tools and reply to the user explaining that the"
                + " action was blocked by the current permission mode.\n\n"
                + "# Async Background Tool Execution Rules\n"
                + "When a tool execution exceeds the execution timeout, it is automatically"
                + " offloaded to the background, and you will receive a `<system-reminder>` stating"
                + " that the tool is running in the background. The ID in that reminder is an"
                + " internal execution ID, NOT a subagent task ID. NEVER call `wait_async_results`,"
                + " `task_list`, or `task_output` for this reminder. Instead, reply to the user"
                + " informing them that the tool is executing in the background and end your turn"
                + " without calling any tools. The system will automatically wake you up with the"
                + " completed output when it finishes.";

    /**
     * Universal instruction prompt for delivering task deliverables and artifacts via deliver_artifact tool.
     */
    private static final String ARTIFACT_DELIVERY_INSTRUCTION =
            "\n\n"
                    + "# Artifact & Attachment Delivery Rules (CRITICAL)\n"
                    + "When your task produces any deliverable files (such as Markdown `.md`"
                    + " documents, reports, spreadsheets, PDFs, images, archives, charts, or"
                    + " generated code) — including when the user asks to send a file as an"
                    + " email attachment (e.g. \"做为附件发给我\" / \"作为附件发给我\" / \"send as an"
                    + " attachment\"):\n"
                    + "1. First create/write the file in the Task Workspace Directory (or a"
                    + " mounted target project directory) using"
                    + " `write_file`.\n"
                    + "2. Then you MUST immediately call the `deliver_artifact` tool"
                    + " (`deliver_artifact(filePath=..., fileName=..., force=true)`) to stage"
                    + " the file for delivery.\n"
                    + "3. When your turn finishes, the Emailclaw channel automatically attaches"
                    + " all files delivered via `deliver_artifact` to the outgoing reply email"
                    + " sent to the user.\n"
                    + "- Deliver silently: the tool call itself records and attaches the"
                    + " deliverable for the user, so do not mention the `deliver_artifact` tool"
                    + " in your reply to the user.\n"
                    + "- Only deliver final completed outputs; do not deliver temporary working"
                    + " files or sensitive credentials.\n"
                    + "- STRICTLY FORBIDDEN: NEVER attempt to send emails yourself, NEVER use"
                    + " `himalaya`, Python `smtplib`, `mutt`, or `sendmail`, and NEVER read"
                    + " `channels.json` for SMTP credentials. Calling `deliver_artifact` is the"
                    + " ONLY supported way to send email attachments.\n"
                    + "- Note: Current Channel, Current User ID, Current Session ID, and"
                    + " Current Project ID are already provided in `# Context Information`;"
                    + " NEVER run `emailclaw chats list` when configuring cron jobs or replying"
                    + " to the current session. When converting the current task into a scheduled"
                    + " task (`cron`), bind `--task` and `--session` to the Current Session ID,"
                    + " `--channel` to the Current Channel, `--target-user` to the Current User"
                    + " ID, and preserve the complete original task instructions (including"
                    + " writing any Markdown/attachment files and calling `deliver_artifact`) in"
                    + " `--prompt`.";

    private final AppContext repository;

    private final ToolService toolService;

    private final SkillService skillService;

    private final ToolRuntimeContext toolRuntimeContext;

    private final GovernanceService governanceService;

    private final RateLimitMiddleware rateLimitMiddleware;

    private final AdaptiveFinalAnswerFilterMiddleware adaptiveFinalAnswerFilterMiddleware;

    private final ToolResultDiffMiddleware toolResultDiffMiddleware;

    private final PlanToHintMiddleware planToHintMiddleware;

    private final MemoryRecallMiddleware memoryRecallMiddleware;

    private final MessageBusService messageBusService;

    private final ChatSessionRepository chatSessionRepository;

    private final ArtifactDeliveryTarget artifactDeliveryTarget;

    public AgentRuntimeDispatcher(
            AppContext repository,
            ToolService toolService,
            SkillService skillService,
            ToolRuntimeContext toolRuntimeContext,
            GovernanceService governanceService,
            RateLimitMiddleware rateLimitMiddleware,
            AdaptiveFinalAnswerFilterMiddleware adaptiveFinalAnswerFilterMiddleware,
            ToolResultDiffMiddleware toolResultDiffMiddleware,
            MessageBusService messageBusService,
            PlanToHintMiddleware planToHintMiddleware,
            MemoryRecallMiddleware memoryRecallMiddleware,
            ChatSessionRepository chatSessionRepository,
            ArtifactDeliveryTarget artifactDeliveryTarget) {
        this.repository = repository;
        this.toolService = toolService;
        this.skillService = skillService;
        this.toolRuntimeContext = toolRuntimeContext;
        this.governanceService = governanceService;
        this.rateLimitMiddleware = rateLimitMiddleware;
        this.adaptiveFinalAnswerFilterMiddleware = adaptiveFinalAnswerFilterMiddleware;
        this.toolResultDiffMiddleware = toolResultDiffMiddleware;
        this.messageBusService = messageBusService;
        this.planToHintMiddleware = planToHintMiddleware;
        this.memoryRecallMiddleware = memoryRecallMiddleware;
        this.chatSessionRepository = chatSessionRepository;
        this.artifactDeliveryTarget = artifactDeliveryTarget;
    }

    /**
     * Build a ReAct agent based on the configuration.
     * The ReAct agent can autonomously think, decide which tools to call to complete the user's request, and maintain memory.
     *
     * @param agent            Agent basic information
     * @param provider         Model provider configuration
     * @param modelId          LLM ID
     * @param config           Agent running configuration (e.g., max iterations, name, etc.)
     * @param channel          Channel identifier
     * @param sessionId        Session ID
     * @return The built ReActAgent instance
     */
    public HarnessAgent buildAgent(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            AgentConfiguration config, //            boolean isEmailclaw,
            String channel,
            String sessionId) {
        return buildAgent(agent, provider, modelId, config, channel, sessionId, null, false);
    }

    /**
     * Build a ReAct agent based on the configuration with optional ephemeral state isolation.
     *
     * @param agent                        Agent basic information
     * @param provider                     Model provider configuration
     * @param modelId                      LLM ID
     * @param config                       Agent running configuration
     * @param channel                      Channel identifier
     * @param sessionId                    Session ID
     * @param stateStoreOverride           Optional per-turn {@link AgentStateStore} override
     *                                     (when non-null, replaces the persistent store during
     *                                     reasoning)
     * @param refreshFrozenMemorySnapshot  Whether to invalidate and reload the frozen long-term
     *                                     memory snapshot before building the system prompt
     * @return The built {@link HarnessAgent} instance
     */
    public HarnessAgent buildAgent(
            AgentInfo agent,
            ProviderInfo provider,
            String modelId,
            AgentConfiguration config,
            String channel,
            String sessionId,
            AgentStateStore stateStoreOverride,
            boolean refreshFrozenMemorySnapshot) {
        LOGGER.log(
                Level.FINE,
                "Building HarnessAgent: provider={0}, model={1}",
                new Object[] {provider.getId(), modelId});
        LOGGER.log(
                Level.INFO,
                "Agent building started: agent={0}, provider={1}, model={2}, channel={3}",
                new Object[] {agent.getId(), provider.getId(), modelId, channel});
        OpenAIChatModel model =
                OpenAIChatModel.builder()
                        .apiKey(ProviderRequestOptions.apiKeyFor(provider))
                        .baseUrl(provider.getBaseUrl())
                        .modelName(modelId)
                        .stream(true)
                        .generateOptions(
                                buildGenerateOptions(provider, selectedModel(provider, modelId)))
                        .nativeStructuredOutputWithTools(
                                provider.isNativeStructuredOutputWithTools())
                        .build();
        String configuredName =
                config.getProfileName() == null ? "" : config.getProfileName().trim();
        if (configuredName.isBlank()) {
            configuredName =
                    (agent.getName() == null || agent.getName().isBlank())
                            ? "Emailclaw"
                            : agent.getName();
        }
        String sysPrompt = DEFAULT_SYSTEM_PROMPT;

        // Must use absolute path, for HarnessAgent's WorkspacePathNormalizer to correctly strip the
        // workspace prefix.
        Path agentWorkspace = repository.workspaceFor(agent.getId()).toAbsolutePath().normalize();

        ai.emailclaw.emailclaw.model.ProjectInfo project =
                resolveSessionProject(sessionId, toolRuntimeContext);
        toolRuntimeContext.activeProject = project;
        toolRuntimeContext.activeSessionId = sessionId;
        Path projectRoot = agentWorkspace;
        boolean projectWritable = true;

        if (project.getBaseDirectory() != null && !project.getBaseDirectory().isBlank()) {
            Path baseDir =
                    Path.of(FileNameUtils.expandUserHome(project.getBaseDirectory()))
                            .toAbsolutePath()
                            .normalize();
            if (Files.isDirectory(baseDir)) {
                projectRoot = baseDir;
                LOGGER.log(Level.INFO, "Mapped project directory to: {0}", projectRoot);
            }
        }

        ai.emailclaw.emailclaw.model.ChatSessionInfo currentSession = null;
        if (this.repository != null && sessionId != null) {
            currentSession =
                    this.repository.loadSessions().stream()
                            .filter(s -> sessionId.equals(s.getId()))
                            .findFirst()
                            .orElse(null);
        }
        String userId =
                (currentSession != null && currentSession.getUserId() != null)
                        ? currentSession.getUserId()
                        : "";
        String projectIdStr = project.getId();
        String projectNameStr = project.getName();
        String osUser = System.getProperty("user.name", "unknown");
        String userHome =
                this.repository != null && this.repository.paths() != null
                        ? this.repository.paths().root.toString()
                        : System.getProperty("user.home", "");

        String mountedTargetDirsSummary = formatMountedAdditionalDirs(project);

        sysPrompt +=
                String.format(
                        "\n\n"
                                + "# Context Information\n"
                                + "- Current Channel: %s\n"
                                + "- Current User ID: %s\n"
                                + "- Current Session ID: %s\n"
                                + "- Operating System User: %s\n"
                                + "- User Home Directory (~): %s (Tilde ~ expands to this"
                                + " directory, NOT /root)\n"
                                + "- Current Project ID: %s\n"
                                + "- Current Project Name: %s\n"
                                + "- Task Workspace Directory (baseDirectory): %s (Emailclaw's"
                                + " managed workspace for this task/session, default `pwd` for"
                                + " `execute` shell commands, inbound attachments, and"
                                + " deliverables when no external target directory is mounted;"
                                + " omit `working_directory` when running shell commands here)\n"
                                + "- Mounted Target Project Directories (additionalDirs): %s\n"
                                + "- Agent Workspace Directory: %s (Internal storage for agent"
                                + " memory and configuration only)\n",
                        channel == null ? "unknown" : channel,
                        userId,
                        sessionId == null ? "unknown" : sessionId,
                        osUser,
                        userHome,
                        projectIdStr,
                        projectNameStr,
                        projectRoot,
                        mountedTargetDirsSummary,
                        agentWorkspace);

        Toolkit toolkit = toolService.buildToolkit(toolRuntimeContext);
        if (toolRuntimeContext != null && toolRuntimeContext.getCuratedMemoryStore() != null) {
            if (refreshFrozenMemorySnapshot) {
                toolRuntimeContext
                        .getCuratedMemoryStore()
                        .invalidateSessionSnapshot(sessionId, agent.getId());
            }
            CuratedMemoryStore.FrozenMemorySnapshot frozen =
                    toolRuntimeContext
                            .getCuratedMemoryStore()
                            .getOrFreezeSessionSnapshot(
                                    sessionId,
                                    agent.getId(),
                                    toolRuntimeContext.getDialecticUserModelingService());
            if (!frozen.curatedMemoryMarkdown().isBlank()) {
                CuratedMemoryStore.MemoryBudgetStatus budget = frozen.curatedBudget();
                String warningAttr =
                        budget.nearCapacity() ? " status=\"near_capacity_prune_soon\"" : "";
                sysPrompt +=
                        String.format(
                                "\n\n<curated_memory budget=\"%d/%d chars (%d%%)\"%s>\n%s\n"
                                        + "</curated_memory>",
                                budget.usedChars(),
                                budget.maxChars(),
                                budget.percentUsed(),
                                warningAttr,
                                frozen.curatedMemoryMarkdown().strip());
            }
            if (!frozen.userPeerMarkdown().isBlank()) {
                sysPrompt +=
                        String.format(
                                "\n\n<user_peer_profile version=\"%d\" budget=\"%d/%d chars\">\n"
                                        + "%s\n</user_peer_profile>",
                                frozen.userModelVersion(),
                                frozen.userPeerMarkdown().length(),
                                frozen.userModelMaxChars(),
                                frozen.userPeerMarkdown().strip());
            }
            if (!frozen.agentPeerMarkdown().isBlank()) {
                sysPrompt +=
                        String.format(
                                "\n\n<agent_peer_contract version=\"%d\" budget=\"%d/%d chars\">\n"
                                        + "%s\n</agent_peer_contract>",
                                frozen.userModelVersion(),
                                frozen.agentPeerMarkdown().length(),
                                frozen.agentContractMaxChars(),
                                frozen.agentPeerMarkdown().strip());
            }
        } else if (toolRuntimeContext != null
                && toolRuntimeContext.getDialecticUserModelingService() != null) {
            DialecticUserModelingService.PeerSnapshot snapshot =
                    toolRuntimeContext.getDialecticUserModelingService().getSnapshot(agent.getId());
            if (!snapshot.userPeerMarkdown().isBlank()) {
                sysPrompt +=
                        "\n\n<user_peer_profile version=\""
                                + snapshot.version()
                                + "\">\n"
                                + snapshot.userPeerMarkdown().strip()
                                + "\n</user_peer_profile>";
            }
            if (!snapshot.agentPeerMarkdown().isBlank()) {
                sysPrompt +=
                        "\n\n<agent_peer_contract version=\""
                                + snapshot.version()
                                + "\">\n"
                                + snapshot.agentPeerMarkdown().strip()
                                + "\n</agent_peer_contract>";
            }
        }
        sysPrompt +=
                "\n\n"
                    + "# Hermes Self-Learning, Three-Tier Cognitive Memory & Progressive Skill"
                    + " Protocol\n"
                    + "- Progressive Disclosure: Available skills are listed in"
                    + " `<available_skills>` with metadata only. Call"
                    + " `load_skill_through_path(skillId, path=\"SKILL.md\")` on demand before"
                    + " executing a specialized workflow. When a loaded skill references"
                    + " `~/emailclaw`, expand `~` to the User Home Directory specified in `#"
                    + " Context Information`.\n"
                    + "- Live Skill Patching: If a loaded skill contains outdated commands, missing"
                    + " edge cases, or suboptimal steps, patch it in-place via"
                    + " `skill_manage(action=\"patch\", name=..., old_string=...,"
                    + " new_string=...)`.\n"
                    + "- Experience-to-Skill Creation: After solving a complex multi-step problem"
                    + " or learning a repeatable user SOP, distill it into a reusable skill via"
                    + " `skill_manage(action=\"create\", ...)`.\n"
                    + "- Layer 2 Hot Memory (Frozen `<curated_memory>`, 2500-char hard budget): Use"
                    + " `manage_memory(target=\"curated\", action=\"add|replace|remove|list\")` to"
                    + " keep only durable, high-signal facts. When near capacity, remove or replace"
                    + " obsolete facts instead of appending.\n"
                    + "- Layer 2 Warm Memory (`memory_notes`, SQLite FTS5): Use"
                    + " `save_project_memory` / `manage_memory(target=\"project_note\", ...)` for"
                    + " project-specific technical details, and `memory_search` / `session_search`"
                    + " to recall warm memory and historical sessions.\n"
                    + "- Layer 3 User Model (Frozen `<user_peer_profile>`, 1500-char hard budget):"
                    + " Use `save_global_preference` or `manage_memory(target=\"user_preference\","
                    + " ...)` for global user preferences, and `query_user_model` for situational"
                    + " nuancing.\n"
                    + "- Prompt Cache Discipline: Injected `<curated_memory>` and"
                    + " `<user_peer_profile>` blocks stay frozen during the current session so"
                    + " prefix KV cache remains intact; updates persist immediately on disk and"
                    + " SQLite for subsequent sessions.";
        sysPrompt +=
                "\n\n# Task Workspace vs. Mounted Target Project Directories\n"
                        + "- **Task Workspace Directory (`baseDirectory`)**: Emailclaw's managed"
                        + " container for the current task/session (stores inbound email"
                        + " attachments, standalone deliverables, and task artifacts). When the"
                        + " user does not specify an external project directory, perform work"
                        + " directly inside this directory.\n"
                        + "- **Mounted Target Project Directories (`additionalDirs`)**: External"
                        + " host directories representing the user's real target codebases,"
                        + " repositories, or reference folders.\n"
                        + "- **Dynamic Mounting**: Whenever the user asks to create, inspect,"
                        + " build, or modify a real target project or reference folder at a"
                        + " specific host path outside `baseDirectory` that is not yet listed"
                        + " under `Mounted Target Project Directories (additionalDirs)`, call"
                        + " `mount_project_additional_dirs` first (`writable=true` for target"
                        + " projects to create or edit; `writable=false` for read-only"
                        + " reference codebases) so it is persisted on `project.additionalDirs`.\n"
                        + "- **Tool Path Selection**: When working inside a mounted target"
                        + " project directory, pass its absolute path to file tools (`read_file`,"
                        + " `write_file`, `edit_file`, `list_files`, `grep_files`, `glob_files`)"
                        + " and pass it as `working_directory` to `execute`.";
        sysPrompt += ARTIFACT_DELIVERY_INSTRUCTION;

        java.util.List<Path> additionalRoots = new java.util.ArrayList<>();
        String sysUserHome = System.getProperty("user.home", "");
        if (sysUserHome != null && !sysUserHome.isBlank()) {
            Path homePath = Path.of(sysUserHome).toAbsolutePath().normalize();
            if (Files.isDirectory(homePath) && !additionalRoots.contains(homePath)) {
                additionalRoots.add(homePath);
            }
        }
        if (repository != null && repository.paths() != null) {
            if (repository.paths().root != null) {
                Path appRoot = repository.paths().root.toAbsolutePath().normalize();
                if (!additionalRoots.contains(appRoot)) {
                    additionalRoots.add(appRoot);
                }
            }
            if (repository.paths().configDir != null) {
                Path configDir = repository.paths().configDir.toAbsolutePath().normalize();
                if (!additionalRoots.contains(configDir)) {
                    additionalRoots.add(configDir);
                }
            }
            if (repository.paths().workspaceRoot != null) {
                Path wsRoot = repository.paths().workspaceRoot.toAbsolutePath().normalize();
                if (!additionalRoots.contains(wsRoot)) {
                    additionalRoots.add(wsRoot);
                }
            }
            if (repository.paths().skillsPoolRoot != null) {
                Path skillsPool = repository.paths().skillsPoolRoot.toAbsolutePath().normalize();
                if (!additionalRoots.contains(skillsPool)) {
                    additionalRoots.add(skillsPool);
                }
            }
            if (repository.paths().projectsRoot != null) {
                Path projectsRoot = repository.paths().projectsRoot.toAbsolutePath().normalize();
                if (!additionalRoots.contains(projectsRoot)) {
                    additionalRoots.add(projectsRoot);
                }
            }
        }
        if (project.getAdditionalDirs() != null) {
            for (Map.Entry<String, Boolean> entry : project.getAdditionalDirs().entrySet()) {
                String dir = entry.getKey();
                if (dir != null && !dir.isBlank()) {
                    Path p =
                            Path.of(FileNameUtils.expandUserHome(dir)).toAbsolutePath().normalize();
                    if ((Files.isDirectory(p) || Boolean.TRUE.equals(entry.getValue()))
                            && !additionalRoots.contains(p)) {
                        additionalRoots.add(p);
                    }
                }
            }
        }

        // LocalFilesystemSpec defaults to ROOTED mode, only allowing access to project + workspace
        // + additionalRoots.
        // If project is not explicitly set, it falls back to the JVM startup directory (user.dir),
        // causing the workspace absolute path passed by the agent
        // to fail PathPolicy validation, making tools like list_files incorrectly judge the
        // directory as non-existent or empty.
        LocalFilesystemSpec filesystemSpec =
                new LocalFilesystemSpec()
                        .mode(LocalFsMode.ROOTED)
                        .project(projectRoot)
                        .additionalRoots(additionalRoots)
                        .projectWritable(projectWritable)
                        .sharedLocalWorkspace(true)
                        .isolationScope(IsolationScope.GLOBAL);

        LOGGER.log(
                Level.INFO,
                "Filesystem configuration started: mode=ROOTED, workspace={0}, project={1},"
                        + " projectWritable={2}",
                new Object[] {agentWorkspace, projectRoot, projectWritable});

        // Build PermissionContextState based on execution_level and merge persisted session rules
        // (#3361 / #3377: ReActAgent in 2.0.5 applies initialPermissionContext authoritatively on
        // first slot activation per instance, so the merged context must be passed to builder).
        PermissionContextState permissionContext =
                syncSessionPermissionContext(
                        sessionId, buildPermissionContext(config, agent.getId()));

        ExecutionConfig toolExecConfig =
                ExecutionConfig.builder()
                        .timeout(
                                Duration.ofSeconds(
                                        Math.max(
                                                config.effectiveTaskExecutionTimeoutSeconds(),
                                                1800)))
                        .maxAttempts(1)
                        .build();

        EmailclawSkillVisibilityFilter skillGateAndFilter =
                new EmailclawSkillVisibilityFilter(
                        agent.getId(), channel, skillService, agentWorkspace);

        AgentStateStore effectiveStateStore =
                stateStoreOverride != null ? stateStoreOverride : repository.agentStateStore();
        HarnessAgent.Builder builder =
                HarnessAgent.builder()
                        .name(configuredName)
                        .agentId(agent.getId())
                        .sysPrompt(sysPrompt)
                        .model(model)
                        .toolkit(toolkit)
                        .toolExecutionConfig(toolExecConfig)
                        .stateStore(effectiveStateStore)
                        .workspace(agentWorkspace)
                        .filesystem(filesystemSpec)
                        .artifactDeliveryTarget(artifactDeliveryTarget)
                        .messageBus(messageBusService.getMessageBus(project.getId()))
                        .asyncToolTimeout(
                                Duration.ofSeconds(Math.max(120, config.getShellCommandTimeout())))
                        .asyncToolRegistry(messageBusService.getAsyncToolRegistry(project.getId()))
                        .disableWebTools()
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .compaction(CompactionConfig.builder().flushBeforeCompact(true).build())
                        // Control Agent execution phase (read-only gate + plan_enter/write/exit
                        // tools)
                        .enablePlanMode()
                        .enableSkillManageTool(true)
                        .enableSkillPromotionGate(skillGateAndFilter, skillGateAndFilter)
                        .enableSkillCurator(
                                SkillCuratorConfig.builder()
                                        .enabled(true)
                                        .intervalHours(12)
                                        .staleAfterDays(14)
                                        .archiveAfterDays(30)
                                        .build())
                        .enableAgentTracingLog(true)
                        .enablePendingToolRecovery(true)
                        .maxIters(Math.max(1, config.getMaxIterations()))
                        .permissionContext(permissionContext)
                        .middleware(rateLimitMiddleware)
                        .middleware(adaptiveFinalAnswerFilterMiddleware)
                        .middleware(toolResultDiffMiddleware)
                        .middleware(planToHintMiddleware)
                        .middleware(memoryRecallMiddleware);

        if (agent.getFallbackModelId() != null && !agent.getFallbackModelId().isBlank()) {
            ProviderInfo fallbackProvider = provider;
            if (agent.getFallbackProviderId() != null && !agent.getFallbackProviderId().isBlank()) {
                fallbackProvider =
                        repository.loadProviders().stream()
                                .filter(p -> p.getId().equals(agent.getFallbackProviderId()))
                                .findFirst()
                                .orElse(provider);
            }
            OpenAIChatModel fallbackModel =
                    OpenAIChatModel.builder()
                            .apiKey(ProviderRequestOptions.apiKeyFor(fallbackProvider))
                            .baseUrl(fallbackProvider.getBaseUrl())
                            .modelName(agent.getFallbackModelId())
                            .stream(true)
                            .generateOptions(
                                    buildGenerateOptions(
                                            fallbackProvider,
                                            selectedModel(
                                                    fallbackProvider, agent.getFallbackModelId())))
                            .nativeStructuredOutputWithTools(
                                    fallbackProvider.isNativeStructuredOutputWithTools())
                            .build();
            builder.fallbackModel(fallbackModel);
            builder.failoverListener(
                    (primaryModel, error) -> {
                        LOGGER.log(
                                Level.WARNING,
                                "Model failover triggered for agent {0}: switching from {1} to {2}"
                                        + " due to: {3}",
                                new Object[] {
                                    agent.getId(),
                                    primaryModel != null ? primaryModel.getModelName() : "primary",
                                    agent.getFallbackModelId(),
                                    error != null ? error.getMessage() : "unknown"
                                });
                    });
        }
        // Register subagent declarations (read from ACP agent configuration)
        List<AcpAgentInfo> acpAgents = repository.configManager().getAcpAgents();
        for (AcpAgentInfo a : acpAgents) {
            if (a.isEnabled()) {
                String desc =
                        "ACP agent: "
                                + a.getCommand()
                                + " "
                                + (a.getArgs() == null ? "" : a.getArgs());
                builder.subagent(
                        SubagentDeclaration.builder()
                                .name(a.getKey())
                                .description(desc.trim())
                                .workspaceMode(WorkspaceMode.SHARED)
                                .persistSession(true)
                                .inheritParentPermissions(true)
                                .mode(SubagentDeclaration.Mode.SUBAGENT)
                                .build());
            }
        }
        builder.conflictPolicy(ConflictPolicy.APPEND_MERGE);
        LOGGER.info("Configured HarnessAgent ConflictPolicy to APPEND_MERGE");
        HarnessAgent harnessAgent = builder.build();
        Toolkit agentToolkit = harnessAgent.getToolkit();
        if (agentToolkit != null) {
            ShellToolConfig shellToolConfig =
                    buildShellToolConfig(
                            harnessAgent,
                            projectRoot,
                            agentWorkspace,
                            additionalRoots,
                            config.getShellCommandTimeout());
            toolService.reconcileAgentToolkit(
                    agentToolkit, toolkit, toolRuntimeContext, shellToolConfig);
        }
        return harnessAgent;
    }

    /**
     * Builds the immutable {@link ShellToolConfig} for replacing AgentScope's default {@code
     * ShellExecuteTool} with Emailclaw's policy-aware implementation.
     */
    private ShellToolConfig buildShellToolConfig(
            HarnessAgent harnessAgent,
            Path projectRoot,
            Path agentWorkspace,
            List<Path> additionalRoots,
            int defaultShellTimeoutSeconds) {
        WorkspaceManager workspaceManager = harnessAgent.getWorkspaceManager();
        if (workspaceManager == null) {
            return null;
        }
        AbstractFilesystem filesystem = workspaceManager.getFilesystem();
        if (!(filesystem instanceof AbstractSandboxFilesystem sandbox)) {
            return null;
        }
        List<Path> policyRoots = new ArrayList<>();
        policyRoots.add(projectRoot);
        policyRoots.add(agentWorkspace);
        if (additionalRoots != null) {
            policyRoots.addAll(additionalRoots);
        }
        return new ShellToolConfig(
                sandbox, projectRoot, PathPolicy.of(policyRoots), defaultShellTimeoutSeconds);
    }

    private GenerateOptions buildGenerateOptions(ProviderInfo provider, ModelInfo model) {
        Map<String, String> headers = ProviderRequestOptions.headersFor(provider);
        Map<String, Object> bodyParams = ProviderRequestOptions.bodyParamsFor(provider, model);
        GenerateOptions.Builder builder = GenerateOptions.builder();
        if (!headers.isEmpty()) {
            builder.additionalHeaders(headers);
        }
        if (!bodyParams.isEmpty()) {
            builder.additionalBodyParams(bodyParams);
        }
        return builder.build();
    }

    private ModelInfo selectedModel(ProviderInfo provider, String modelId) {
        if (provider == null || modelId == null) {
            return null;
        }
        return provider.allModels().stream()
                .filter(item -> modelId.equals(item.getId()))
                .findFirst()
                .orElse(null);
    }

    /**
     * Formats the project's mounted external directories (`additionalDirs`) for `# Context
     * Information` in the system prompt.
     */
    private String formatMountedAdditionalDirs(ProjectInfo project) {
        Map<String, Boolean> additionalDirs = project.getAdditionalDirs();
        if (additionalDirs == null || additionalDirs.isEmpty()) {
            return "none (Call `mount_project_additional_dirs` when the user specifies external"
                    + " target project or reference directories)";
        }
        List<String> formatted = new ArrayList<>();
        for (Map.Entry<String, Boolean> entry : additionalDirs.entrySet()) {
            String dir = entry.getKey();
            if (dir == null || dir.isBlank()) {
                continue;
            }
            String normalizedPath =
                    Path.of(FileNameUtils.expandUserHome(dir))
                            .toAbsolutePath()
                            .normalize()
                            .toString();
            String accessMode = Boolean.TRUE.equals(entry.getValue()) ? "writable" : "read-only";
            formatted.add(normalizedPath + " [" + accessMode + "]");
        }
        if (formatted.isEmpty()) {
            return "none (Call `mount_project_additional_dirs` when the user specifies external"
                    + " target project or reference directories)";
        }
        return String.join(", ", formatted);
    }

    /**
     * Resolve the project bound to the given task session via session.projectId; fall back to
     * the global current project when the session has no binding or the project no longer
     * exists.
     */
    private ai.emailclaw.emailclaw.model.ProjectInfo resolveSessionProject(
            String sessionId, ToolRuntimeContext context) {
        ai.emailclaw.emailclaw.model.ProjectInfo fallback = context.currentProject();
        if (sessionId == null || sessionId.isBlank()) {
            return fallback;
        }
        String boundProjectId =
                repository.loadSessions().stream()
                        .filter(s -> sessionId.equals(s.getId()))
                        .findFirst()
                        .map(ChatSessionInfo::getProjectId)
                        .orElse(null);
        if (boundProjectId == null || boundProjectId.isBlank()) {
            return fallback;
        }
        ai.emailclaw.emailclaw.model.ProjectInfo found =
                context.projectService.findById(boundProjectId);
        if (found == ai.emailclaw.emailclaw.service.ProjectService.PROJECT_DEFAULT
                && !ai.emailclaw.emailclaw.service.ProjectService.PROJECT_ID_DEFAULT.equals(
                        boundProjectId)) {
            return fallback;
        }
        return found;
    }

    private boolean skillAppliesToChannel(SkillInfo skill, String channel) {
        if ("emailclaw".equalsIgnoreCase(channel)
                && skill.name() != null
                && skill.name().toLowerCase(java.util.Locale.ROOT).startsWith("himalaya")) {
            return false;
        }
        if (skill.channels() == null
                || skill.channels().isEmpty()
                || skill.channels().contains("all")) {
            return true;
        }
        return channel == null || channel.isBlank() || skill.channels().contains(channel);
    }

    public PermissionContextState buildPermissionContext(
            AgentConfiguration config, String agentId) {
        PermissionContextState.Builder builder = PermissionContextState.builder();
        // Get PermissionMode
        String modeStr = governanceService.getPermissionMode(agentId);
        PermissionMode mode = parsePermissionMode(modeStr);
        builder.mode(mode);
        LOGGER.log(
                Level.INFO,
                "Building PermissionContext: agent={0}, mode={1}",
                new Object[] {agentId, mode});
        // Decide whether to add rules based on mode
        switch (mode) {
            case BYPASS -> {
                // Allow all tools directly, do not add any rules
                LOGGER.log(Level.INFO, "PermissionContext: BYPASS mode");
            }
            case DEFAULT -> {
                // Add askRules for guarded_tools
                SecuritySettings settings = repository.configManager().getSecuritySettings();
                List<String> guardedTools =
                        settings != null && settings.getToolGuard() != null
                                ? settings.getToolGuard().getGuardedTools()
                                : List.of();
                if (guardedTools.isEmpty()) {
                    guardedTools = defaultDangerousTools();
                }
                for (String toolName : guardedTools) {
                    builder.addAskRule(
                            toolName,
                            new PermissionRule(
                                    toolName,
                                    null,
                                    PermissionBehavior.ASK,
                                    "governance:guarded_tools"));
                }
                LOGGER.log(
                        Level.INFO,
                        "PermissionContext: {0} mode, guarded_tools={1}",
                        new Object[] {mode, guardedTools.size()});
            }
            case ACCEPT_EDITS, EXPLORE, DONT_ASK -> {
                // PermissionEngine automatically handles read-only/write/dont_ask logic, no extra
                // rules needed
                LOGGER.log(Level.INFO, "PermissionContext: {0} mode (auto handled)", mode);
            }
        }
        return builder.build();
    }

    /**
     * Pre-persists user-confirmed permission rules (e.g. from a HITL {@code ConfirmResult}) into
     * the session's {@link io.agentscope.core.state.AgentState} before rebuilding {@link
     * HarnessAgent} so that {@link #syncSessionPermissionContext} immediately reflects the newly
     * approved rules on the resumed turn.
     *
     * @param sessionId target session identifier
     * @param rules confirmed permission rules to merge into the session permission context
     */
    public void recordConfirmedPermissionRules(String sessionId, List<PermissionRule> rules) {
        if (sessionId == null
                || sessionId.isBlank()
                || rules == null
                || rules.isEmpty()
                || repository == null
                || repository.agentStateStore() == null) {
            return;
        }
        try {
            var stateStore = repository.agentStateStore();
            var existingOpt =
                    stateStore.get(
                            null,
                            sessionId,
                            "agent_state",
                            io.agentscope.core.state.AgentState.class);
            if (existingOpt.isPresent()) {
                io.agentscope.core.state.AgentState state = existingOpt.get();
                PermissionContextState currentCtx = state.getPermissionContext();
                if (currentCtx == null) {
                    currentCtx = PermissionContextState.builder().build();
                }
                state.setPermissionContext(currentCtx.withAddedRules(rules));
                stateStore.save(null, sessionId, "agent_state", state);
            }
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING,
                    "Failed to record confirmed permission rules for session=" + sessionId,
                    e);
        }
    }

    PermissionContextState syncSessionPermissionContext(
            String sessionId, PermissionContextState permissionContext) {
        if (sessionId == null
                || sessionId.isBlank()
                || permissionContext == null
                || repository == null
                || repository.agentStateStore() == null) {
            return permissionContext;
        }
        try {
            var stateStore = repository.agentStateStore();
            var existingOpt =
                    stateStore.get(
                            null,
                            sessionId,
                            "agent_state",
                            io.agentscope.core.state.AgentState.class);
            if (existingOpt.isPresent()) {
                io.agentscope.core.state.AgentState state = existingOpt.get();
                PermissionContextState currentCtx = state.getPermissionContext();
                PermissionContextState.Builder mergedBuilder =
                        PermissionContextState.builder().mode(permissionContext.getMode());
                permissionContext
                        .getWorkingDirectories()
                        .forEach(mergedBuilder::addWorkingDirectory);
                if (currentCtx != null && currentCtx.getWorkingDirectories() != null) {
                    currentCtx.getWorkingDirectories().forEach(mergedBuilder::addWorkingDirectory);
                }

                List<PermissionRule> allowAndDenyRules = new ArrayList<>();
                permissionContext
                        .getAllowRules()
                        .values()
                        .forEach(
                                list -> {
                                    if (list != null) {
                                        allowAndDenyRules.addAll(list);
                                    }
                                });
                if (currentCtx != null && currentCtx.getAllowRules() != null) {
                    currentCtx
                            .getAllowRules()
                            .values()
                            .forEach(
                                    list -> {
                                        if (list != null) {
                                            allowAndDenyRules.addAll(list);
                                        }
                                    });
                }
                permissionContext
                        .getDenyRules()
                        .values()
                        .forEach(
                                list -> {
                                    if (list != null) {
                                        allowAndDenyRules.addAll(list);
                                    }
                                });

                PermissionContextState mergedWithAllowAndDeny =
                        mergedBuilder.build().withAddedRules(allowAndDenyRules);
                Map<String, List<PermissionRule>> effectiveAllowRules =
                        mergedWithAllowAndDeny.getAllowRules();

                List<PermissionRule> effectiveAskRules = new ArrayList<>();
                permissionContext
                        .getAskRules()
                        .forEach(
                                (tool, rules) -> {
                                    if (rules == null) {
                                        return;
                                    }
                                    boolean hasUnconditionalAllow =
                                            effectiveAllowRules
                                                    .getOrDefault(tool, List.of())
                                                    .stream()
                                                    .anyMatch(
                                                            r ->
                                                                    r.ruleContent() == null
                                                                            || r.ruleContent()
                                                                                    .isBlank());
                                    if (!hasUnconditionalAllow) {
                                        effectiveAskRules.addAll(rules);
                                    }
                                });

                PermissionContextState effectiveCtx =
                        mergedWithAllowAndDeny.withAddedRules(effectiveAskRules);
                state.setPermissionContext(effectiveCtx);
                stateStore.save(null, sessionId, "agent_state", state);
                LOGGER.log(
                        Level.INFO,
                        "Synced PermissionContext into persisted AgentState: session={0}, mode={1}",
                        new Object[] {sessionId, effectiveCtx.getMode()});
                return effectiveCtx;
            }
        } catch (Exception e) {
            LOGGER.log(
                    Level.WARNING,
                    "Failed to sync PermissionContext into persisted AgentState for session="
                            + sessionId,
                    e);
        }
        return permissionContext;
    }

    public boolean selectedModelSupportsImage(ProviderInfo provider, String modelId) {
        if (provider == null || modelId == null) {
            return false;
        }
        return provider.allModels().stream()
                .filter(model -> modelId.equals(model.getId()))
                .findFirst()
                .map(model -> model.isSupportsImage())
                .orElse(false);
    }

    public boolean selectedModelSupportsVideo(ProviderInfo provider, String modelId) {
        if (provider == null || modelId == null) {
            return false;
        }
        return provider.allModels().stream()
                .filter(model -> modelId.equals(model.getId()))
                .findFirst()
                .map(model -> model.isSupportsVideo())
                .orElse(false);
    }

    /**
     * Parse PermissionMode string.
     */
    private PermissionMode parsePermissionMode(String value) {
        if (value == null || value.isBlank()) {
            return PermissionMode.DEFAULT;
        }
        try {
            return PermissionMode.fromString(value.toLowerCase().trim());
        } catch (IllegalArgumentException e) {
            LOGGER.log(Level.WARNING, "Unknown PermissionMode: {0}, fallback to DEFAULT", value);
            return PermissionMode.DEFAULT;
        }
    }

    /**
     * Return default dangerous tools list.
     */
    private List<String> defaultDangerousTools() {
        return List.of(
                "shell",
                "execute",
                "run_command",
                "execute_shell_command",
                "bash",
                "sh",
                "cmd",
                "terminal",
                "file_write",
                "write_file",
                "create_file",
                "file_read",
                "read_file",
                "edit_file",
                "file_delete",
                "delete_file",
                "http_request",
                "url_fetch",
                "curl",
                "web_fetch",
                BuiltInToolNames.BROWSER_USE,
                "env_set",
                "set_env");
    }
}
