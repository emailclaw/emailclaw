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
package ai.emailclaw.emailclaw.service.skill;

import io.agentscope.core.agent.Agent;
import io.agentscope.core.agent.RuntimeContext;
import io.agentscope.core.event.AgentEvent;
import io.agentscope.core.event.ToolResultEndEvent;
import io.agentscope.core.event.ToolResultStartEvent;
import io.agentscope.core.event.ToolResultTextDeltaEvent;
import io.agentscope.core.message.Msg;
import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.message.ToolResultState;
import io.agentscope.core.message.ToolUseBlock;
import io.agentscope.core.middleware.ActingInput;
import io.agentscope.core.middleware.MiddlewareBase;
import io.agentscope.core.state.AgentState;
import io.agentscope.core.tool.ToolResultMessageBuilder;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.Function;
import reactor.core.publisher.Flux;

/**
 * High-priority acting middleware enforcing manual skill locks across all permission modes
 * (including {@code BYPASS}).
 *
 * <p>Intercepts direct filesystem mutations ({@code write_file}, {@code edit_file}, {@code
 * delete_file}), shell mutations ({@code execute}, {@code run_command}), and skill authoring tools
 * ({@code skill_manage}, {@code propose_skill}) so neither the primary Agent nor Executor subagents
 * can bypass {@link GuardedSkillManageTool}.
 */
public final class SkillLockGuardMiddleware implements MiddlewareBase {

    private static final Set<String> FILE_MUTATION_TOOLS =
            Set.of("write_file", "edit_file", "delete_file");
    private static final Set<String> SHELL_TOOLS = Set.of("execute", "run_command");
    private static final Set<String> SKILL_MANAGE_ACTIONS =
            Set.of("create", "edit", "patch", "write_file", "remove_file", "delete");

    private final SkillLockGuard lockGuard;
    private final String agentId;
    private final Path projectRoot;
    private final String actorName;
    private final SkillAuditLog auditLog;

    /**
     * Constructs the skill lock guard middleware using Pure DI.
     *
     * @param lockGuard centralized skill lock policy guard
     * @param agentId owning agent identifier whose skills are protected
     * @param projectRoot optional active project root directory
     * @param actorName actor identifier written to audit logs
     * @param auditLog optional audit log instance
     */
    public SkillLockGuardMiddleware(
            SkillLockGuard lockGuard,
            String agentId,
            Path projectRoot,
            String actorName,
            SkillAuditLog auditLog) {
        this.lockGuard = Objects.requireNonNull(lockGuard, "lockGuard must not be null");
        this.agentId = Objects.requireNonNull(agentId, "agentId must not be null");
        this.projectRoot = projectRoot;
        this.actorName = actorName != null && !actorName.isBlank() ? actorName : "agent";
        this.auditLog = auditLog;
    }

    @Override
    public int order() {
        return 95;
    }

