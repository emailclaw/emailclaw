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
package ai.emailclaw.emailclaw.service.orchestrator;

import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ChatSessionInfo;
import ai.emailclaw.emailclaw.model.GlobalConfig;
import ai.emailclaw.emailclaw.model.ModelExecutionMode;
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.ModelRef;
import ai.emailclaw.emailclaw.model.OrchestratorEngineStrategy;
import ai.emailclaw.emailclaw.model.OrchestratorSettings;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.ProviderStatus;
import ai.emailclaw.emailclaw.service.ProviderService;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolutionSource;
import ai.emailclaw.emailclaw.service.orchestrator.ResolvedExecutionPlan.ResolvedModelSpec;
import ai.emailclaw.emailclaw.storage.AppContext;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Pure DI model routing service implementing the four-tier configuration precedence hierarchy for
 * single-model vs dual-model Orchestrator execution:
 *
 * <ol>
 *   <li><b>P1 (Highest)</b>: Per-invocation {@link ExecutionModelOverride} (CLI flags / route)
 *   <li><b>P2</b>: Per-conversation {@link ChatSessionInfo} overrides (persisted in SQLite)
 *   <li><b>P3</b>: Per-agent {@link AgentInfo} binding (persisted in {@code agents.json})
 *   <li><b>P4 (Fallback)</b>: Global {@link OrchestratorSettings} ({@code global-config.json})
 * </ol>
 */
public class ModelRoutingService {

    private static final Logger LOGGER = Logger.getLogger(ModelRoutingService.class.getName());

    private static final List<String> FAST_MODEL_KEYWORDS =
            List.of("flash", "mini", "highspeed", "lightning", "haiku", "turbo", "lite", "nano");

    private final AppContext repository;
    private final ProviderService providerService;

    public ModelRoutingService(AppContext repository, ProviderService providerService) {
        this.repository = Objects.requireNonNull(repository, "repository must not be null");
        this.providerService =
                Objects.requireNonNull(providerService, "providerService must not be null");
    }

    /** Returns a defensive copy of the current global {@link OrchestratorSettings}. */
    public OrchestratorSettings getGlobalSettings() {
        GlobalConfig gc = repository.configManager().getGlobalConfig();
        return gc != null ? gc.getOrchestrator().copy() : new OrchestratorSettings();
    }

    /** Persists updated global {@link OrchestratorSettings} into {@code global-config.json}. */
    public void saveGlobalSettings(OrchestratorSettings settings) {
        GlobalConfig gc = repository.configManager().getGlobalConfig();
        if (gc == null) {
            gc = new GlobalConfig();
        }
        gc.setOrchestrator(settings != null ? settings.copy() : new OrchestratorSettings());
        repository.configManager().saveGlobalConfig(gc);
        LOGGER.log(
                Level.INFO,
                "Saved global OrchestratorSettings: enabledByDefault={0}, orchestrator={1},"
                        + " executor={2}, delegation={3}",
                new Object[] {
                    gc.getOrchestrator().isEnabledByDefault(),
                    gc.getOrchestrator().getOrchestratorModel().displayLabel(),
                    gc.getOrchestrator().getExecutorModel().displayLabel(),
                    gc.getOrchestrator().getDelegationMode()
                });
    }

    /** Convenience overload with no explicit caller model or per-call override. */
    public ResolvedExecutionPlan resolve(AgentInfo agent, ChatSessionInfo session) {
        return resolve(agent, session, null, null, ExecutionModelOverride.none());
    }

    /** Convenience overload with per-call override. */
    public ResolvedExecutionPlan resolve(
            AgentInfo agent, ChatSessionInfo session, ExecutionModelOverride callOverride) {
        return resolve(agent, session, null, null, callOverride);
    }

