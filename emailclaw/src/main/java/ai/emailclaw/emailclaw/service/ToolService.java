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

import ai.emailclaw.emailclaw.browser.BrowserSessionManager;
import ai.emailclaw.emailclaw.model.McpClientInfo;
import ai.emailclaw.emailclaw.model.ToolInfo;
import ai.emailclaw.emailclaw.plugin.PluginRegistry;
import ai.emailclaw.emailclaw.service.skill.GuardedProposeSkillTool;
import ai.emailclaw.emailclaw.service.skill.GuardedSkillManageTool;
import ai.emailclaw.emailclaw.service.skill.SkillGuardConfig;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.ConfigManager;
import ai.emailclaw.emailclaw.tools.BuiltInToolNames;
import ai.emailclaw.emailclaw.tools.EmailclawShellExecuteTool;
import ai.emailclaw.emailclaw.tools.Fts5MemorySearchTool;
import ai.emailclaw.emailclaw.tools.Fts5SessionSearchTool;
import ai.emailclaw.emailclaw.tools.NetworkFetchTool;
import ai.emailclaw.emailclaw.tools.ShellToolConfig;
import ai.emailclaw.emailclaw.tools.ToolRegistry;
import ai.emailclaw.emailclaw.tools.UserPeerDialecticTool;
import ai.emailclaw.emailclaw.tools.fetch.WebFetchFallbackCoordinator;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.Toolkit;
import io.agentscope.core.tool.mcp.McpClientBuilder;
import io.agentscope.core.tool.mcp.McpClientWrapper;
import io.agentscope.core.util.JsonUtils;
import io.agentscope.harness.agent.tool.ProposeSkillTool;
import io.agentscope.harness.agent.tool.ShellExecuteTool;
import io.agentscope.harness.agent.tool.SkillManageTool;
import io.agentscope.harness.agent.tools.McpServerConfig;
import io.agentscope.harness.agent.tools.McpServerRegistrar;
import io.agentscope.harness.agent.tools.McpServerRegistrationResult;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.stream.Collectors;

/**
 * Tool toggle and registry service adhering strictly to Pure Dependency Injection principles.
 */
public class ToolService {
    private static final Logger LOGGER = Logger.getLogger(ToolService.class.getName());

    private final Object toolsLock = new Object();
    private final ConfigManager configManager;
    private final PluginRegistry pluginRegistry;
    private final McpService mcpService;
    private final WebFetchFallbackCoordinator webFetchCoordinator;
    private final BrowserSessionManager browserSessionManager;

    /** Default vision model name, used for multi-modal tools. */
    private String defaultVisionModel = "gpt-4o";

    /** Fixed prompt text returned to the model when the tool is disabled. */
    public static final String TOOL_DISABLED_MESSAGE = "Tool disabled.";

    public ToolService(
            ConfigManager configManager,
            PluginRegistry pluginRegistry,
            McpService mcpService,
            WebFetchFallbackCoordinator webFetchCoordinator) {
        this(configManager, pluginRegistry, mcpService, webFetchCoordinator, null);
    }

    public ToolService(
            ConfigManager configManager,
            PluginRegistry pluginRegistry,
            McpService mcpService,
            WebFetchFallbackCoordinator webFetchCoordinator,
            BrowserSessionManager browserSessionManager) {
        this.configManager =
                Objects.requireNonNull(configManager, "configManager must not be null");
        this.pluginRegistry =
                Objects.requireNonNull(pluginRegistry, "pluginRegistry must not be null");
        this.mcpService = mcpService;
        this.webFetchCoordinator = webFetchCoordinator;
        this.browserSessionManager = browserSessionManager;
        LOGGER.info(
                "ToolService initialized with WebFetchFallbackCoordinator and"
                        + " BrowserSessionManager");
    }

    public ToolService(
            AppContext repository,
            PluginRegistry pluginRegistry,
            McpService mcpService,
            WebFetchFallbackCoordinator webFetchCoordinator) {
        this(
                Objects.requireNonNull(repository, "repository must not be null").configManager(),
                pluginRegistry,
                mcpService,
                webFetchCoordinator,
                null);
    }