    @Override
    public Flux<AgentEvent> onActing(
            Agent agent,
            RuntimeContext ctx,
            ActingInput input,
            Function<ActingInput, Flux<AgentEvent>> next) {
        if (input == null || input.toolCalls() == null || input.toolCalls().isEmpty()) {
            return next.apply(input);
        }

        List<ToolUseBlock> allowed = new ArrayList<>();
        List<BlockedCall> blocked = new ArrayList<>();

        for (ToolUseBlock call : input.toolCalls()) {
            if (call == null) {
                continue;
            }
            Optional<BlockedCall> violation = evaluateCall(call);
            if (violation.isPresent()) {
                blocked.add(violation.get());
            } else {
                allowed.add(call);
            }
        }

        if (blocked.isEmpty()) {
            return next.apply(input);
        }

        AgentState state = RuntimeContext.resolveAgentState(ctx, agent);
        String replyId = state != null && state.getReplyId() != null ? state.getReplyId() : "";
        String agentName = agent != null && agent.getName() != null ? agent.getName() : actorName;

        Flux<AgentEvent> blockedFlux =
                Flux.defer(
                        () -> {
                            List<AgentEvent> events = new ArrayList<>();
                            for (BlockedCall item : blocked) {
                                ToolUseBlock call = item.call();
                                lockGuard.recordBlockedAttempt(
                                        agentId,
                                        actorName,
                                        item.target(),
                                        item.action(),
                                        item.reason(),
                                        auditLog);
                                ToolResultBlock result =
                                        ToolResultBlock.text(item.denialMessage())
                                                .withIdAndName(call.getId(), call.getName())
                                                .withState(ToolResultState.DENIED);
                                if (state != null) {
                                    Msg msg =
                                            ToolResultMessageBuilder.buildToolResultMsg(
                                                    result, call, agentName);
                                    state.contextMutable().add(msg);
                                }
                                events.add(
                                        new ToolResultStartEvent(
                                                replyId, call.getId(), call.getName()));
                                events.add(
                                        new ToolResultTextDeltaEvent(
                                                replyId,
                                                call.getId(),
                                                call.getName(),
                                                item.denialMessage()));
                                events.add(
                                        new ToolResultEndEvent(
                                                replyId,
                                                call.getId(),
                                                call.getName(),
                                                ToolResultState.DENIED));
                            }
                            return Flux.fromIterable(events);
                        });

        if (allowed.isEmpty()) {
            return blockedFlux;
        }
        return Flux.concat(blockedFlux, next.apply(new ActingInput(allowed)));
    }

    private Optional<BlockedCall> evaluateCall(ToolUseBlock call) {
        String toolName = call.getName();
        Map<String, Object> args = call.getInput();
        if (toolName == null || args == null || args.isEmpty()) {
            return Optional.empty();
        }
        if ("skill_manage".equals(toolName)) {
            String action = stringOf(args, "action");
            String name = stringOf(args, "name");
            if (action != null && name != null && SKILL_MANAGE_ACTIONS.contains(action)) {
                SkillLockStatus status = lockGuard.checkLocked(agentId, name);
                if (status.locked()) {
                    return Optional.of(
                            new BlockedCall(
                                    call,
                                    status.skillName(),
                                    "skill_manage:" + action,
                                    status.lockReason(),
                                    lockGuard.formatSkillLockDenial(status, action)));
                }
            }
            return Optional.empty();
        }
        if ("propose_skill".equals(toolName)) {
            String name = stringOf(args, "name");
            if (name != null) {
                SkillLockStatus status = lockGuard.checkLocked(agentId, name);
                if (status.locked()) {
                    return Optional.of(
                            new BlockedCall(
                                    call,
                                    status.skillName(),
                                    "propose_skill",
                                    status.lockReason(),
                                    lockGuard.formatSkillLockDenial(status, "propose_skill")));
                }
            }
            return Optional.empty();
        }
        if (FILE_MUTATION_TOOLS.contains(toolName)) {
            String rawPath = stringOf(args, "path");
            if (rawPath == null || rawPath.isBlank()) {
                rawPath = stringOf(args, "file_path");
            }
            Optional<String> reason =
                    lockGuard.checkProtectedWritePath(agentId, projectRoot, rawPath);
            if (reason.isPresent()) {
                return Optional.of(
                        new BlockedCall(
                                call,
                                rawPath == null ? "" : rawPath,
                                toolName,
                                reason.get(),
                                reason.get()));
            }
            return Optional.empty();
        }
        if (SHELL_TOOLS.contains(toolName)) {
            String command = stringOf(args, "command");
            String workDir = stringOf(args, "working_directory");
            Optional<String> reason =
                    lockGuard.checkProtectedShellCommand(agentId, projectRoot, command, workDir);
            if (reason.isPresent()) {
                return Optional.of(
                        new BlockedCall(
                                call,
                                workDir == null || workDir.isBlank() ? "shell" : workDir,
                                toolName,
                                reason.get(),
                                reason.get()));
            }
        }
        return Optional.empty();
    }

    private static String stringOf(Map<String, Object> args, String key) {
        Object value = args.get(key);
        return value == null ? null : value.toString().trim();
    }

    private record BlockedCall(
            ToolUseBlock call, String target, String action, String reason, String denialMessage) {}
}