    /**
     * Resolves the concrete {@link ResolvedExecutionPlan} for a turn across all 4 precedence
     * levels, validating provider readiness and performing graceful degradation when needed.
     *
     * @param agent target agent (may be null)
     * @param session target chat session (may be null)
     * @param explicitProvider optional caller-supplied provider (honored in SINGLE mode when no
     *     higher-precedence override exists)
     * @param explicitModelId optional caller-supplied model ID
     * @param callOverride optional P1 per-call override (CLI / Cron / route)
     * @return immutable {@link ResolvedExecutionPlan}
     */
    public ResolvedExecutionPlan resolve(
            AgentInfo agent,
            ChatSessionInfo session,
            ProviderInfo explicitProvider,
            String explicitModelId,
            ExecutionModelOverride callOverride) {
        ExecutionModelOverride override =
                callOverride != null ? callOverride : ExecutionModelOverride.none();
        OrchestratorSettings global = getGlobalSettings();

        ModeDecision decision = decideEffectiveMode(agent, session, override, global);
        if (decision.mode() == ModelExecutionMode.ORCHESTRATOR) {
            return resolveOrchestratorPlan(
                    agent, session, explicitProvider, explicitModelId, override, global, decision);
        }
        return resolveSinglePlan(
                agent, session, explicitProvider, explicitModelId, override, global, decision);
    }

    /**
     * Resolves an explicit {@link ModelRef} or {@code providerId/modelId} / alias string for
     * AgentScope subagent {@code modelResolver} callbacks.
     *
     * <p>Supports special aliases {@code "executor"} and {@code "orchestrator"} in addition to
     * {@code providerId/modelId}, {@code providerId:modelId}, or bare {@code modelId}.
     */
    public Optional<ResolvedModelSpec> resolveModelReference(
            String rawSpec, ResolvedExecutionPlan activePlan) {
        if (rawSpec == null || rawSpec.isBlank()) {
            return Optional.empty();
        }
        String trimmed = rawSpec.trim();
        if ("executor".equalsIgnoreCase(trimmed)
                && activePlan != null
                && activePlan.executorSpec() != null) {
            return Optional.of(activePlan.executorSpec());
        }
        if ("orchestrator".equalsIgnoreCase(trimmed)
                && activePlan != null
                && activePlan.primarySpec() != null) {
            return Optional.of(activePlan.primarySpec());
        }

        ModelRef ref = parseModelRefString(trimmed);
        if (ref.isConfigured()) {
            return resolveConcreteModel(ref, false);
        }

        // Bare modelId lookup across ready providers first, then all providers
        String bareModelId = trimmed;
        for (ProviderInfo p : providerService.listProviders()) {
            if (isProviderUsable(p)) {
                Optional<ModelInfo> matched = findModel(p, bareModelId);
                if (matched.isPresent()) {
                    return Optional.of(
                            new ResolvedModelSpec(p, matched.get(), matched.get().getId(), ""));
                }
            }
        }
        for (ProviderInfo p : providerService.listProviders()) {
            Optional<ModelInfo> matched = findModel(p, bareModelId);
            if (matched.isPresent()) {
                return Optional.of(
                        new ResolvedModelSpec(p, matched.get(), matched.get().getId(), ""));
            }
        }
        return Optional.empty();
    }

    /**
     * Resolves the preferred low-cost model for auxiliary background tasks (Compaction, Session
     * Title, Memory/Skill Curator, Experience Reflection) when {@code
     * routeAuxiliaryTasksToExecutor} is enabled.
     */
    public Optional<ResolvedModelSpec> resolveAuxiliaryModel(AgentInfo agent) {
        OrchestratorSettings global = getGlobalSettings();
        if (!global.isRouteAuxiliaryTasksToExecutor()) {
            return Optional.empty();
        }
        if (agent != null && agent.getExecutorModelOverride().isConfigured()) {
            Optional<ResolvedModelSpec> agentExec =
                    resolveConcreteModel(agent.getExecutorModelOverride(), true);
            if (agentExec.isPresent()) {
                return agentExec;
            }
        }
        if (global.getExecutorModel().isConfigured()) {
            Optional<ResolvedModelSpec> globalExec =
                    resolveConcreteModel(global.getExecutorModel(), true);
            if (globalExec.isPresent()) {
                return globalExec;
            }
        }
        if (global.getExecutorFallbackModel().isConfigured()) {
            return resolveConcreteModel(global.getExecutorFallbackModel(), true);
        }
        return Optional.empty();
    }

    /**
     * Suggests a fast, cost-efficient Executor model given a preferred provider and selected
     * Orchestrator model ID.
     */
    public Optional<ModelRef> suggestFastExecutorModel(
            ProviderInfo preferredProvider, String orchestratorModelId) {
        if (preferredProvider != null && isProviderUsable(preferredProvider)) {
            Optional<ModelRef> sameProvider =
                    pickFastModelFromProvider(preferredProvider, orchestratorModelId);
            if (sameProvider.isPresent()) {
                return sameProvider;
            }
        }
        for (ProviderInfo p : providerService.listProviders()) {
            if (!isProviderUsable(p)) {
                continue;
            }
            Optional<ModelRef> candidate = pickFastModelFromProvider(p, orchestratorModelId);
            if (candidate.isPresent()) {
                return candidate;
            }
        }
        return Optional.empty();
    }

