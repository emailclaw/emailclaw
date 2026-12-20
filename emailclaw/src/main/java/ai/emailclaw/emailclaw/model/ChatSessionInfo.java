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
package ai.emailclaw.emailclaw.model;

import ai.emailclaw.emailclaw.service.ProjectService;

/**
 * Session metadata object.
 *
 * <p>Used to identify chat session and timestamp information.
 */
public class ChatSessionInfo implements TaskDefinition {
    public static final String KIND_CHAT = "CHAT";
    public static final String KIND_TASK = "TASK";

    private String id = "";
    private String name = "";
    private String projectId = ProjectService.PROJECT_ID_DEFAULT;
    private String agentId = "";
    private String userId = SessionDefaults.LOCAL_USER_ID;
    private String channel = SessionDefaults.DEFAULT_CHANNEL;
    private long createdAt = 0L;
    private long updatedAt = 0L;
    private boolean pinned = false;
    private String kind = KIND_CHAT;

    public enum TaskStatus {
        ACTIVE("Active"),
        RUNNING("Running"),
        PAUSED("Paused"),
        COMPLETED("Completed"),
        FAILED("Failed"),
        CANCELLED("Cancelled");

        private final String displayName;

        TaskStatus(String displayName) {
            this.displayName = displayName;
        }

        public String getDisplayName() {
            return displayName;
        }

        @Override
        public String toString() {
            return displayName;
        }

        public static TaskStatus fromString(String text) {
            if (text == null || text.isBlank()) {
                return ACTIVE;
            }
            String trimmed = text.trim();
            if ("CANCELED".equalsIgnoreCase(trimmed)) {
                return CANCELLED;
            }
            for (TaskStatus status : TaskStatus.values()) {
                if (status.name().equalsIgnoreCase(trimmed)
                        || status.displayName.equalsIgnoreCase(trimmed)) {
                    return status;
                }
            }
            return ACTIVE;
        }
    }

    private String description = "";
    private TaskStatus status = TaskStatus.ACTIVE;

    /** Per-session execution mode override; defaults to INHERIT (defer to Agent/Global). */
    private ModelExecutionMode modelMode = ModelExecutionMode.INHERIT;

    /** Per-session single-model provider override (when modelMode == SINGLE). */
    private String overrideProviderId = "";

    /** Per-session single-model ID override (when modelMode == SINGLE). */
    private String overrideModelId = "";

    /** Per-session Orchestrator planner provider override (when modelMode == ORCHESTRATOR). */
    private String overrideOrchestratorProviderId = "";

    /** Per-session Orchestrator planner model ID override (when modelMode == ORCHESTRATOR). */
    private String overrideOrchestratorModelId = "";

    /** Per-session Orchestrator executor provider override (when modelMode == ORCHESTRATOR). */
    private String overrideExecutorProviderId = "";

    /** Per-session Orchestrator executor model ID override (when modelMode == ORCHESTRATOR). */
    private String overrideExecutorModelId = "";

    /**
     * Get session unique identifier.
     *
     * @return session ID
     */
    public String getId() {
        return id;
    }

    /**
     * Set session unique identifier.
     *
     * @param id session ID
     */
    public void setId(String id) {
        this.id = id;
    }

    /**
     * Get affiliated project ID.
     *
     * @return affiliated project ID
     */
    public String getProjectId() {
        return projectId;
    }

    /**
     * Set affiliated project ID.
     *
     * @param projectId affiliated project ID
     */
    public void setProjectId(String projectId) {
        this.projectId =
                (projectId == null || projectId.isBlank())
                        ? ProjectService.PROJECT_ID_DEFAULT
                        : projectId;
    }

    /**
     * Get affiliated Agent ID.
     *
     * @return affiliated Agent ID
     */
    public String getAgentId() {
        return agentId;
    }

    /**
     * Set affiliated Agent ID.
     *
     * @param agentId affiliated Agent ID
     */
    public void setAgentId(String agentId) {
        this.agentId = agentId;
    }

    /**
     * Get session name.
     *
     * @return session name
     */
    public String getName() {
        return name;
    }

    /**
     * Set session name.
     *
     * @param name session name
     */
    public void setName(String name) {
        this.name = name;
    }

    /**
     * Get affiliated user ID.
     *
     * @return affiliated user ID
     */
    public String getUserId() {
        return userId;
    }

    /**
     * Set affiliated user ID.
     *
     * @param userId affiliated user ID
     */
    public void setUserId(String userId) {
        this.userId = userId;
    }