    public ToolService(
            AppContext repository,
            PluginRegistry pluginRegistry,
            McpService mcpService,
            WebFetchFallbackCoordinator webFetchCoordinator,
            BrowserSessionManager browserSessionManager) {
        this(
                Objects.requireNonNull(repository, "repository must not be null").configManager(),
                pluginRegistry,
                mcpService,
                webFetchCoordinator,
                browserSessionManager);
    }

    public List<ToolInfo> list() {
        List<ToolInfo> stored = new ArrayList<>(configManager.getTools(ToolCatalog.defaults()));
        Set<String> storedNames = stored.stream().map(ToolInfo::name).collect(Collectors.toSet());
        for (String pluginToolName : pluginRegistry.getTools().keySet()) {
            if (!storedNames.contains(pluginToolName)) {
                LOGGER.info("Discovered new plugin tool: " + pluginToolName);
                stored.add(
                        new ToolInfo(pluginToolName, "Plugin tool: " + pluginToolName, true, true));
            }
        }
        return stored;
    }

    public void setEnabled(String toolName, boolean enabled) {
        synchronized (toolsLock) {
            List<ToolInfo> tools = list();
            List<ToolInfo> updated =
                    tools.stream()
                            .map(
                                    item ->
                                            item.name().equals(toolName)
                                                    ? item.withEnabled(enabled)
                                                    : item)
                            .toList();
            configManager.saveTools(updated);
        }
        LOGGER.log(
                Level.INFO,
                "Set tool switch: tool={0}, enabled={1}",
                new Object[] {toolName, enabled});
    }

    public void disableAll() {
        synchronized (toolsLock) {
            List<ToolInfo> tools = list();
            List<ToolInfo> updated = tools.stream().map(item -> item.withEnabled(false)).toList();
            configManager.saveTools(updated);
        }
    }

    public void enableAll() {
        synchronized (toolsLock) {
            List<ToolInfo> tools = list();
            List<ToolInfo> updated = tools.stream().map(item -> item.withEnabled(true)).toList();
            configManager.saveTools(updated);
        }
    }

    public String getDefaultVisionModel() {
        return defaultVisionModel;
    }

    public void setDefaultVisionModel(String defaultVisionModel) {
        if (defaultVisionModel != null && !defaultVisionModel.isBlank()) {
            this.defaultVisionModel = defaultVisionModel;
            LOGGER.log(Level.INFO, "Set default vision model: {0}", defaultVisionModel);
        }
    }

    public Toolkit buildToolkit(ToolRuntimeContext context) {
        LOGGER.info("Tool registration start: start building Toolkit and built-in tools");
        Set<String> enabled =
                list().stream()
                        .filter(item -> item.enabled())
                        .map(item -> item.name())
                        .collect(Collectors.toSet());
        Toolkit toolkit = new Toolkit();
        ToolRegistry.registerAll(
                toolkit, context, enabled, webFetchCoordinator, browserSessionManager);

        for (Map.Entry<String, Object> entry : pluginRegistry.getTools().entrySet()) {
            if (enabled.contains(entry.getKey())) {
                toolkit.registerTool(entry.getValue());
                LOGGER.log(Level.FINE, "Registered plugin tool to Toolkit: {0}", entry.getKey());
            }
        }

        // Register configured MCP servers
        registerMcpServers(toolkit);

        LOGGER.log(Level.FINE, "Build Toolkit, enabled tool count: {0}", enabled.size());
        return toolkit;
    }

    /**
     * Gets the singleton coordinator for multi-tier web fetch fallbacks.
     *
     * @return fallback coordinator instance
     */
    public WebFetchFallbackCoordinator getWebFetchCoordinator() {
        return webFetchCoordinator;
    }

