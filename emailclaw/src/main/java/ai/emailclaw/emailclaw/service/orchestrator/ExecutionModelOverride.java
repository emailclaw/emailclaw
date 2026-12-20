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

import ai.emailclaw.emailclaw.model.ModelExecutionMode;
import ai.emailclaw.emailclaw.model.ModelRef;

/**
 * Highest-precedence (P1) per-invocation execution model override (e.g. from CLI flags, Cron job
 * configuration, or route parameters).
 *
 * @param mode requested execution mode ({@link ModelExecutionMode#INHERIT} means no override)
 * @param singleModel optional single-model override when {@code mode == SINGLE}
 * @param orchestratorModel optional planner/reviewer model override when {@code mode ==
 *     ORCHESTRATOR}
 * @param executorModel optional worker model override when {@code mode == ORCHESTRATOR}
 */
public record ExecutionModelOverride(
        ModelExecutionMode mode,
        ModelRef singleModel,
        ModelRef orchestratorModel,
        ModelRef executorModel) {

    public ExecutionModelOverride {
        mode = mode == null ? ModelExecutionMode.INHERIT : mode;
        singleModel = singleModel == null ? ModelRef.empty() : singleModel;
        orchestratorModel = orchestratorModel == null ? ModelRef.empty() : orchestratorModel;
        executorModel = executorModel == null ? ModelRef.empty() : executorModel;
    }

    public static ExecutionModelOverride none() {
        return new ExecutionModelOverride(
                ModelExecutionMode.INHERIT, ModelRef.empty(), ModelRef.empty(), ModelRef.empty());
    }

    public boolean isEmpty() {
        return mode == ModelExecutionMode.INHERIT
                && !singleModel.isConfigured()
                && !orchestratorModel.isConfigured()
                && !executorModel.isConfigured();
    }
}
