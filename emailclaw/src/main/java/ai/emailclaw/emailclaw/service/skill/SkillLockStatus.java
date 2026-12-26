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

/**
 * Immutable snapshot describing whether a workspace skill is locked by the user.
 *
 * @param locked {@code true} when autonomous Agent modifications are blocked
 * @param skillName canonical or queried skill name
 * @param lockedAt ISO-8601 timestamp when the lock was applied, or empty string
 * @param lockReason optional human-provided rationale for locking, or empty string
 */
public record SkillLockStatus(
        boolean locked, String skillName, String lockedAt, String lockReason) {

    public SkillLockStatus {
        if (skillName == null) {
            skillName = "";
        }
        if (lockedAt == null) {
            lockedAt = "";
        }
        if (lockReason == null) {
            lockReason = "";
        }
    }

    /** Returns an unlocked status for {@code skillName}. */
    public static SkillLockStatus unlocked(String skillName) {
        return new SkillLockStatus(false, skillName, "", "");
    }

    /** Returns a locked status with optional timestamp and reason. */
    public static SkillLockStatus locked(String skillName, String lockedAt, String lockReason) {
        return new SkillLockStatus(true, skillName, lockedAt, lockReason);
    }
}