    /**
     * Reconciles the agent toolkit after HarnessAgent construction to ensure Emailclaw's
     * unified tools take precedence over AgentScope defaults, directly blocking AgentScope's
     * naive Tavily-based web_search while allowing Parallel AI and Exa MCP search tools to be used.
     *
     * @param agentToolkit active toolkit from the built agent
     * @param originalToolkit source toolkit containing configured MCP tools before agent build
     * @param context tool runtime context
     */
    public void reconcileAgentToolkit(
            Toolkit agentToolkit, Toolkit originalToolkit, ToolRuntimeContext context) {
        reconcileAgentToolkit(agentToolkit, originalToolkit, context, null);
    }

    /**
     * Reconciles the agent toolkit after HarnessAgent construction with optional policy-aware
     * shell tool override.
     *
     * @param agentToolkit active toolkit from the built agent
     * @param originalToolkit source toolkit containing configured MCP tools before agent build
     * @param context tool runtime context
     * @param shellToolConfig optional shell execution configuration used to replace AgentScope's
     *     default {@code execute} tool with {@link EmailclawShellExecuteTool}
     */
    public void reconcileAgentToolkit(
            Toolkit agentToolkit,
            Toolkit originalToolkit,
            ToolRuntimeContext context,
            ShellToolConfig shellToolConfig) {
        reconcileAgentToolkit(agentToolkit, originalToolkit, context, shellToolConfig, null);
    }

    /**
     * Reconciles the agent toolkit after HarnessAgent construction with optional policy-aware
     * shell tool override and manual skill-lock tool wrappers.
     *
     * @param agentToolkit active toolkit from the built agent
     * @param originalToolkit source toolkit containing configured MCP tools before agent build
     * @param context tool runtime context
     * @param shellToolConfig optional shell execution configuration used to replace AgentScope's
     *     default {@code execute} tool with {@link EmailclawShellExecuteTool}
     * @param skillGuardConfig optional configuration used to wrap {@code skill_manage} and {@code
     *     propose_skill} with user-lock enforcement
     */
    public void reconcileAgentToolkit(
            Toolkit agentToolkit,
            Toolkit originalToolkit,
            ToolRuntimeContext context,
            ShellToolConfig shellToolConfig,
            SkillGuardConfig skillGuardConfig) {
        if (agentToolkit == null) {
            return;
        }
        LOGGER.info(
                "Reconciling agent toolkit: ensuring Emailclaw unified tools and MCP search"
                        + " override HarnessAgent defaults");

        // Directly block / remove AgentScope's naive Tavily-dependent WebSearchTool
        agentToolkit.removeTool("web_search");

        // If an MCP server (e.g. Parallel AI Search) provided web_search, restore it onto agent
        // toolkit
        if (originalToolkit != null) {
            AgentTool mcpSearchTool = originalToolkit.getTool("web_search");
            if (mcpSearchTool != null) {
                agentToolkit.registerAgentTool(mcpSearchTool);
                LOGGER.info("Restored MCP web_search tool onto agent toolkit.");
            }
        }

        if (shellToolConfig != null && agentToolkit.getTool(ShellExecuteTool.NAME) != null) {
            agentToolkit.removeTool(ShellExecuteTool.NAME);
            agentToolkit.registerTool(new EmailclawShellExecuteTool(shellToolConfig));
            LOGGER.log(
                    Level.INFO,
                    "Replaced default AgentScope ShellExecuteTool with EmailclawShellExecuteTool:"
                            + " projectRoot={0}, allowedRoots={1}, defaultTimeout={2}s",
                    new Object[] {
                        shellToolConfig.projectRoot(),
                        shellToolConfig.pathPolicy().roots().size(),
                        shellToolConfig.defaultTimeoutSeconds()
                    });
        }

        Set<String> enabled =
                list().stream()
                        .filter(ToolInfo::enabled)
                        .map(ToolInfo::name)
                        .collect(Collectors.toSet());
        if (enabled.contains(BuiltInToolNames.WEB_FETCH) && webFetchCoordinator != null) {
            NetworkFetchTool networkFetchTool =
                    new NetworkFetchTool(webFetchCoordinator, browserSessionManager);
            networkFetchTool.init(context, enabled);
            agentToolkit.registerTool(networkFetchTool);
            LOGGER.info(
                    "Successfully re-registered Emailclaw NetworkFetchTool onto agent toolkit,"
                            + " replacing default AgentScope WebFetchTool.");
        }

        if (context != null && context.getFts5SearchService() != null) {
            agentToolkit.removeTool("session_search");
            agentToolkit.registerTool(
                    new Fts5SessionSearchTool(context.getFts5SearchService(), context));
            agentToolkit.removeTool("memory_search");
            agentToolkit.registerTool(
                    new Fts5MemorySearchTool(context.getFts5SearchService(), context));
            LOGGER.info(
                    "Replaced default session_search and memory_search with SQLite FTS5 CJK"
                            + " tools.");
        }

        if (context != null && context.getDialecticUserModelingService() != null) {
            agentToolkit.registerTool(
                    new UserPeerDialecticTool(context.getDialecticUserModelingService(), context));
            LOGGER.info("Registered Honcho query_user_model tool onto agent toolkit.");
        }

        if (context != null
                && (context.getFts5SearchService() != null
                        || context.getCuratedMemoryStore() != null)) {
            agentToolkit.removeTool("memory_save");
            agentToolkit.removeTool("memory_get");
            LOGGER.info(
                    "Removed unbounded default memory_save/memory_get tools in favor of"
                            + " hard-budgeted Emailclaw MemoryTools.");
        }

        if (skillGuardConfig != null
                && skillGuardConfig.lockGuard() != null
                && skillGuardConfig.agentId() != null) {
            AgentTool skillManageTool = agentToolkit.getTool(SkillManageTool.NAME);
            if (skillManageTool != null && !(skillManageTool instanceof GuardedSkillManageTool)) {
                agentToolkit.removeTool(SkillManageTool.NAME);
                agentToolkit.registerAgentTool(
                        new GuardedSkillManageTool(
                                skillManageTool,
                                skillGuardConfig.lockGuard(),
                                skillGuardConfig.agentId(),
                                skillGuardConfig.actorName(),
                                skillGuardConfig.auditLog()));
                LOGGER.log(
                        Level.INFO,
                        "Wrapped skill_manage with GuardedSkillManageTool for agent={0}",
                        skillGuardConfig.agentId());
            }
            AgentTool proposeSkillTool = agentToolkit.getTool(ProposeSkillTool.NAME);
            if (proposeSkillTool != null
                    && !(proposeSkillTool instanceof GuardedProposeSkillTool)) {
                agentToolkit.removeTool(ProposeSkillTool.NAME);
                agentToolkit.registerAgentTool(
                        new GuardedProposeSkillTool(
                                proposeSkillTool,
                                skillGuardConfig.lockGuard(),
                                skillGuardConfig.agentId(),
                                skillGuardConfig.actorName(),
                                skillGuardConfig.auditLog()));
                LOGGER.log(
                        Level.INFO,
                        "Wrapped propose_skill with GuardedProposeSkillTool for agent={0}",
                        skillGuardConfig.agentId());
            }
        }
    }