    /**
     * Parses {@code provider/model}, {@code provider:model}, or bare {@code model} into a {@link
     * ModelRef}.
     */
    public static ModelRef parseModelRefString(String raw) {
        if (raw == null || raw.isBlank()) {
            return ModelRef.empty();
        }
        String trimmed = raw.trim();
        int slash = trimmed.indexOf('/');
        if (slash > 0 && slash < trimmed.length() - 1) {
            return ModelRef.of(trimmed.substring(0, slash), trimmed.substring(slash + 1));
        }
        int colon = trimmed.indexOf(':');
        if (colon > 0 && colon < trimmed.length() - 1) {
            return ModelRef.of(trimmed.substring(0, colon), trimmed.substring(colon + 1));
        }
        return ModelRef.empty();
    }

    // -------------------------------------------------------------------------
    // Internal resolution helpers
    // -------------------------------------------------------------------------

    private record ModeDecision(ModelExecutionMode mode, ResolutionSource source) {}

    private ModeDecision decideEffectiveMode(
            AgentInfo agent,
            ChatSessionInfo session,
            ExecutionModelOverride override,
            OrchestratorSettings global) {
        // P1: Per-call override
        if (override.mode() != ModelExecutionMode.INHERIT) {
            return new ModeDecision(override.mode(), ResolutionSource.CALL_OVERRIDE);
        }
        if (override.orchestratorModel().isConfigured()
                || override.executorModel().isConfigured()) {
            return new ModeDecision(
                    ModelExecutionMode.ORCHESTRATOR, ResolutionSource.CALL_OVERRIDE);
        }
        if (override.singleModel().isConfigured()) {
            return new ModeDecision(ModelExecutionMode.SINGLE, ResolutionSource.CALL_OVERRIDE);
        }

        // P2: Per-session override
        if (session != null && session.getModelMode() != ModelExecutionMode.INHERIT) {
            return new ModeDecision(session.getModelMode(), ResolutionSource.SESSION_OVERRIDE);
        }

        // P3: Per-agent binding
        if (agent != null && agent.getModelMode() != ModelExecutionMode.INHERIT) {
            return new ModeDecision(agent.getModelMode(), ResolutionSource.AGENT_BINDING);
        }

        // P4: Global default
        if (global.isEnabledByDefault()) {
            return new ModeDecision(
                    ModelExecutionMode.ORCHESTRATOR, ResolutionSource.GLOBAL_DEFAULT);
        }
        return new ModeDecision(ModelExecutionMode.SINGLE, ResolutionSource.AGENT_BINDING);
    }

