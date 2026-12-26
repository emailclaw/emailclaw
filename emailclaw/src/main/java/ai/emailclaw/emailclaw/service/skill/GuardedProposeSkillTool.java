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

import io.agentscope.core.message.ToolResultBlock;
import io.agentscope.core.tool.AgentTool;
import io.agentscope.core.tool.ToolCallParam;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import java.util.Map;
import java.util.Objects;
import reactor.core.publisher.Mono;

/**
 * Decorator wrapping AgentScope's {@code propose_skill} tool to prevent proposals from colliding
 * with user-locked skill names.
 *
 * <p>Necessary because AgentScope's {@code ProposeSkillTool} retains a direct reference to its
 * unwrapped {@code SkillManageTool} instance.
 */
public final class GuardedProposeSkillTool implements AgentTool {

    private final AgentTool delegate;
    private final SkillLockGuard lockGuard;
    private final String agentId;
    private final String actorName;
    private final SkillAuditLog auditLog;

    /**
     * Constructs a guarded wrapper around {@code delegate}.
     *
     * @param delegate underlying {@code propose_skill} tool
     * @param lockGuard centralized skill lock policy guard
     * @param agentId owning agent identifier
     * @param actorName actor identifier written to {@link SkillAuditLog}
     * @param auditLog optional audit log instance
     */
    public GuardedProposeSkillTool(
            AgentTool delegate,
            SkillLockGuard lockGuard,
            String agentId,
            String actorName,
            SkillAuditLog auditLog) {
        this.delegate = Objects.requireNonNull(delegate, "delegate must not be null");
        this.lockGuard = Objects.requireNonNull(lockGuard, "lockGuard must not be null");
        this.agentId = Objects.requireNonNull(agentId, "agentId must not be null");
        this.actorName = actorName != null && !actorName.isBlank() ? actorName : "agent";
        this.auditLog = auditLog;
    }

    @Override
    public String getName() {
        return delegate.getName();
    }

    @Override
    public String getDescription() {
        return delegate.getDescription()
                + " Note: Do not reuse the name of a user-locked skill; propose '<name>-proposed'"
                + " instead.";
    }

    @Override
    public Map<String, Object> getParameters() {
        return delegate.getParameters();
    }

    @Override
    public Boolean getStrict() {
        return delegate.getStrict();
    }

    @Override
    public Map<String, Object> getOutputSchema() {
        return delegate.getOutputSchema();
    }

    @Override
    public boolean isReadOnly() {
        return delegate.isReadOnly();
    }

    @Override
    public Mono<ToolResultBlock> callAsync(ToolCallParam param) {
        Map<String, Object> input = param != null ? param.getInput() : null;
        if (input != null) {
            Object rawName = input.get("name");
            String name = rawName == null ? null : rawName.toString().trim();
            if (name != null && !name.isBlank()) {
                SkillLockStatus status = lockGuard.checkLocked(agentId, name);
                if (status.locked()) {
                    lockGuard.recordBlockedAttempt(
                            agentId,
                            actorName,
                            status.skillName(),
                            "propose_skill",
                            status.lockReason(),
                            auditLog);
                    return Mono.just(
                            ToolResultBlock.error(
                                    lockGuard.formatSkillLockDenial(status, "propose_skill")));
                }
            }
        }
        return delegate.callAsync(param);
    }
}
