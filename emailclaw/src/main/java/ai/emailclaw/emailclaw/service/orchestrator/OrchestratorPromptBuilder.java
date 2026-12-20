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
import ai.emailclaw.emailclaw.model.OrchestratorEngineStrategy;
import ai.emailclaw.emailclaw.model.OrchestratorSettings;

/**
 * Builds structured system prompt protocols for the dual-model Orchestrator parent agent and its
 * isolated Executor / Explorer leaf subagents.
 */
public final class OrchestratorPromptBuilder {

    public static final String SUBAGENT_EXECUTOR = "executor";
    public static final String SUBAGENT_EXPLORER = "explorer";
    public static final String SUBAGENT_GENERAL_PURPOSE = "general-purpose";

    private OrchestratorPromptBuilder() {}

    /**
     * Builds the Orchestrator role protocol appended to the parent agent's system prompt (placed
     * before frozen memory blocks to keep the prompt prefix cache-friendly).
     */
    public static String buildOrchestratorProtocol(ResolvedExecutionPlan plan) {
        if (plan.engineStrategy() == OrchestratorEngineStrategy.IN_SESSION_PHASE_SWITCH) {
            return buildInSessionOrchestratorProtocol(plan);
        }
        OrchestratorSettings policy = plan.policySnapshot();
        String executorLabel =
                plan.executorSpec() != null ? plan.executorSpec().displayName() : "Executor Model";
        boolean strict = plan.delegationMode() == DelegationMode.STRICT;

        StringBuilder sb = new StringBuilder();
        sb.append("\n\n# Dual-Model Orchestrator Protocol\n");
        sb.append(
                        "You are operating in **Orchestrator Mode** (Planner / Architect /"
                                + " Reviewer). You are paired with fast, cost-efficient worker"
                                + " subagents running `")
                .append(executorLabel)
                .append("`:\n");
        sb.append(
                "- `explorer`: Strictly read-only specialist for codebase scanning, file reading,"
                        + " grep/glob searches, log inspection, and web/memory lookups.\n");
        sb.append(
                "- `executor`: Full-capability implementation worker for file edits, code"
                        + " generation, script execution, builds, and test suites.\n\n");

        if (strict) {
            sb.append("## Delegation Policy (STRICT — Read-Direct, Mutate-via-Executor)\n");
            sb.append(
                    "- **Fast-Path (Direct Answer)**: For pure Q&A, explanations, short text"
                            + " drafting/translation, or lightweight read-only inspections, answer"
                            + " directly without spawning subagents.\n");
            sb.append(
                    "- **Read-Only & Delivery Scope**: Your primary tools are scoped to planning,"
                        + " lightweight inspection, subagent delegation (`agent_spawn` /"
                        + " `agent_send`), and final artifact delivery (`deliver_artifact`).\n");
            sb.append(
                    "- **Mandatory Execution Delegation**: All file creations/modifications,"
                        + " command executions, builds, and tests MUST be delegated to `executor`"
                        + " (and broad multi-file codebase scans to `explorer`).\n\n");
        } else {
            sb.append("## Delegation Policy (ADAPTIVE)\n");
            sb.append(
                    "- **Fast-Path (Direct Answer)**: For simple Q&A, explanations, short text"
                            + " drafting/translation, or checking a single small file, answer"
                            + " directly without spawning subagents.\n");
            sb.append(
                    "- **Delegate Heavy Work**: For multi-file codebase exploration, large"
                            + " document/log analysis, multi-step edits, build/test loops, or"
                            + " batch processing, delegate to `explorer` (read-only) or `executor`"
                            + " (mutations/builds/tests) via `agent_spawn`.\n\n");
        }

        sb.append("## Orchestration Best Practices\n");
        sb.append(
                "1. **Clear Task Briefs**: Include exact target paths (Task Workspace or Mounted"
                        + " Target Project Directories), concrete acceptance criteria (e.g. exact"
                        + " test command), and explicit re-plan triggers.\n");
        sb.append(
                "2. **Reuse Executors for Cache Efficiency**: When refining or fixing a task"
                        + " already handled by an executor, call `agent_send(label=...)` or"
                        + " `agent_send(agent_key=...)` instead of spawning a brand-new instance so"
                        + " the worker keeps its context and KV prompt cache.\n");
        sb.append("3. **Bounded Parallelism**: You may spawn up to ")
                .append(policy.getMaxParallelExecutors())
                .append(" independent `explorer`/`executor` subagents in parallel per turn.\n");
        sb.append("4. **Friction & Escalation**: If an executor reports repeated failures (")
                .append(policy.getMaxConsecutiveExecutorFailures())
                .append(
                        "+ consecutive tool/test errors), architectural ambiguity, or a"
                                + " `[APPROVAL_REQUIRED]` notice, diagnose the root cause yourself,"
                                + " revise the plan, and either handle the guarded action or"
                                + " send corrected instructions.\n");
        if (policy.isRequireOrchestratorReview()) {
            sb.append(
                    "5. **Independent Review & Delivery**: Before replying to the user, verify"
                            + " key outputs/diffs reported by `executor`. Only YOU call"
                            + " `deliver_artifact` for final completed deliverables.\n");
        }
        return sb.toString();
    }

