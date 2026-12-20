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

import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.service.memory.CuratedMemoryStore;
import ai.emailclaw.emailclaw.service.memory.DialecticUserModelingService;
import ai.emailclaw.emailclaw.service.memory.MemoryService;
import ai.emailclaw.emailclaw.service.orchestrator.ModelRoutingService;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.sqlite.Fts5SearchService;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import java.nio.file.Path;
import java.time.ZoneId;
import java.util.List;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tool runtime context.
 *
 * <p>Centrally carries the current Agent, repository and timezone information, available for built-in tools to read and write.
 *
 * <p>Added message bus service support for inter-agent communication and asynchronous tool execution tracking.
 */
public class ToolRuntimeContext {
    private static final Logger LOGGER = Logger.getLogger(ToolRuntimeContext.class.getName());
    public final AppContext repository;
    public final AgentService agentService;
    public final ProviderService providerService;
    public final ProjectService projectService;
    public ZoneId userZone = ZoneId.systemDefault();
    public AgentInfo currentAgent;

    /**
     * Task-scoped active project resolved by {@code AgentRuntimeDispatcher} before each
     * execution. When non-null it takes precedence over the global default project, so tools
     * operate inside the directory of the task currently being executed.
     */
    public volatile ProjectInfo activeProject;

    /**
     * Session-scoped active session ID resolved by {@code AgentRuntimeDispatcher} before each
     * execution. Used for parentSessionId propagation in multi-agent collaboration.
     */
    public volatile String activeSessionId;

    /** Message bus service, providing inter-agent communication and asynchronous tool execution tracking capability. */
    private MessageBusService messageBusService;

    /** Spawn registry service, manages child agent metadata to support cross-replica routing and session recovery. */
    private SpawnRegistryService spawnRegistryService;

    private MemoryService memoryService;

    private Fts5SearchService fts5SearchService;

    private DialecticUserModelingService dialecticUserModelingService;

    private final CuratedMemoryStore curatedMemoryStore;

    private final ModelRoutingService modelRoutingService;

    public ToolRuntimeContext(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            MessageBusService messageBusService,
            SpawnRegistryService spawnRegistryService,
            ProjectService projectService,
            MemoryService memoryService) {
        this(
                repository,
                agentService,
                providerService,
                messageBusService,
                spawnRegistryService,
                projectService,
                memoryService,
                null,
                null,
                null);
    }

    public ToolRuntimeContext(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            MessageBusService messageBusService,
            SpawnRegistryService spawnRegistryService,
            ProjectService projectService,
            MemoryService memoryService,
            Fts5SearchService fts5SearchService,
            DialecticUserModelingService dialecticUserModelingService) {
        this(
                repository,
                agentService,
                providerService,
                messageBusService,
                spawnRegistryService,
                projectService,
                memoryService,
                fts5SearchService,
                dialecticUserModelingService,
                null);
    }

    public ToolRuntimeContext(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            MessageBusService messageBusService,
            SpawnRegistryService spawnRegistryService,
            ProjectService projectService,
            MemoryService memoryService,
            Fts5SearchService fts5SearchService,
            DialecticUserModelingService dialecticUserModelingService,
            CuratedMemoryStore curatedMemoryStore) {
        this(
                repository,
                agentService,
                providerService,
                messageBusService,
                spawnRegistryService,
                projectService,
                memoryService,
                fts5SearchService,
                dialecticUserModelingService,
                curatedMemoryStore,
                null);
    }

    public ToolRuntimeContext(
            AppContext repository,
            AgentService agentService,
            ProviderService providerService,
            MessageBusService messageBusService,
            SpawnRegistryService spawnRegistryService,
            ProjectService projectService,
            MemoryService memoryService,
            Fts5SearchService fts5SearchService,
            DialecticUserModelingService dialecticUserModelingService,
            CuratedMemoryStore curatedMemoryStore,
            ModelRoutingService modelRoutingService) {
        this.repository = repository;
        this.agentService = agentService;
        this.providerService = providerService;
        this.messageBusService = messageBusService;
        this.spawnRegistryService = spawnRegistryService;
        this.projectService = projectService;
        this.memoryService = memoryService;
        this.fts5SearchService = fts5SearchService;
        this.dialecticUserModelingService = dialecticUserModelingService;
        this.curatedMemoryStore = curatedMemoryStore;
        this.modelRoutingService = modelRoutingService;
        this.currentAgent = agentService.currentDefault();
        LOGGER.log(
                Level.INFO,
                "ToolRuntimeContext initialization completed, current Agent: {0}",
                currentAgent.getId());
    }

    public ModelRoutingService getModelRoutingService() {
        return modelRoutingService;
    }

    /**
     * Get message bus service.
     *
     * @return message bus service instance
     */
    public MessageBusService getMessageBusService() {
        return messageBusService;
    }

    /**
     * Get spawn registry service.
     *
     * @return spawn registry service instance
     */
    public SpawnRegistryService getSpawnRegistryService() {
        return spawnRegistryService;
    }

    public String getActiveSessionId() {
        return activeSessionId;
    }

    public void setActiveSessionId(String activeSessionId) {
        this.activeSessionId = activeSessionId;
    }

    public MemoryService getMemoryService() {
        return memoryService;
    }

    public Fts5SearchService getFts5SearchService() {
        return fts5SearchService;
    }

    public DialecticUserModelingService getDialecticUserModelingService() {
        return dialecticUserModelingService;
    }

    public CuratedMemoryStore getCuratedMemoryStore() {
        return curatedMemoryStore;
    }

    public void refreshForAgent(AgentInfo agent) {
        if (agent == null) return;
        this.currentAgent = agent;
    }

    public Path currentWorkspace() {
        return repository.workspaceFor(currentAgent.getId());
    }

    public ProjectInfo currentProject() {
        if (activeProject != null) {
            return activeProject;
        }
        return projectService.currentDefault();
    }

    public boolean isWritable(Path path) {
        if (path == null) return false;
        Path normalized = path.toAbsolutePath().normalize();

        // 1. Workspace is always writable
        if (normalized.startsWith(currentWorkspace().toAbsolutePath().normalize())) {
            return true;
        }

        // 2. Application root (e.g. configDir, etc.) is writable for application managed state
        if (repository != null && repository.paths() != null && repository.paths().root != null) {
            if (normalized.startsWith(repository.paths().root.toAbsolutePath().normalize())) {
                return true;
            }
        }

        // 3. Project scope
        ProjectInfo project = currentProject();
        // Base directory is always writable
        if (project.getBaseDirectory() != null && !project.getBaseDirectory().isBlank()) {
            Path base =
                    Path.of(FileNameUtils.expandUserHome(project.getBaseDirectory()))
                            .toAbsolutePath()
                            .normalize();
            if (normalized.startsWith(base)) {
                return true;
            }
        }
        // Additional dirs are writable only if checked
        if (project.getAdditionalDirs() != null) {
            for (java.util.Map.Entry<String, Boolean> entry :
                    project.getAdditionalDirs().entrySet()) {
                if (entry.getKey() != null && !entry.getKey().isBlank()) {
                    Path additional =
                            Path.of(FileNameUtils.expandUserHome(entry.getKey()))
                                    .toAbsolutePath()
                                    .normalize();
                    if (normalized.startsWith(additional)) {
                        return Boolean.TRUE.equals(entry.getValue());
                    }
                }
            }
        }
        return false;
    }

    public List<AgentInfo> listAgents() {
        return agentService.list();
    }
}