    private ResolvedExecutionPlan resolveOrchestratorPlan(
            AgentInfo agent,
            ChatSessionInfo session,
            ProviderInfo explicitProvider,
            String explicitModelId,
            ExecutionModelOverride override,
            OrchestratorSettings global,
            ModeDecision decision) {
        StringBuilder hints = new StringBuilder();

        // 1. Resolve Orchestrator (Planner) model: P1 > P2 > P3 > P4 > fallback > agent primary
        ResolvedModelSpec orchSpec =
                firstResolved(
                        List.of(
                                override.orchestratorModel(),
                                sessionOrchestratorRef(session),
                                agent != null
                                        ? agent.getOrchestratorModelOverride()
                                        : ModelRef.empty(),
                                global.getOrchestratorModel(),
                                global.getOrchestratorFallbackModel()),
                        true);
        if (orchSpec == null) {
            // Fall back to explicit or agent primary model
            orchSpec = resolveFallbackSingleModel(agent, explicitProvider, explicitModelId);
        }

        // 2. Resolve Orchestrator fallback model
        ResolvedModelSpec orchFallback =
                firstResolved(
                        List.of(global.getOrchestratorFallbackModel(), agentFallbackRef(agent)),
                        false);
        if (orchFallback != null && orchSpec != null && isSameModel(orchFallback, orchSpec)) {
            orchFallback = null;
        }

        // 3. Resolve Executor model: P1 > P2 > P3 > P4 > executor fallback
        ModelRef primaryExecutorCandidate =
                firstConfiguredRef(
                        override.executorModel(),
                        sessionExecutorRef(session),
                        agent != null ? agent.getExecutorModelOverride() : ModelRef.empty(),
                        global.getExecutorModel());
        ResolvedModelSpec execSpec =
                resolveConcreteModel(primaryExecutorCandidate, true).orElse(null);

        if (execSpec == null && global.getExecutorFallbackModel().isConfigured()) {
            execSpec = resolveConcreteModel(global.getExecutorFallbackModel(), true).orElse(null);
            if (execSpec != null && primaryExecutorCandidate.isConfigured()) {
                appendHint(
                        hints,
                        "Executor model ["
                                + primaryExecutorCandidate.displayLabel()
                                + "] unavailable; using fallback executor ["
                                + execSpec.providerId()
                                + "/"
                                + execSpec.modelId()
                                + "].");
            }
        }

        // Graceful degradation: if Executor is unavailable, downgrade cleanly to SINGLE
        if (execSpec == null) {
            String missingLabel =
                    primaryExecutorCandidate.isConfigured()
                            ? primaryExecutorCandidate.displayLabel()
                            : "not configured";
            appendHint(
                    hints,
                    "Orchestrator Executor model ("
                            + missingLabel
                            + ") is unavailable or its provider is not authorized; running this"
                            + " turn in single-model mode with ["
                            + (orchSpec != null ? orchSpec.modelId() : "default")
                            + "].");
            LOGGER.log(
                    Level.WARNING,
                    "Degrading Orchestrator mode to SINGLE for agent={0}, session={1}: {2}",
                    new Object[] {
                        agent != null ? agent.getId() : "null",
                        session != null ? session.getId() : "null",
                        hints.toString()
                    });
            return new ResolvedExecutionPlan(
                    ModelExecutionMode.SINGLE,
                    global.getEngineStrategy(),
                    global.getDelegationMode(),
                    orchSpec,
                    orchFallback,
                    null,
                    null,
                    global,
                    decision.source(),
                    hints.toString());
        }

        // 4. Resolve Executor fallback model
        ResolvedModelSpec execFallback =
                resolveConcreteModel(global.getExecutorFallbackModel(), false).orElse(null);
        if (execFallback != null && isSameModel(execFallback, execSpec)) {
            execFallback = null;
        }

        OrchestratorEngineStrategy effectiveEngine = global.getEngineStrategy();
        if (effectiveEngine == OrchestratorEngineStrategy.IN_SESSION_PHASE_SWITCH
                && orchSpec != null
                && !isSameProtocolFamily(orchSpec.provider(), execSpec.provider())) {
            effectiveEngine = OrchestratorEngineStrategy.SUBAGENT_DELEGATION;
            appendHint(
                    hints,
                    "IN_SESSION_PHASE_SWITCH requires same-protocol-family Orchestrator and"
                            + " Executor models ("
                            + orchSpec.providerId()
                            + " vs "
                            + execSpec.providerId()
                            + "); automatically fell back to SUBAGENT_DELEGATION.");
            LOGGER.log(
                    Level.INFO,
                    "Downgraded IN_SESSION_PHASE_SWITCH to SUBAGENT_DELEGATION due to cross-family"
                            + " providers: orchestrator={0}, executor={1}",
                    new Object[] {orchSpec.providerId(), execSpec.providerId()});
        }

        if (orchSpec != null && isSameModel(orchSpec, execSpec)) {
            LOGGER.log(
                    Level.INFO,
                    "Orchestrator and Executor resolve to the same model ({0}/{1}); context"
                            + " isolation remains active, consider picking a faster Executor"
                            + " model for lower token cost.",
                    new Object[] {orchSpec.providerId(), orchSpec.modelId()});
        }

        return new ResolvedExecutionPlan(
                ModelExecutionMode.ORCHESTRATOR,
                effectiveEngine,
                global.getDelegationMode(),
                orchSpec,
                orchFallback,
                execSpec,
                execFallback,
                global,
                decision.source(),
                hints.toString());
    }

