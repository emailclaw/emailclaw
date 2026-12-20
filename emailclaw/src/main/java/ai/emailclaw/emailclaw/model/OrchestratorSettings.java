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

/**
 * Global dual-model Orchestrator settings persisted under {@link GlobalConfig#getOrchestrator()}.
 *
 * <p>Pairs a larger, smarter Orchestrator model (plans, makes design decisions, and reviews) with a
 * faster, cheaper Executor model (searches, edits, builds, and tests).
 */
public class OrchestratorSettings {

    public static final int DEFAULT_MAX_CONSECUTIVE_EXECUTOR_FAILURES = 2;
    public static final int DEFAULT_MAX_PARALLEL_EXECUTORS = 3;
    public static final int DEFAULT_EXECUTOR_MAX_ITERATIONS = 40;
    public static final int DEFAULT_EXPLORER_MAX_ITERATIONS = 20;
    public static final int DEFAULT_EXECUTOR_SYNC_TIMEOUT_SECONDS = 180;

    /** Whether Orchestrator mode is enabled as the global default fallback when inheriting. */
    private boolean enabledByDefault = false;

    /** Top-tier planner / architect / reviewer model. */
    private ModelRef orchestratorModel = ModelRef.empty();

    /** Optional fallback for the Orchestrator model. */
    private ModelRef orchestratorFallbackModel = ModelRef.empty();

    /** Faster, cheaper worker model for searches, edits, builds, and tests. */
    private ModelRef executorModel = ModelRef.empty();

    /** Optional fallback for the Executor model. */
    private ModelRef executorFallbackModel = ModelRef.empty();

    /** Underlying orchestration engine strategy. */
    private OrchestratorEngineStrategy engineStrategy =
            OrchestratorEngineStrategy.SUBAGENT_DELEGATION;

    /** Delegation strictness policy. */
    private DelegationMode delegationMode = DelegationMode.STRICT;

    /** Consecutive executor tool/test failures before forced escalation back to Orchestrator. */
    private int maxConsecutiveExecutorFailures = DEFAULT_MAX_CONSECUTIVE_EXECUTOR_FAILURES;

    /** Maximum concurrent executor/explorer subagents per turn. */
    private int maxParallelExecutors = DEFAULT_MAX_PARALLEL_EXECUTORS;

    /** Maximum ReAct iterations per Executor subagent run. */
    private int executorMaxIterations = DEFAULT_EXECUTOR_MAX_ITERATIONS;

    /** Maximum ReAct iterations per Explorer read-only subagent run. */
    private int explorerMaxIterations = DEFAULT_EXPLORER_MAX_ITERATIONS;

    /** Sync wait timeout (seconds) for Executor subagent calls in non-interactive channels. */
    private int executorSyncTimeoutSeconds = DEFAULT_EXECUTOR_SYNC_TIMEOUT_SECONDS;

    /** Route compaction and auxiliary internal LLM tasks to the Executor model when available. */
    private boolean routeAuxiliaryTasksToExecutor = true;

    /** Require Orchestrator to review Executor outputs/diffs before final delivery. */
    private boolean requireOrchestratorReview = true;

    public OrchestratorSettings() {}

    /**
     * Creates a defensive copy suitable for passing as an immutable policy snapshot.
     *
     * @return copied {@link OrchestratorSettings}
     */
    public OrchestratorSettings copy() {
        OrchestratorSettings copy = new OrchestratorSettings();
        copy.setEnabledByDefault(this.enabledByDefault);
        copy.setOrchestratorModel(this.orchestratorModel);
        copy.setOrchestratorFallbackModel(this.orchestratorFallbackModel);
        copy.setExecutorModel(this.executorModel);
        copy.setExecutorFallbackModel(this.executorFallbackModel);
        copy.setEngineStrategy(this.engineStrategy);
        copy.setDelegationMode(this.delegationMode);
        copy.setMaxConsecutiveExecutorFailures(this.maxConsecutiveExecutorFailures);
        copy.setMaxParallelExecutors(this.maxParallelExecutors);
        copy.setExecutorMaxIterations(this.executorMaxIterations);
        copy.setExplorerMaxIterations(this.explorerMaxIterations);
        copy.setExecutorSyncTimeoutSeconds(this.executorSyncTimeoutSeconds);
        copy.setRouteAuxiliaryTasksToExecutor(this.routeAuxiliaryTasksToExecutor);
        copy.setRequireOrchestratorReview(this.requireOrchestratorReview);
        return copy;
    }

