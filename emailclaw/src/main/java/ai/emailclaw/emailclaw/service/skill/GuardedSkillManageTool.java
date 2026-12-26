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
import java.util.Set;
import reactor.core.publisher.Mono;

/**
 * Decorator wrapping AgentScope's {@code skill_manage} tool to block autonomous mutations against
 * user-locked skills while keeping unlocked skills fully evolvable.
 */
public final class GuardedSkillManageTool implements AgentTool {

    private static final Set<String> GUARDED_ACTIONS =
            Set.of("create", "edit", "patch", "write_file", "remove_file", "delete");

    private final AgentTool delegate;
    private final SkillLockGuard lockGuard;
    private final String agentId;
    private final String actorName;
    private final SkillAuditLog auditLog;

    /**
     * Constructs a guarded wrapper around {@code delegate}.
     *
     * @param delegate underlying {@code skill_manage} tool
     * @param lockGuard centralized skill lock policy guard
     * @param agentId owning agent identifier
     * @param actorName actor identifier written to {@link SkillAuditLog}
     * @param auditLog optional audit log instance
     */
    public GuardedSkillManageTool(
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
                + "\n\nNote: User-locked skills are strictly read-only. Attempting to modify,"
                + " overwrite, or archive a locked skill will be blocked; propose a separate"
                + " '<name>-proposed' skill instead.";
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
            String action = stringOf(input, "action");
            String name = stringOf(input, "name");
            if (action != null
                    && name != null
                    && !name.isBlank()
                    && GUARDED_ACTIONS.contains(action)) {
                SkillLockStatus status = lockGuard.checkLocked(agentId, name);
                if (status.locked()) {
                    lockGuard.recordBlockedAttempt(
                            agentId,
                            actorName,
                            status.skillName(),
                            "skill_manage:" + action,
                            status.lockReason(),
                            auditLog);
                    return Mono.just(
                            ToolResultBlock.error(lockGuard.formatSkillLockDenial(status, action)));
                }
            }
        }
        return delegate.callAsync(param);
    }

    private static String stringOf(Map<String, Object> input, String key) {
        Object value = input.get(key);
        return value == null ? null : value.toString().trim();
    }
}