    private ResolvedExecutionPlan resolveSinglePlan(
            AgentInfo agent,
            ChatSessionInfo session,
            ProviderInfo explicitProvider,
            String explicitModelId,
            ExecutionModelOverride override,
            OrchestratorSettings global,
            ModeDecision decision) {
        ResolvedModelSpec primary = null;
        if (override.singleModel().isConfigured()) {
            primary = resolveConcreteModel(override.singleModel(), false).orElse(null);
        }
        if (primary == null
                && session != null
                && session.getModelMode() == ModelExecutionMode.SINGLE) {
            ModelRef sessionRef =
                    ModelRef.of(session.getOverrideProviderId(), session.getOverrideModelId());
            if (sessionRef.isConfigured()) {
                primary = resolveConcreteModel(sessionRef, false).orElse(null);
            }
        }
        if (primary == null) {
            primary = resolveFallbackSingleModel(agent, explicitProvider, explicitModelId);
        }

        ResolvedModelSpec fallback =
                resolveConcreteModel(agentFallbackRef(agent), false).orElse(null);
        if (fallback != null && primary != null && isSameModel(fallback, primary)) {
            fallback = null;
        }

        return new ResolvedExecutionPlan(
                ModelExecutionMode.SINGLE,
                global.getEngineStrategy(),
                global.getDelegationMode(),
                primary,
                fallback,
                null,
                null,
                global,
                decision.source(),
                "");
    }

    private ResolvedModelSpec resolveFallbackSingleModel(
            AgentInfo agent, ProviderInfo explicitProvider, String explicitModelId) {
        if (explicitProvider != null && explicitModelId != null && !explicitModelId.isBlank()) {
            ModelInfo info = findModel(explicitProvider, explicitModelId).orElse(null);
            return new ResolvedModelSpec(explicitProvider, info, explicitModelId.trim(), "");
        }
        if (agent != null && agent.getProviderId() != null && !agent.getProviderId().isBlank()) {
            ProviderInfo provider = providerService.getById(agent.getProviderId()).orElse(null);
            if (provider != null) {
                String modelId =
                        agent.getModelId() != null && !agent.getModelId().isBlank()
                                ? agent.getModelId()
                                : provider.allModels().stream()
                                        .findFirst()
                                        .map(ModelInfo::getId)
                                        .orElse("");
                if (!modelId.isBlank()) {
                    ModelInfo info = findModel(provider, modelId).orElse(null);
                    return new ResolvedModelSpec(provider, info, modelId, "");
                }
            }
        }
        ModelInfo defaultModel = providerService.getDefaultModel();
        if (defaultModel != null) {
            ProviderInfo defaultProvider =
                    providerService.getById(defaultModel.getProviderId()).orElse(null);
            if (defaultProvider == null) {
                defaultProvider =
                        providerService.listProviders().stream()
                                .filter(p -> findModel(p, defaultModel.getId()).isPresent())
                                .findFirst()
                                .orElse(null);
            }
            if (defaultProvider != null) {
                return new ResolvedModelSpec(
                        defaultProvider, defaultModel, defaultModel.getId(), "");
            }
        }
        return null;
    }

    private ResolvedModelSpec firstResolved(List<ModelRef> candidates, boolean requireReady) {
        for (ModelRef ref : candidates) {
            Optional<ResolvedModelSpec> resolved = resolveConcreteModel(ref, requireReady);
            if (resolved.isPresent()) {
                return resolved.get();
            }
        }
        return null;
    }

    private Optional<ResolvedModelSpec> resolveConcreteModel(ModelRef ref, boolean requireReady) {
        if (ref == null || !ref.isConfigured()) {
            return Optional.empty();
        }
        Optional<ProviderInfo> providerOpt =
                providerService.listProviders().stream()
                        .filter(p -> p.getId().equalsIgnoreCase(ref.providerId()))
                        .findFirst();
        if (providerOpt.isEmpty()) {
            return Optional.empty();
        }
        ProviderInfo provider = providerOpt.get();
        if (requireReady && !isProviderUsable(provider)) {
            return Optional.empty();
        }
        Optional<ModelInfo> modelOpt = findModel(provider, ref.modelId());
        String resolvedModelId = modelOpt.map(ModelInfo::getId).orElse(ref.modelId());
        return Optional.of(
                new ResolvedModelSpec(
                        provider, modelOpt.orElse(null), resolvedModelId, ref.reasoningEffort()));
    }