    /**
     * Builds the Orchestrator protocol for the {@link
     * OrchestratorEngineStrategy#IN_SESSION_PHASE_SWITCH} single-stream engine.
     */
    public static String buildInSessionOrchestratorProtocol(ResolvedExecutionPlan plan) {
        OrchestratorSettings policy = plan.policySnapshot();
        String plannerLabel =
                plan.primarySpec() != null ? plan.primarySpec().displayName() : "Orchestrator";
        String executorLabel =
                plan.executorSpec() != null ? plan.executorSpec().displayName() : "Executor";
        StringBuilder sb = new StringBuilder();
        sb.append("\n\n# Dual-Model In-Session Phase-Switch Protocol\n");
        sb.append("You are running in **In-Session Phase-Switch Orchestrator Mode** (`")
                .append(plannerLabel)
                .append("` for planning, escalation, and final review; `")
                .append(executorLabel)
                .append("` for multi-step tool execution within the same conversation):\n");
        sb.append(
                "1. **Plan Concisely**: For simple Q&A, answer directly. For multi-step work,"
                        + " state a crisp execution plan and invoke the first execution tool.\n");
        sb.append(
                "2. **Autonomously Execute & Verify**: Execute edits, searches, builds, and tests"
                        + " directly with your workspace tools until verification passes.\n");
        sb.append("3. **Fail-Fast Escalation**: After ")
                .append(policy.getMaxConsecutiveExecutorFailures())
                .append(
                        " consecutive tool failures, control automatically returns to the"
                                + " Orchestrator Model for root-cause analysis and replanning.\n");
        if (policy.isRequireOrchestratorReview()) {
            sb.append(
                    "4. **Final Review**: When tool execution completes, the Orchestrator Model"
                            + " reviews the observed results and produces the final verified"
                            + " answer and any `deliver_artifact` deliveries.\n");
        }
        return sb.toString();
    }

    /** Builds the system prompt for the isolated {@code executor} leaf subagent. */
    public static String buildExecutorSystemPrompt(
            String contextSection, int maxConsecutiveFailures) {
        return "You are the **Executor** worker subagent operating under an Orchestrator.\n"
                + "Your job is to carry out the assigned implementation, search, edit, build, or"
                + " test plan accurately, quickly, and autonomously using your tools.\n\n"
                + "# Execution Rules\n"
                + "1. Act autonomously using tools immediately — never ask the user for"
                + " confirmation.\n"
                + "2. Stay strictly within the scope, target directories, and acceptance criteria"
                + " specified by the Orchestrator.\n"
                + "3. Verify your work (e.g. run targeted builds/tests or inspect edited files)"
                + " before reporting completion.\n"
                + "4. **Fail-Fast Escalation**: If you hit "
                + Math.max(1, maxConsecutiveFailures)
                + " consecutive tool/build/test failures, unexpected architecture mismatches, or"
                + " permission denials, STOP guessing and return a concise structured report"
                + " detailing: (a) what was completed, (b) exact failing command/error, (c)"
                + " suspected root cause, and (d) what design decision is needed from the"
                + " Orchestrator.\n"
                + "5. **Delivery Boundary**: Write deliverable files to the target workspace"
                + " directory and report their exact absolute paths, but NEVER try to send emails"
                + " or call `deliver_artifact` — the Orchestrator reviews and delivers final"
                + " artifacts.\n\n"
                + "# Output Format\n"
                + "Return a concise, high-signal summary containing:\n"
                + "- Status (`COMPLETED` or `BLOCKED_NEEDS_REPLAN`)\n"
                + "- Modified / created file paths\n"
                + "- Verification commands run and their outcomes\n"
                + "- Any unresolved issues or blockers\n"
                + (contextSection != null ? contextSection : "");
    }

    /** Builds the system prompt for the strictly read-only {@code explorer} leaf subagent. */
    public static String buildExplorerSystemPrompt(String contextSection) {
        return "You are the **Explorer** read-only reconnaissance subagent operating under an"
                + " Orchestrator.\n"
                + "Your job is to inspect codebases, documents, logs, memory, and web references"
                + " rapidly and return dense, structured, citation-backed findings.\n\n"
                + "# Rules\n"
                + "1. Strictly read-only: NEVER attempt to modify files or execute mutating"
                + " commands.\n"
                + "2. Prefer targeted `glob_files`, `grep_files`, and bounded `read_file` ranges"
                + " instead of dumping huge files.\n"
                + "3. Return concise findings with exact file paths, symbol names, line numbers,"
                + " and key facts so the Orchestrator can make decisions without re-reading raw"
                + " noise.\n"
                + (contextSection != null ? contextSection : "");
    }
}