    /**
     * Get session channel.
     *
     * @return session channel
     */
    public String getChannel() {
        return channel;
    }

    /**
     * Set session channel.
     *
     * @param channel session channel
     */
    public void setChannel(String channel) {
        this.channel = channel;
    }

    /**
     * Get session creation time in UTC epoch milliseconds.
     *
     * @return session creation epoch milliseconds
     */
    public long getCreatedAt() {
        return createdAt;
    }

    /**
     * Set session creation time in UTC epoch milliseconds.
     *
     * @param createdAt session creation epoch milliseconds
     */
    public void setCreatedAt(long createdAt) {
        this.createdAt = createdAt;
    }

    /**
     * Get session update time in UTC epoch milliseconds.
     *
     * @return session update epoch milliseconds
     */
    public long getUpdatedAt() {
        return updatedAt;
    }

    /**
     * Set session update time in UTC epoch milliseconds.
     *
     * @param updatedAt session update epoch milliseconds
     */
    public void setUpdatedAt(long updatedAt) {
        this.updatedAt = updatedAt;
    }

    public boolean isPinned() {
        return pinned;
    }

    public void setPinned(boolean _pinned) {
        pinned = _pinned;
    }

    public String getKind() {
        return kind;
    }

    public void setKind(String kind) {
        this.kind = kind;
    }

    public String getDescription() {
        return description;
    }

    public void setDescription(String description) {
        this.description = description;
    }

    public TaskStatus getStatus() {
        return status;
    }

    public void setStatus(TaskStatus status) {
        this.status = status;
    }

    public ModelExecutionMode getModelMode() {
        return modelMode != null ? modelMode : ModelExecutionMode.INHERIT;
    }

    public void setModelMode(ModelExecutionMode modelMode) {
        this.modelMode = modelMode != null ? modelMode : ModelExecutionMode.INHERIT;
    }

    public String getOverrideProviderId() {
        return overrideProviderId != null ? overrideProviderId : "";
    }

    public void setOverrideProviderId(String overrideProviderId) {
        this.overrideProviderId = overrideProviderId == null ? "" : overrideProviderId.trim();
    }

    public String getOverrideModelId() {
        return overrideModelId != null ? overrideModelId : "";
    }

    public void setOverrideModelId(String overrideModelId) {
        this.overrideModelId = overrideModelId == null ? "" : overrideModelId.trim();
    }

    public String getOverrideOrchestratorProviderId() {
        return overrideOrchestratorProviderId != null ? overrideOrchestratorProviderId : "";
    }

    public void setOverrideOrchestratorProviderId(String overrideOrchestratorProviderId) {
        this.overrideOrchestratorProviderId =
                overrideOrchestratorProviderId == null ? "" : overrideOrchestratorProviderId.trim();
    }

    public String getOverrideOrchestratorModelId() {
        return overrideOrchestratorModelId != null ? overrideOrchestratorModelId : "";
    }

    public void setOverrideOrchestratorModelId(String overrideOrchestratorModelId) {
        this.overrideOrchestratorModelId =
                overrideOrchestratorModelId == null ? "" : overrideOrchestratorModelId.trim();
    }

    public String getOverrideExecutorProviderId() {
        return overrideExecutorProviderId != null ? overrideExecutorProviderId : "";
    }

    public void setOverrideExecutorProviderId(String overrideExecutorProviderId) {
        this.overrideExecutorProviderId =
                overrideExecutorProviderId == null ? "" : overrideExecutorProviderId.trim();
    }

    public String getOverrideExecutorModelId() {
        return overrideExecutorModelId != null ? overrideExecutorModelId : "";
    }

    public void setOverrideExecutorModelId(String overrideExecutorModelId) {
        this.overrideExecutorModelId =
                overrideExecutorModelId == null ? "" : overrideExecutorModelId.trim();
    }

    public void clearModelOverrides() {
        this.modelMode = ModelExecutionMode.INHERIT;
        this.overrideProviderId = "";
        this.overrideModelId = "";
        this.overrideOrchestratorProviderId = "";
        this.overrideOrchestratorModelId = "";
        this.overrideExecutorProviderId = "";
        this.overrideExecutorModelId = "";
    }

    // Implement TaskDefinition methods
    @Override
    public String id() {
        return getId();
    }

    @Override
    public String projectId() {
        return getProjectId();
    }

    @Override
    public String name() {
        return getName();
    }
}