    private boolean isProviderUsable(ProviderInfo provider) {
        if (provider == null) {
            return false;
        }
        ProviderStatus status = providerService.status(provider);
        return status == ProviderStatus.READY_WITH_MODELS
                || providerService.isEligibleForDefaultLlm(provider);
    }

    private Optional<ModelInfo> findModel(ProviderInfo provider, String modelId) {
        if (provider == null || modelId == null || modelId.isBlank()) {
            return Optional.empty();
        }
        return provider.allModels().stream()
                .filter(m -> modelId.equalsIgnoreCase(m.getId()))
                .findFirst();
    }

    private Optional<ModelRef> pickFastModelFromProvider(
            ProviderInfo provider, String orchestratorModelId) {
        List<ModelInfo> models = provider.allModels();
        if (models.isEmpty()) {
            return Optional.empty();
        }
        for (String keyword : FAST_MODEL_KEYWORDS) {
            // Prefer full flash variants over flash-lite for more reliable code editing/testing
            for (ModelInfo m : models) {
                String idLower = m.getId().toLowerCase(Locale.ROOT);
                if (idLower.contains(keyword)
                        && (!"flash".equals(keyword) || !idLower.contains("lite"))
                        && (orchestratorModelId == null
                                || !m.getId().equalsIgnoreCase(orchestratorModelId))) {
                    return Optional.of(ModelRef.of(provider.getId(), m.getId()));
                }
            }
        }
        return Optional.empty();
    }

    private static ModelRef sessionOrchestratorRef(ChatSessionInfo session) {
        if (session == null) {
            return ModelRef.empty();
        }
        return ModelRef.of(
                session.getOverrideOrchestratorProviderId(),
                session.getOverrideOrchestratorModelId());
    }

    private static ModelRef sessionExecutorRef(ChatSessionInfo session) {
        if (session == null) {
            return ModelRef.empty();
        }
        return ModelRef.of(
                session.getOverrideExecutorProviderId(), session.getOverrideExecutorModelId());
    }

    private static ModelRef agentFallbackRef(AgentInfo agent) {
        if (agent == null) {
            return ModelRef.empty();
        }
        return ModelRef.of(agent.getFallbackProviderId(), agent.getFallbackModelId());
    }

    private static ModelRef firstConfiguredRef(ModelRef... refs) {
        for (ModelRef ref : refs) {
            if (ref != null && ref.isConfigured()) {
                return ref;
            }
        }
        return ModelRef.empty();
    }

    /**
     * Checks whether two providers belong to the same model/API protocol family, which is required
     * for {@link OrchestratorEngineStrategy#IN_SESSION_PHASE_SWITCH} to safely switch models within
     * a single conversation stream.
     */
    public static boolean isSameProtocolFamily(ProviderInfo left, ProviderInfo right) {
        if (left == null || right == null) {
            return false;
        }
        String famA = resolveProtocolFamily(left);
        String famB = resolveProtocolFamily(right);
        return !famA.isBlank() && famA.equals(famB);
    }

    /** Resolves a canonical protocol family identifier for a {@link ProviderInfo}. */
    public static String resolveProtocolFamily(ProviderInfo provider) {
        if (provider == null || provider.getId() == null) {
            return "";
        }
        String id = provider.getId().trim().toLowerCase(Locale.ROOT);
        if (id.isEmpty()) {
            return "";
        }
        return switch (id) {
            case "gemini", "google", "google-gemini" -> "gemini";
            case "openai", "azure-openai" -> "openai";
            case "anthropic", "claude" -> "anthropic";
            case "dashscope", "aliyun", "aliyun-bailian", "qwen", "bailian" -> "dashscope";
            case "deepseek" -> "deepseek";
            case "zhipu", "glm", "bigmodel" -> "zhipu";
            case "moonshot", "kimi" -> "moonshot";
            case "volcengine", "volcengine-cn", "ark", "doubao" -> "volcengine";
            case "minimax" -> "minimax";
            case "openrouter" -> "openrouter";
            default -> id;
        };
    }

    private static boolean isSameModel(ResolvedModelSpec a, ResolvedModelSpec b) {
        return a.providerId().equalsIgnoreCase(b.providerId())
                && a.modelId().equalsIgnoreCase(b.modelId());
    }

    private static void appendHint(StringBuilder sb, String message) {
        if (sb.length() > 0) {
            sb.append(' ');
        }
        sb.append(message);
    }
}
