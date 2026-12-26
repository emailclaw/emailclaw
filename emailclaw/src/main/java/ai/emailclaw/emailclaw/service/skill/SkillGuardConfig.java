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

import io.agentscope.harness.agent.skill.curator.SkillAuditLog;

/**
 * Immutable configuration passed into toolkit reconciliation to wrap {@code skill_manage} and
 * {@code propose_skill} with human-control lock enforcement.
 *
 * @param lockGuard centralized skill lock policy checker
 * @param agentId owning agent identifier
 * @param actorName audit actor name (e.g., agent display name or reflector ID)
 * @param auditLog optional pre-built audit log; when {@code null}, {@link SkillLockGuard} resolves
 *     one on demand from the agent workspace
 */
public record SkillGuardConfig(
        SkillLockGuard lockGuard, String agentId, String actorName, SkillAuditLog auditLog) {}
