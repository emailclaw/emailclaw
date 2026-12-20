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

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ModelCallEndEvent;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.middleware.ModelCallInput;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/**
 * Stamps accurate provider, model, and role attribution metadata onto every {@link
 * ModelCallEndEvent} via {@link MiddlewareBase#onModelCall} and {@link
 * AgentEvent#withMetadataEntry(String, Object)}.
 *
 * <p>When a child subagent (e.g. {@code executor} or {@code explorer}) emits a {@link
 * ModelCallEndEvent}, AgentScope's {@code AgentSpawnTool} forwards the event into the parent stream
 * preserving its metadata. {@code StreamingEventHandler} uses these attributes to bucket token
 * usage accurately per {@code (providerId, modelId, role)} instead of misattributing cheap
 * executor tokens to the flagship orchestrator model.
 */
public final class ModelAttributionMiddleware implements MiddlewareBase {

    public static final String META_PROVIDER_ID = "emailclaw.provider_id";
    public static final String META_MODEL_ID = "emailclaw.model_id";
    public static final String META_MODEL_ROLE = "emailclaw.model_role";

    public static final String ROLE_SINGLE = "single";
    public static final String ROLE_ORCHESTRATOR = "orchestrator";
    public static final String ROLE_EXECUTOR = "executor";
    public static final String ROLE_EXPLORER = "explorer";

    private final String primaryProviderId;
    private final String primaryModelId;
    private final String fallbackProviderId;
    private final String fallbackModelId;
    private final String role;

    public ModelAttributionMiddleware(String providerId, String modelId, String role) {
        this(providerId, modelId, null, null, role);
    }

    public ModelAttributionMiddleware(
            String primaryProviderId,
            String primaryModelId,
            String fallbackProviderId,
            String fallbackModelId,
            String role) {
        this.primaryProviderId = primaryProviderId == null ? "" : primaryProviderId;
        this.primaryModelId = primaryModelId == null ? "" : primaryModelId;
        this.fallbackProviderId = fallbackProviderId == null ? "" : fallbackProviderId;
        this.fallbackModelId = fallbackModelId == null ? "" : fallbackModelId;
        this.role = (role == null || role.isBlank()) ? ROLE_SINGLE : role;
    }

    @Override
    public int order() {
        return 1000;
    }

    @Override
    public Flux<AgentEvent> onModelCall(
            Agent agent,
            RuntimeContext ctx,
            ModelCallInput input,
            Function<ModelCallInput, Flux<AgentEvent>> next) {
        return next.apply(input)
                .map(
                        event -> {
                            if (event instanceof ModelCallEndEvent mce) {
                                String actualModel =
                                        (input != null
                                                        && input.model() != null
                                                        && input.model().getModelName() != null
                                                        && !input.model().getModelName().isBlank())
                                                ? input.model().getModelName()
                                                : primaryModelId;
                                String actualProvider = primaryProviderId;
                                if (!fallbackModelId.isBlank()
                                        && fallbackModelId.equalsIgnoreCase(actualModel)
                                        && !fallbackProviderId.isBlank()) {
                                    actualProvider = fallbackProviderId;
                                }
                                mce.withMetadataEntry(META_PROVIDER_ID, actualProvider);
                                mce.withMetadataEntry(META_MODEL_ID, actualModel);
                                mce.withMetadataEntry(META_MODEL_ROLE, role);
                            }
                            return event;
                        });
    }
}