    public boolean isEnabledByDefault() {
        return enabledByDefault;
    }

    public void setEnabledByDefault(boolean enabledByDefault) {
        this.enabledByDefault = enabledByDefault;
    }

    public ModelRef getOrchestratorModel() {
        return orchestratorModel != null ? orchestratorModel : ModelRef.empty();
    }

    public void setOrchestratorModel(ModelRef orchestratorModel) {
        this.orchestratorModel = orchestratorModel != null ? orchestratorModel : ModelRef.empty();
    }

    public ModelRef getOrchestratorFallbackModel() {
        return orchestratorFallbackModel != null ? orchestratorFallbackModel : ModelRef.empty();
    }

    public void setOrchestratorFallbackModel(ModelRef orchestratorFallbackModel) {
        this.orchestratorFallbackModel =
                orchestratorFallbackModel != null ? orchestratorFallbackModel : ModelRef.empty();
    }

    public ModelRef getExecutorModel() {
        return executorModel != null ? executorModel : ModelRef.empty();
    }

    public void setExecutorModel(ModelRef executorModel) {
        this.executorModel = executorModel != null ? executorModel : ModelRef.empty();
    }

    public ModelRef getExecutorFallbackModel() {
        return executorFallbackModel != null ? executorFallbackModel : ModelRef.empty();
    }

    public void setExecutorFallbackModel(ModelRef executorFallbackModel) {
        this.executorFallbackModel =
                executorFallbackModel != null ? executorFallbackModel : ModelRef.empty();
    }

    public OrchestratorEngineStrategy getEngineStrategy() {
        return engineStrategy != null
                ? engineStrategy
                : OrchestratorEngineStrategy.SUBAGENT_DELEGATION;
    }

    public void setEngineStrategy(OrchestratorEngineStrategy engineStrategy) {
        this.engineStrategy =
                engineStrategy != null
                        ? engineStrategy
                        : OrchestratorEngineStrategy.SUBAGENT_DELEGATION;
    }

    public DelegationMode getDelegationMode() {
        return delegationMode != null ? delegationMode : DelegationMode.STRICT;
    }

    public void setDelegationMode(DelegationMode delegationMode) {
        this.delegationMode = delegationMode != null ? delegationMode : DelegationMode.STRICT;
    }

    public int getMaxConsecutiveExecutorFailures() {
        return maxConsecutiveExecutorFailures;
    }

    public void setMaxConsecutiveExecutorFailures(int maxConsecutiveExecutorFailures) {
        this.maxConsecutiveExecutorFailures =
                Math.max(1, Math.min(10, maxConsecutiveExecutorFailures));
    }

    public int getMaxParallelExecutors() {
        return maxParallelExecutors;
    }

    public void setMaxParallelExecutors(int maxParallelExecutors) {
        this.maxParallelExecutors = Math.max(1, Math.min(10, maxParallelExecutors));
    }

    public int getExecutorMaxIterations() {
        return executorMaxIterations;
    }

    public void setExecutorMaxIterations(int executorMaxIterations) {
        this.executorMaxIterations = Math.max(5, Math.min(200, executorMaxIterations));
    }

    public int getExplorerMaxIterations() {
        return explorerMaxIterations;
    }

    public void setExplorerMaxIterations(int explorerMaxIterations) {
        this.explorerMaxIterations = Math.max(5, Math.min(100, explorerMaxIterations));
    }

    public int getExecutorSyncTimeoutSeconds() {
        return executorSyncTimeoutSeconds;
    }

    public void setExecutorSyncTimeoutSeconds(int executorSyncTimeoutSeconds) {
        this.executorSyncTimeoutSeconds = Math.max(30, Math.min(1800, executorSyncTimeoutSeconds));
    }

    public boolean isRouteAuxiliaryTasksToExecutor() {
        return routeAuxiliaryTasksToExecutor;
    }

    public void setRouteAuxiliaryTasksToExecutor(boolean routeAuxiliaryTasksToExecutor) {
        this.routeAuxiliaryTasksToExecutor = routeAuxiliaryTasksToExecutor;
    }

    public boolean isRequireOrchestratorReview() {
        return requireOrchestratorReview;
    }

    public void setRequireOrchestratorReview(boolean requireOrchestratorReview) {
        this.requireOrchestratorReview = requireOrchestratorReview;
    }
}