    /**
     * Overload for callers without original toolkit reference.
     *
     * @param agentToolkit active toolkit from the built agent
     * @param context tool runtime context
     */
    public void reconcileAgentToolkit(Toolkit agentToolkit, ToolRuntimeContext context) {
        reconcileAgentToolkit(agentToolkit, null, context);
    }

    /**
     * Registers configured and enabled MCP servers into the Toolkit with initialization safeguards.
     */
    private void registerMcpServers(Toolkit toolkit) {
        if (mcpService == null) {
            return;
        }
        List<McpClientInfo> clients = mcpService.list();
        if (clients == null || clients.isEmpty()) {
            return;
        }

        Map<String, McpServerConfig> stdioServers = new HashMap<>();

        for (McpClientInfo client : clients) {
            if (!client.enabled()) {
                continue;
            }

            String transport = client.transport();
            String rawCmd = client.command().trim();
            String url = !client.url().isBlank() ? client.url().trim() : rawCmd;

            boolean isRemote =
                    "http".equalsIgnoreCase(transport)
                            || "sse".equalsIgnoreCase(transport)
                            || url.startsWith("http://")
                            || url.startsWith("https://")
                            || "Remote".equalsIgnoreCase(client.sourceType());

            if (isRemote) {
                registerRemoteMcpClient(toolkit, client, url);
            } else {
                if (rawCmd.isBlank()) {
                    continue;
                }
                McpServerConfig cfg = new McpServerConfig();
                cfg.setTransport("stdio");
                cfg.setCommand(rawCmd);
                if (client.args() != null && !client.args().isEmpty()) {
                    cfg.setArgs(client.args());
                }
                if (client.envJson() != null && !client.envJson().isBlank()) {
                    try {
                        @SuppressWarnings("unchecked")
                        Map<String, String> env =
                                JsonUtils.getJsonCodec().fromJson(client.envJson(), Map.class);
                        cfg.setEnv(env);
                    } catch (Exception e) {
                        LOGGER.log(
                                Level.WARNING,
                                "Failed to parse envJson for MCP client: " + client.key(),
                                e);
                    }
                }
                if (client.toolWhitelistEnabled()
                        && client.allowedToolNames() != null
                        && !client.allowedToolNames().isEmpty()) {
                    cfg.setEnableTools(client.allowedToolNames());
                }
                cfg.setTimeout(Duration.ofSeconds(10));
                cfg.setInitializationTimeout(Duration.ofSeconds(8));
                stdioServers.put(client.key(), cfg);
            }
        }

        if (!stdioServers.isEmpty()) {
            LOGGER.log(Level.INFO, "Registering {0} stdio MCP server(s)...", stdioServers.size());
            McpServerRegistrar.register(
                    toolkit, stdioServers, result -> mcpService.recordRegistrationResult(result));
        }
    }

