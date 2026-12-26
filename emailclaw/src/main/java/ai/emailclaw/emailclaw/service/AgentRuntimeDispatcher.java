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
import ai.emailclaw.emailclaw.model.DelegationMode;
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.OrchestratorEngineStrategy;
import ai.emailclaw.emailclaw.model.OrchestratorSettings;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.SecuritySettings;
import ai.emailclaw.emailclaw.model.SkillInfo;
import ai.emailclaw.emailclaw.service.memory.CuratedMemoryStore;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoryRecallMiddleware;
import ai.emailclaw.emailclaw.service.orchestrator.ExecutorEscalationMiddleware;
import ai.emailclaw.emailclaw.service.orchestrator.ModelAttributionMiddleware;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.service.orchestrator.OrchestratorPhaseRoutingMiddleware;
import ai.emailclaw.emailclaw.service.orchestrator.OrchestratorPromptBuilder;
import ai.emailclaw.emailclaw.service.orchestrator.ParallelExecutorGateMiddleware;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolvedModelSpec;
import ai.emailclaw.emailclaw.service.orchestrator.SubagentApprovalEscalationMiddleware;
import ai.emailclaw.emailclaw.service.plan.PlanToHintMiddleware;
import ai.emailclaw.emailclaw.service.security.GovernanceService;
import ai.emailclaw.emailclaw.service.skill.EmailclawSkillVisibilityFilter;
import ai.emailclaw.emailclaw.service.skill.SkillGuardConfig;
import ai.emailclaw.emailclaw.service.skill.SkillLockGuard;
import ai.emailclaw.emailclaw.service.skill.SkillLockGuardMiddleware;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.tools.BuiltInToolNames;
import ai.emailclaw.emailclaw.tools.ShellToolConfig;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import io.agentscope.core.model.ExecutionConfig;
import io.agentscope.core.model.GenerateOptions;
import io.agentscope.core.model.Model;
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
import io.agentscope.harness.agent.workspace.LocalFsMode;
import io.agentscope.harness.agent.workspace.PathPolicy;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;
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

    private final ModelRoutingService modelRoutingService;

    private final SkillLockGuard skillLockGuard;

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
        this(
                repository,
                toolService,
                skillService,
                toolRuntimeContext,
                governanceService,
                rateLimitMiddleware,
                adaptiveFinalAnswerFilterMiddleware,
                toolResultDiffMiddleware,
                messageBusService,
                planToHintMiddleware,
                memoryRecallMiddleware,
                chatSessionRepository,
                artifactDeliveryTarget,
                null,
                null);
    }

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
            ArtifactDeliveryTarget artifactDeliveryTarget,
            ModelRoutingService modelRoutingService) {
        this(
                repository,
                toolService,
                skillService,
                toolRuntimeContext,
                governanceService,
                rateLimitMiddleware,
                adaptiveFinalAnswerFilterMiddleware,
                toolResultDiffMiddleware,
                messageBusService,
                planToHintMiddleware,
                memoryRecallMiddleware,
                chatSessionRepository,
                artifactDeliveryTarget,
                modelRoutingService,
                null);
    }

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
            ArtifactDeliveryTarget artifactDeliveryTarget,
            ModelRoutingService modelRoutingService,
            SkillLockGuard skillLockGuard) {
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
        this.modelRoutingService = modelRoutingService;
        this.skillLockGuard =
                skillLockGuard != null
                        ? skillLockGuard
                        : (repository != null && skillService != null
                                ? new SkillLockGuard(repository, skillService)
                                : null);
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
        ResolvedModelSpec fallbackSpec = resolveLegacyFallbackSpec(agent, provider);
        ResolvedExecutionPlan plan =
                ResolvedExecutionPlan.single(
                        provider, selectedModel(provider, modelId), modelId, fallbackSpec);
        return buildAgent(
                agent,
                plan,
                config,
                channel,
                sessionId,
                stateStoreOverride,
                refreshFrozenMemorySnapshot);
    }

    /**
     * Build a {@link HarnessAgent} using a resolved single-model or dual-model Orchestrator
     * execution plan.
     */
    public HarnessAgent buildAgent(
            AgentInfo agent,
            ResolvedExecutionPlan executionPlan,
            AgentConfiguration config,
            String channel,
            String sessionId) {
        return buildAgent(agent, executionPlan, config, channel, sessionId, null, false);
    }

    /**
     * Build a {@link HarnessAgent} using a resolved execution plan with optional ephemeral state
     * isolation.
     */
    public HarnessAgent buildAgent(
            AgentInfo agent,
            ResolvedExecutionPlan executionPlan,
            AgentConfiguration config,
            String channel,
            String sessionId,
            AgentStateStore stateStoreOverride,
            boolean refreshFrozenMemorySnapshot) {
        ResolvedModelSpec primarySpec = executionPlan.primarySpec();
        ProviderInfo provider = primarySpec.provider();
        String modelId = primarySpec.modelId();
        boolean orchestratorActive = executionPlan.isOrchestratorActive();
        LOGGER.log(
                Level.FINE,
                "Building HarnessAgent: mode={0}, provider={1}, model={2}",
                new Object[] {executionPlan.effectiveMode(), provider.getId(), modelId});
        LOGGER.log(
                Level.INFO,
                "Agent building started: agent={0}, mode={1}, provider={2}, model={3},"
                        + " executor={4}, channel={5}",
                new Object[] {
                    agent.getId(),
                    executionPlan.effectiveMode(),
                    provider.getId(),
                    modelId,
                    orchestratorActive
                            ? executionPlan.executorSpec().providerId()
                                    + "/"
                                    + executionPlan.executorSpec().modelId()
                            : "none",
                    channel
                });
        OpenAIChatModel model = buildChatModel(primarySpec);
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
        String enabledAcpSummary = formatEnabledAcpAgents();

        String contextInfoSection =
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
                                + " memory and configuration only)\n"
                                + "%s",
                        channel == null ? "unknown" : channel,
                        userId,
                        sessionId == null ? "unknown" : sessionId,
                        osUser,
                        userHome,
                        projectIdStr,
                        projectNameStr,
                        projectRoot,
                        mountedTargetDirsSummary,
                        agentWorkspace,
                        enabledAcpSummary);
        sysPrompt += contextInfoSection;
        if (orchestratorActive) {
            sysPrompt += OrchestratorPromptBuilder.buildOrchestratorProtocol(executionPlan);
        }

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
                    + "- Skill Lock Guardrail: Skills listed in `<locked_skills>` are manually"
                    + " locked by the user and strictly READ-ONLY. Never attempt to overwrite,"
                    + " patch, archive, or edit locked skill files or `.emailclaw-skill.json` /"
                    + " `skills/.usage.json`. To suggest changes to a locked skill, create a"
                    + " separate proposal named `<name>-proposed` or describe them in your reply.\n"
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
        String lockedSkillsBlock = buildLockedSkillsPromptBlock(agent.getId());
        if (!lockedSkillsBlock.isEmpty()) {
            sysPrompt += "\n\n" + lockedSkillsBlock;
        }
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

        boolean inSessionPhaseSwitch =
                orchestratorActive
                        && executionPlan.engineStrategy()
                                == OrchestratorEngineStrategy.IN_SESSION_PHASE_SWITCH;
        CompactionConfig.Builder compactionBuilder =
                CompactionConfig.builder().flushBeforeCompact(true);
        if (orchestratorActive
                && executionPlan.policySnapshot().isRouteAuxiliaryTasksToExecutor()) {
            compactionBuilder.model(buildChatModel(executionPlan.executorSpec()));
        } else if (!orchestratorActive && modelRoutingService != null) {
            modelRoutingService
                    .resolveAuxiliaryModel(agent)
                    .ifPresent(aux -> compactionBuilder.model(buildChatModel(aux)));
        }
        if (inSessionPhaseSwitch) {
            Integer alignedTrigger = computeAlignedCompactionTriggerTokens(executionPlan);
            if (alignedTrigger != null && alignedTrigger > 0) {
                compactionBuilder.triggerTokens(alignedTrigger);
                LOGGER.log(
                        Level.INFO,
                        "Aligned IN_SESSION_PHASE_SWITCH compaction triggerTokens={0} for"
                                + " pair {1} <-> {2}",
                        new Object[] {
                            alignedTrigger,
                            executionPlan.primarySpec().modelId(),
                            executionPlan.executorSpec().modelId()
                        });
            }
        }

        ResolvedModelSpec fallbackSpec = executionPlan.primaryFallbackSpec();
        ModelAttributionMiddleware parentAttributionMiddleware =
                new ModelAttributionMiddleware(
                        provider.getId(),
                        modelId,
                        fallbackSpec != null ? fallbackSpec.providerId() : null,
                        fallbackSpec != null ? fallbackSpec.modelId() : null,
                        orchestratorActive
                                ? ModelAttributionMiddleware.ROLE_ORCHESTRATOR
                                : ModelAttributionMiddleware.ROLE_SINGLE);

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
                        .compaction(compactionBuilder.build())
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
                        .middleware(parentAttributionMiddleware)
                        .middleware(rateLimitMiddleware)
                        .middleware(adaptiveFinalAnswerFilterMiddleware)
                        .middleware(toolResultDiffMiddleware)
                        .middleware(planToHintMiddleware)
                        .middleware(memoryRecallMiddleware);
        if (skillLockGuard != null) {
            builder.middleware(
                    new SkillLockGuardMiddleware(
                            skillLockGuard, agent.getId(), projectRoot, configuredName, null));
        }

        if (fallbackSpec != null && !fallbackSpec.modelId().isBlank()) {
            OpenAIChatModel fallbackModel = buildChatModel(fallbackSpec);
            builder.fallbackModel(fallbackModel);
            final String fbModelId = fallbackSpec.modelId();
            builder.failoverListener(
                    (primaryModel, error) -> {
                        LOGGER.log(
                                Level.WARNING,
                                "Model failover triggered for agent {0}: switching from {1} to {2}"
                                        + " due to: {3}",
                                new Object[] {
                                    agent.getId(),
                                    primaryModel != null ? primaryModel.getModelName() : "primary",
                                    fbModelId,
                                    error != null ? error.getMessage() : "unknown"
                                });
                    });
        }

        if (modelRoutingService != null || orchestratorActive) {
            builder.modelResolver(
                    rawModelSpec -> resolveSubagentModel(rawModelSpec, executionPlan));
        }

        // Note: External ACP CLI agents (opencode, qwen_code, claude_code, codex) are invoked as
        // out-of-process CLI workers via AgentManagementTool (delegate_external_agent /
        // chat_with_agent) and intentionally NOT registered as local HarnessAgent
        // SubagentDeclarations, avoiding fake in-process clones that burn the parent model.

        if (inSessionPhaseSwitch) {
            ResolvedModelSpec orchSpec = executionPlan.primarySpec();
            ResolvedModelSpec execSpec = executionPlan.executorSpec();
            OpenAIChatModel execModel = buildChatModel(execSpec);
            OrchestratorSettings policy = executionPlan.policySnapshot();
            builder.middleware(
                    new OrchestratorPhaseRoutingMiddleware(
                            model,
                            orchSpec.providerId(),
                            orchSpec.modelId(),
                            execModel,
                            execSpec.providerId(),
                            execSpec.modelId(),
                            policy.getMaxConsecutiveExecutorFailures(),
                            policy.isRequireOrchestratorReview()));
            LOGGER.log(
                    Level.INFO,
                    "Mounted OrchestratorPhaseRoutingMiddleware (IN_SESSION_PHASE_SWITCH):"
                            + " orchestrator={0}/{1}, executor={2}/{3}",
                    new Object[] {
                        orchSpec.providerId(),
                        orchSpec.modelId(),
                        execSpec.providerId(),
                        execSpec.modelId()
                    });
        } else if (orchestratorActive) {
            final Path finalProjectRoot = projectRoot;
            final List<Path> finalAdditionalRoots = List.copyOf(additionalRoots);
            final String finalContextSection = contextInfoSection;
            builder.middleware(
                    new ParallelExecutorGateMiddleware(
                            executionPlan.policySnapshot().getMaxParallelExecutors()));

            builder.subagentFactory(
                    OrchestratorPromptBuilder.SUBAGENT_EXECUTOR,
                    "Fast, cost-efficient execution worker running "
                            + executionPlan.executorSpec().displayName()
                            + " for file edits, code generation, shell commands, builds, and"
                            + " tests.",
                    ignored ->
                            buildExecutorSubagent(
                                    agent,
                                    executionPlan,
                                    config,
                                    agentWorkspace,
                                    finalProjectRoot,
                                    finalAdditionalRoots,
                                    filesystemSpec,
                                    permissionContext,
                                    finalContextSection,
                                    effectiveStateStore));

            builder.subagentFactory(
                    OrchestratorPromptBuilder.SUBAGENT_EXPLORER,
                    "Fast, strictly read-only reconnaissance specialist running "
                            + executionPlan.executorSpec().displayName()
                            + " for codebase scanning, file reading, grep/glob searches, and"
                            + " lookups.",
                    ignored ->
                            buildExplorerSubagent(
                                    agent,
                                    executionPlan,
                                    config,
                                    agentWorkspace,
                                    finalProjectRoot,
                                    finalAdditionalRoots,
                                    filesystemSpec,
                                    finalContextSection,
                                    effectiveStateStore));

            // Override built-in general-purpose subagent so it uses Executor Model + reconciled
            // Emailclaw toolkit instead of burning the Orchestrator Model or bypassing PathPolicy.
            builder.subagentFactory(
                    OrchestratorPromptBuilder.SUBAGENT_GENERAL_PURPOSE,
                    "General-purpose execution subagent powered by Executor Model ("
                            + executionPlan.executorSpec().displayName()
                            + "). Use for isolated tactical tasks.",
                    ignored ->
                            buildExecutorSubagent(
                                    agent,
                                    executionPlan,
                                    config,
                                    agentWorkspace,
                                    finalProjectRoot,
                                    finalAdditionalRoots,
                                    filesystemSpec,
                                    permissionContext,
                                    finalContextSection,
                                    effectiveStateStore));
        }

        builder.conflictPolicy(ConflictPolicy.APPEND_MERGE);
        LOGGER.info("Configured HarnessAgent ConflictPolicy to APPEND_MERGE");
        HarnessAgent harnessAgent = builder.build();
        Toolkit agentToolkit = harnessAgent.getToolkit();
        if (agentToolkit != null) {
            ShellToolConfig shellToolConfig =
                    buildShellToolConfig(
                            harnessAgent,
                            agent.getId(),
                            projectRoot,
                            agentWorkspace,
                            additionalRoots,
                            config.getShellCommandTimeout());
            SkillGuardConfig skillGuardConfig =
                    skillLockGuard != null
                            ? new SkillGuardConfig(
                                    skillLockGuard, agent.getId(), configuredName, null)
                            : null;
            toolService.reconcileAgentToolkit(
                    agentToolkit, toolkit, toolRuntimeContext, shellToolConfig, skillGuardConfig);
            PermissionMode activeMode =
                    permissionContext != null ? permissionContext.getMode() : PermissionMode.BYPASS;
            if (orchestratorActive
                    && !inSessionPhaseSwitch
                    && executionPlan.delegationMode() == DelegationMode.STRICT
                    && activeMode != PermissionMode.DEFAULT
                    && activeMode != PermissionMode.ACCEPT_EDITS) {
                removeStrictOrchestratorMutatingTools(agentToolkit);
            }
        }
        return harnessAgent;
    }

    static Integer computeAlignedCompactionTriggerTokens(ResolvedExecutionPlan executionPlan) {
        if (executionPlan == null
                || executionPlan.primarySpec() == null
                || executionPlan.executorSpec() == null) {
            return null;
        }
        Integer orchWin =
                executionPlan.primarySpec().modelInfo() != null
                        ? executionPlan.primarySpec().modelInfo().getMaxInputLength()
                        : null;
        Integer execWin =
                executionPlan.executorSpec().modelInfo() != null
                        ? executionPlan.executorSpec().modelInfo().getMaxInputLength()
                        : null;
        int minWindow = 0;
        if (orchWin != null && orchWin > 0 && execWin != null && execWin > 0) {
            minWindow = Math.min(orchWin, execWin);
        } else if (execWin != null && execWin > 0) {
            minWindow = execWin;
        } else if (orchWin != null && orchWin > 0) {
            minWindow = orchWin;
        }
        if (minWindow <= 0) {
            return null;
        }
        // Mirror CompactionConfig's 20k reserved headroom while guaranteeing a sane lower bound
        return Math.max(4_000, minWindow - 20_000);
    }

    /**
     * Builds an isolated, leaf-only Executor {@link HarnessAgent} bound to the configured Executor
     * Model with full {@link ToolService#reconcileAgentToolkit} alignment.
     */
    HarnessAgent buildExecutorSubagent(
            AgentInfo parentAgent,
            ResolvedExecutionPlan executionPlan,
            AgentConfiguration config,
            Path agentWorkspace,
            Path projectRoot,
            List<Path> additionalRoots,
            LocalFilesystemSpec filesystemSpec,
            PermissionContextState permissionContext,
            String contextInfoSection,
            AgentStateStore stateStore) {
        ResolvedModelSpec execSpec = executionPlan.executorSpec();
        ResolvedModelSpec execFallback = executionPlan.executorFallbackSpec();
        OrchestratorSettings policy = executionPlan.policySnapshot();

        OpenAIChatModel execModel = buildChatModel(execSpec);
        Toolkit subRawToolkit = toolService.buildToolkit(toolRuntimeContext);

        ExecutionConfig toolExecConfig =
                ExecutionConfig.builder()
                        .timeout(
                                Duration.ofSeconds(
                                        Math.max(
                                                config.effectiveTaskExecutionTimeoutSeconds(),
                                                1800)))
                        .maxAttempts(1)
                        .build();

        ModelAttributionMiddleware execAttribution =
                new ModelAttributionMiddleware(
                        execSpec.providerId(),
                        execSpec.modelId(),
                        execFallback != null ? execFallback.providerId() : null,
                        execFallback != null ? execFallback.modelId() : null,
                        ModelAttributionMiddleware.ROLE_EXECUTOR);

        AtomicReference<Toolkit> builtSubToolkitRef = new AtomicReference<>();
        SubagentApprovalEscalationMiddleware approvalEscalationMiddleware =
                new SubagentApprovalEscalationMiddleware(
                        permissionContext, builtSubToolkitRef::get);

        HarnessAgent.Builder sub =
                HarnessAgent.builder()
                        .name(OrchestratorPromptBuilder.SUBAGENT_EXECUTOR)
                        .agentId(
                                parentAgent.getId()
                                        + ":"
                                        + OrchestratorPromptBuilder.SUBAGENT_EXECUTOR)
                        .description("Isolated Executor worker subagent")
                        .sysPrompt(
                                OrchestratorPromptBuilder.buildExecutorSystemPrompt(
                                        contextInfoSection,
                                        policy.getMaxConsecutiveExecutorFailures()))
                        .model(execModel)
                        .toolkit(subRawToolkit)
                        .toolExecutionConfig(toolExecConfig)
                        .stateStore(stateStore)
                        .workspace(agentWorkspace)
                        .filesystem(filesystemSpec)
                        .disableSubagents()
                        .disableWebTools()
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .compaction(CompactionConfig.builder().flushBeforeCompact(true).build())
                        .enablePendingToolRecovery(true)
                        .maxIters(policy.getExecutorMaxIterations())
                        .permissionContext(permissionContext)
                        .middleware(execAttribution)
                        .middleware(approvalEscalationMiddleware)
                        .middleware(rateLimitMiddleware)
                        .middleware(toolResultDiffMiddleware)
                        .middleware(
                                new ExecutorEscalationMiddleware(
                                        policy.getMaxConsecutiveExecutorFailures()));
        if (skillLockGuard != null) {
            sub.middleware(
                    new SkillLockGuardMiddleware(
                            skillLockGuard,
                            parentAgent.getId(),
                            projectRoot,
                            OrchestratorPromptBuilder.SUBAGENT_EXECUTOR,
                            null));
        }

        if (execFallback != null && !execFallback.modelId().isBlank()) {
            sub.fallbackModel(buildChatModel(execFallback));
        }

        HarnessAgent subAgent = sub.build();
        Toolkit subToolkit = subAgent.getToolkit();
        if (subToolkit != null) {
            ShellToolConfig shellToolConfig =
                    buildShellToolConfig(
                            subAgent,
                            parentAgent.getId(),
                            projectRoot,
                            agentWorkspace,
                            additionalRoots,
                            config.getShellCommandTimeout());
            SkillGuardConfig skillGuardConfig =
                    skillLockGuard != null
                            ? new SkillGuardConfig(
                                    skillLockGuard,
                                    parentAgent.getId(),
                                    OrchestratorPromptBuilder.SUBAGENT_EXECUTOR,
                                    null)
                            : null;
            toolService.reconcileAgentToolkit(
                    subToolkit,
                    subRawToolkit,
                    toolRuntimeContext,
                    shellToolConfig,
                    skillGuardConfig);
            // Enforce Orchestrator-reviews-then-delivers & no nested inter-agent detour
            subToolkit.removeTool("deliver_artifact");
            subToolkit.removeTool(BuiltInToolNames.CHAT_WITH_AGENT);
            subToolkit.removeTool(BuiltInToolNames.SUBMIT_TO_AGENT);
            subToolkit.removeTool(BuiltInToolNames.CHECK_AGENT_TASK);
            subToolkit.removeTool(BuiltInToolNames.DELEGATE_EXTERNAL_AGENT);
            builtSubToolkitRef.set(subToolkit);
        }
        return subAgent;
    }

    /**
     * Builds a strictly read-only Explorer {@link HarnessAgent} bound to the configured Executor
     * Model with {@link PermissionMode#EXPLORE} and shell execution disabled.
     */
    HarnessAgent buildExplorerSubagent(
            AgentInfo parentAgent,
            ResolvedExecutionPlan executionPlan,
            AgentConfiguration config,
            Path agentWorkspace,
            Path projectRoot,
            List<Path> additionalRoots,
            LocalFilesystemSpec filesystemSpec,
            String contextInfoSection,
            AgentStateStore stateStore) {
        ResolvedModelSpec execSpec = executionPlan.executorSpec();
        ResolvedModelSpec execFallback = executionPlan.executorFallbackSpec();
        OrchestratorSettings policy = executionPlan.policySnapshot();

        OpenAIChatModel execModel = buildChatModel(execSpec);
        Toolkit subRawToolkit = toolService.buildToolkit(toolRuntimeContext);

        PermissionContextState explorePermissions =
                PermissionContextState.builder().mode(PermissionMode.EXPLORE).build();

        ModelAttributionMiddleware explorerAttribution =
                new ModelAttributionMiddleware(
                        execSpec.providerId(),
                        execSpec.modelId(),
                        execFallback != null ? execFallback.providerId() : null,
                        execFallback != null ? execFallback.modelId() : null,
                        ModelAttributionMiddleware.ROLE_EXPLORER);

        HarnessAgent.Builder sub =
                HarnessAgent.builder()
                        .name(OrchestratorPromptBuilder.SUBAGENT_EXPLORER)
                        .agentId(
                                parentAgent.getId()
                                        + ":"
                                        + OrchestratorPromptBuilder.SUBAGENT_EXPLORER)
                        .description("Strictly read-only Explorer reconnaissance subagent")
                        .sysPrompt(
                                OrchestratorPromptBuilder.buildExplorerSystemPrompt(
                                        contextInfoSection))
                        .model(execModel)
                        .toolkit(subRawToolkit)
                        .stateStore(stateStore)
                        .workspace(agentWorkspace)
                        .filesystem(filesystemSpec)
                        .disableSubagents()
                        .disableShellTool()
                        .disableWebTools()
                        .disableMemoryTools()
                        .disableMemoryHooks()
                        .compaction(CompactionConfig.builder().flushBeforeCompact(true).build())
                        .enablePendingToolRecovery(true)
                        .maxIters(policy.getExplorerMaxIterations())
                        .permissionContext(explorePermissions)
                        .middleware(explorerAttribution)
                        .middleware(rateLimitMiddleware);

        if (execFallback != null && !execFallback.modelId().isBlank()) {
            sub.fallbackModel(buildChatModel(execFallback));
        }

        HarnessAgent subAgent = sub.build();
        Toolkit subToolkit = subAgent.getToolkit();
        if (subToolkit != null) {
            toolService.reconcileAgentToolkit(subToolkit, subRawToolkit, toolRuntimeContext, null);
            removeExplorerMutatingTools(subToolkit);
        }
        return subAgent;
    }

    private Model resolveSubagentModel(String rawModelSpec, ResolvedExecutionPlan plan) {
        if (rawModelSpec == null || rawModelSpec.isBlank()) {
            return null;
        }
        if (modelRoutingService != null) {
            return modelRoutingService
                    .resolveModelReference(rawModelSpec, plan)
                    .map(this::buildChatModel)
                    .orElse(null);
        }
        if ("executor".equalsIgnoreCase(rawModelSpec.trim())
                && plan != null
                && plan.executorSpec() != null) {
            return buildChatModel(plan.executorSpec());
        }
        if ("orchestrator".equalsIgnoreCase(rawModelSpec.trim())
                && plan != null
                && plan.primarySpec() != null) {
            return buildChatModel(plan.primarySpec());
        }
        return null;
    }

    private OpenAIChatModel buildChatModel(ResolvedModelSpec spec) {
        ProviderInfo provider = spec.provider();
        String modelId = spec.modelId();
        ModelInfo modelInfo =
                spec.modelInfo() != null ? spec.modelInfo() : selectedModel(provider, modelId);
        return OpenAIChatModel.builder()
                .apiKey(ProviderRequestOptions.apiKeyFor(provider))
                .baseUrl(provider.getBaseUrl())
                .modelName(modelId)
                .stream(true)
                .generateOptions(buildGenerateOptions(provider, modelInfo, spec.reasoningEffort()))
                .nativeStructuredOutputWithTools(provider.isNativeStructuredOutputWithTools())
                .build();
    }

    private ResolvedModelSpec resolveLegacyFallbackSpec(AgentInfo agent, ProviderInfo primary) {
        if (agent == null
                || agent.getFallbackModelId() == null
                || agent.getFallbackModelId().isBlank()) {
            return null;
        }
        ProviderInfo fallbackProvider = primary;
        if (agent.getFallbackProviderId() != null && !agent.getFallbackProviderId().isBlank()) {
            fallbackProvider =
                    repository.loadProviders().stream()
                            .filter(p -> p.getId().equals(agent.getFallbackProviderId()))
                            .findFirst()
                            .orElse(primary);
        }
        if (fallbackProvider == null) {
            return null;
        }
        return new ResolvedModelSpec(
                fallbackProvider,
                selectedModel(fallbackProvider, agent.getFallbackModelId()),
                agent.getFallbackModelId(),
                "");
    }

    private static void removeStrictOrchestratorMutatingTools(Toolkit toolkit) {
        for (String toolName :
                List.of("write_file", "edit_file", "delete_file", "execute", "run_command")) {
            toolkit.removeTool(toolName);
        }
    }

    private static void removeExplorerMutatingTools(Toolkit toolkit) {
        for (String toolName :
                List.of(
                        "write_file",
                        "edit_file",
                        "delete_file",
                        "execute",
                        "run_command",
                        "deliver_artifact",
                        "mount_project_additional_dirs",
                        "manage_memory",
                        "save_project_memory",
                        "save_global_preference",
                        "skill_manage",
                        "propose_skill",
                        BuiltInToolNames.CHAT_WITH_AGENT,
                        BuiltInToolNames.SUBMIT_TO_AGENT,
                        BuiltInToolNames.CHECK_AGENT_TASK,
                        BuiltInToolNames.DELEGATE_EXTERNAL_AGENT)) {
            toolkit.removeTool(toolName);
        }
    }

    private String buildLockedSkillsPromptBlock(String agentId) {
        if (skillService == null || agentId == null || agentId.isBlank()) {
            return "";
        }
        List<SkillInfo> lockedSkills = skillService.listLockedSkills(agentId);
        if (lockedSkills.isEmpty()) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("<locked_skills>\n");
        sb.append(
                "The following skills are LOCKED by the user and strictly READ-ONLY (do not call"
                        + " skill_manage create/edit/patch/write_file/remove_file/delete, nor edit"
                        + " their files directly):\n");
        for (SkillInfo skill : lockedSkills) {
            sb.append("- ").append(skill.name());
            if (!skill.lockReason().isBlank()) {
                sb.append(" (reason: ").append(skill.lockReason()).append(')');
            }
            sb.append('\n');
        }
        sb.append(
                "If you discover an improvement for a locked skill, propose a new draft named"
                        + " `<name>-proposed` or report the suggestion in your reply.\n");
        sb.append("</locked_skills>");
        return sb.toString();
    }

    /**
     * Builds the immutable {@link ShellToolConfig} for replacing AgentScope's default {@code
     * ShellExecuteTool} with Emailclaw's policy-aware implementation.
     */
    private ShellToolConfig buildShellToolConfig(
            HarnessAgent harnessAgent,
            String agentId,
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
                sandbox,
                projectRoot,
                PathPolicy.of(policyRoots),
                defaultShellTimeoutSeconds,
                skillLockGuard,
                agentId);
    }

    private GenerateOptions buildGenerateOptions(
            ProviderInfo provider, ModelInfo model, String reasoningEffort) {
        Map<String, String> headers = ProviderRequestOptions.headersFor(provider);
        Map<String, Object> bodyParams =
                ProviderRequestOptions.bodyParamsFor(provider, model, reasoningEffort);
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

    private String formatEnabledAcpAgents() {
        if (repository == null || repository.configManager() == null) {
            return "";
        }
        List<AcpAgentInfo> acpAgents = repository.configManager().getAcpAgents();
        if (acpAgents == null || acpAgents.isEmpty()) {
            return "";
        }
        List<String> keys =
                acpAgents.stream()
                        .filter(
                                a ->
                                        a != null
                                                && a.isEnabled()
                                                && a.getKey() != null
                                                && !a.getKey().isBlank())
                        .map(AcpAgentInfo::getKey)
                        .toList();
        if (keys.isEmpty()) {
            return "";
        }
        return "- External ACP CLI Agents (invoke via `delegate_external_agent` or"
                + " `chat_with_agent`, NOT `agent_spawn`): "
                + String.join(", ", keys)
                + "\n";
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
