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

import ai.emailclaw.emailclaw.model.DelegationMode;
import ai.emailclaw.emailclaw.model.ModelExecutionMode;
import ai.emailclaw.emailclaw.model.ModelInfo;
import ai.emailclaw.emailclaw.model.OrchestratorEngineStrategy;
import ai.emailclaw.emailclaw.model.OrchestratorSettings;
import ai.emailclaw.emailclaw.model.ProviderInfo;

/**
 * Immutable resolved execution plan produced by {@link ModelRoutingService} for a single turn.
 *
 * @param effectiveMode Resolved concrete execution mode ({@link ModelExecutionMode#SINGLE} or
 *     {@link ModelExecutionMode#ORCHESTRATOR}; never {@code INHERIT})
 * @param engineStrategy Active runtime orchestration engine strategy
 * @param delegationMode Orchestrator delegation strictness
 * @param primarySpec Primary model specification (Single model or Orchestrator planner model)
 * @param primaryFallbackSpec Optional fallback model for the primary/Orchestrator model
 * @param executorSpec Executor worker model specification (non-null iff Orchestrator mode active)
 * @param executorFallbackSpec Optional fallback model for the Executor model
 * @param policySnapshot Defensive copy of the effective {@link OrchestratorSettings}
 * @param resolutionSource Highest precedence layer that determined the mode/models
 * @param degradationHint Optional user-facing hint when graceful degradation occurred
 */
public record ResolvedExecutionPlan(
        ModelExecutionMode effectiveMode,
        OrchestratorEngineStrategy engineStrategy,
        DelegationMode delegationMode,
        ResolvedModelSpec primarySpec,
        ResolvedModelSpec primaryFallbackSpec,
        ResolvedModelSpec executorSpec,
        ResolvedModelSpec executorFallbackSpec,
        OrchestratorSettings policySnapshot,
        ResolutionSource resolutionSource,
        String degradationHint) {

    /** Precedence tier that selected the active execution mode. */
    public enum ResolutionSource {
        CALL_OVERRIDE,
        SESSION_OVERRIDE,
        AGENT_BINDING,
        GLOBAL_DEFAULT
    }

    /** Concrete resolved provider + model + optional reasoning effort. */
    public record ResolvedModelSpec(
            ProviderInfo provider, ModelInfo modelInfo, String modelId, String reasoningEffort) {

        public ResolvedModelSpec {
            modelId = modelId == null ? "" : modelId.trim();
            reasoningEffort = reasoningEffort == null ? "" : reasoningEffort.trim();
        }

        public String providerId() {
            return provider != null && provider.getId() != null ? provider.getId() : "";
        }

        public String displayName() {
            if (modelInfo != null
                    && modelInfo.getName() != null
                    && !modelInfo.getName().isBlank()) {
                return modelInfo.getName();
            }
            return modelId;
        }
    }

    public ResolvedExecutionPlan {
        effectiveMode =
                effectiveMode == ModelExecutionMode.ORCHESTRATOR
                        ? ModelExecutionMode.ORCHESTRATOR
                        : ModelExecutionMode.SINGLE;
        engineStrategy =
                engineStrategy != null
                        ? engineStrategy
                        : OrchestratorEngineStrategy.SUBAGENT_DELEGATION;
        delegationMode = delegationMode != null ? delegationMode : DelegationMode.STRICT;
        policySnapshot =
                policySnapshot != null ? policySnapshot.copy() : new OrchestratorSettings();
        resolutionSource =
                resolutionSource != null ? resolutionSource : ResolutionSource.AGENT_BINDING;
        degradationHint = degradationHint == null ? "" : degradationHint;
    }

    public boolean isOrchestratorActive() {
        return effectiveMode == ModelExecutionMode.ORCHESTRATOR
                && primarySpec != null
                && executorSpec != null;
    }

    public boolean hasDegradationHint() {
        return !degradationHint.isBlank();
    }

    /** Convenience factory for legacy single-model callers. */
    public static ResolvedExecutionPlan single(
            ProviderInfo provider,
            ModelInfo modelInfo,
            String modelId,
            ResolvedModelSpec fallbackSpec) {
        return new ResolvedExecutionPlan(
                ModelExecutionMode.SINGLE,
                OrchestratorEngineStrategy.SUBAGENT_DELEGATION,
                DelegationMode.STRICT,
                new ResolvedModelSpec(provider, modelInfo, modelId, ""),
                fallbackSpec,
                null,
                null,
                new OrchestratorSettings(),
                ResolutionSource.AGENT_BINDING,
                "");
    }

    /** Concise human-readable label for UI buttons, banners, and CLI status output. */
    public String summaryLabel() {
        if (primarySpec == null) {
            return "Select model";
        }
        if (isOrchestratorActive()) {
            return "Orchestrator: "
                    + abbreviateModelName(primarySpec.displayName())
                    + " -> "
                    + abbreviateModelName(executorSpec.displayName());
        }
        return "Model: " + primarySpec.displayName();
    }

    private static String abbreviateModelName(String name) {
        if (name == null || name.isBlank()) {
            return "?";
        }
        String trimmed = name.trim();
        int slash = trimmed.lastIndexOf('/');
        if (slash >= 0 && slash < trimmed.length() - 1) {
            trimmed = trimmed.substring(slash + 1);
        }
        if (trimmed.length() > 26) {
            return trimmed.substring(0, 23) + "...";
        }
        return trimmed;
    }
}