    private void registerRemoteMcpClient(Toolkit toolkit, McpClientInfo client, String url) {
        String transport = "sse".equalsIgnoreCase(client.transport()) ? "sse" : "http";
        LOGGER.log(
                Level.INFO,
                "Registering remote MCP server: key={0}, transport={1}, url={2}",
                new Object[] {client.key(), transport, url});

        McpClientWrapper wrapper = null;
        try {
            McpClientBuilder builder =
                    McpClientBuilder.create(client.key())
                            .protocolVersions("2024-11-05", "2025-03-26", "2025-06-18")
                            .timeout(Duration.ofSeconds(10))
                            .initializationTimeout(Duration.ofSeconds(8));

            if ("sse".equalsIgnoreCase(transport)) {
                builder.sseTransport(url);
            } else {
                builder.streamableHttpTransport(url);
            }

            String headersJson =
                    !client.headersJson().isBlank() ? client.headersJson() : client.envJson();
            if (headersJson != null && !headersJson.isBlank()) {
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, String> headers =
                            JsonUtils.getJsonCodec().fromJson(headersJson, Map.class);
                    if (headers != null) {
                        builder.headers(headers);
                    }
                } catch (Exception e) {
                    LOGGER.log(
                            Level.WARNING,
                            "Failed to parse headersJson for remote MCP client: " + client.key(),
                            e);
                }
            }

            wrapper = builder.buildSync();
            wrapper.initialize().block(Duration.ofSeconds(8));

            Toolkit.ToolRegistration reg = toolkit.registration().mcpClient(wrapper);
            if (client.toolWhitelistEnabled()
                    && client.allowedToolNames() != null
                    && !client.allowedToolNames().isEmpty()) {
                reg.enableTools(client.allowedToolNames());
            }
            reg.apply();

            mcpService.recordRegistrationResult(
                    McpServerRegistrationResult.success(client.key(), transport));
            LOGGER.log(Level.INFO, "Successfully registered remote MCP server: {0}", client.key());
        } catch (Throwable t) {
            LOGGER.log(
                    Level.WARNING,
                    "Failed to register remote MCP server: key="
                            + client.key()
                            + ", cause="
                            + t.getMessage(),
                    t);
            if (wrapper != null) {
                try {
                    wrapper.close();
                } catch (Exception ignored) {
                }
            }
            mcpService.recordRegistrationResult(
                    McpServerRegistrationResult.failed(client.key(), transport, t));
        }
    }
}
