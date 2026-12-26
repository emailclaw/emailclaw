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

import ai.emailclaw.emailclaw.model.SkillInfo;
import ai.emailclaw.emailclaw.service.SkillService;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Pattern;

/**
 * Centralized fail-closed policy guard preventing autonomous Agents, subagents, reflection passes,
 * and background Curator loops from mutating user-locked skills or tampering with lock metadata.
 */
public class SkillLockGuard {

    private static final Logger LOGGER = Logger.getLogger(SkillLockGuard.class.getName());

    private static final String META_FILE_NAME = ".emailclaw-skill.json";
    private static final String USAGE_FILE_NAME = ".usage.json";
    private static final String AUDIT_DIR_NAME = ".audit";

    private static final Pattern SHELL_MUTATION_PATTERN =
            Pattern.compile(
                    "(?i)(>>?|\\btee\\b|\\bsed\\s+-[a-zA-Z]*i|\\bperl\\s+-[a-zA-Z]*i"
                            + "|\\brm\\b|\\brmdir\\b|\\bmv\\b|\\bcp\\b|\\btouch\\b|\\btruncate\\b"
                            + "|\\bdd\\b|\\bchmod\\b|\\bchown\\b|\\bunlink\\b|\\binstall\\b"
                            + "|write_text|writeFile|Files\\.write|os\\.remove|shutil\\.rmtree"
                            + "|open\\s*\\([^)]*['\"][wa+][b+]*['\"])");

    private final AppContext appContext;
    private final SkillService skillService;

    /**
     * Constructs a skill lock guard using Pure DI.
     *
     * @param appContext application context providing workspace paths
     * @param skillService skill metadata and lock service
     */
    public SkillLockGuard(AppContext appContext, SkillService skillService) {
        this.appContext = Objects.requireNonNull(appContext, "appContext must not be null");
        this.skillService = Objects.requireNonNull(skillService, "skillService must not be null");
    }

    /**
     * Checks in real time whether {@code skillName} is locked for {@code agentId}.
     *
     * <p>Fail-closed semantics: returns locked if either {@code .emailclaw-skill.json} declares
     * {@code locked=true} or {@code skills/.usage.json} declares {@code pinned=true}.
     */
    public SkillLockStatus checkLocked(String agentId, String skillName) {
        if (agentId == null || agentId.isBlank() || skillName == null || skillName.isBlank()) {
            return SkillLockStatus.unlocked(skillName);
        }
        String trimmed = skillName.trim();
        Optional<SkillInfo> infoOpt = skillService.findWorkspaceSkillMeta(agentId, trimmed);
        if (infoOpt.isPresent() && infoOpt.get().locked()) {
            SkillInfo info = infoOpt.get();
            return SkillLockStatus.locked(info.name(), info.lockedAt(), info.lockReason());
        }
        if (skillService.isSkillLocked(agentId, trimmed)) {
            return SkillLockStatus.locked(trimmed, "", "");
        }
        return SkillLockStatus.unlocked(trimmed);
    }

    /**
     * Checks whether a direct filesystem write/edit/delete targeting {@code rawPath} would touch a
     * locked skill directory or protected lock/audit control file.
     *
     * @param agentId owning agent identifier
     * @param projectRoot optional active project root for resolving relative paths
     * @param rawPath raw path parameter supplied by a filesystem tool
     * @return descriptive denial reason when blocked, or empty when allowed
     */
    public Optional<String> checkProtectedWritePath(
            String agentId, Path projectRoot, String rawPath) {
        if (agentId == null || agentId.isBlank() || rawPath == null || rawPath.isBlank()) {
            return Optional.empty();
        }
        String expanded = FileNameUtils.expandUserHome(rawPath.trim());
        Path parsed;
        try {
            parsed = Path.of(expanded);
        } catch (InvalidPathException e) {
            return Optional.empty();
        }

        Path workspace = appContext.workspaceFor(agentId).toAbsolutePath().normalize();
        Path skillsRoot =
                resolveRealPathSafe(
                        appContext.skillsForWorkspace(agentId).toAbsolutePath().normalize());
        List<Path> lockedDirs =
                skillService.resolveLockedSkillDirs(agentId).stream()
                        .map(SkillLockGuard::resolveRealPathSafe)
                        .toList();

        List<Path> candidates = new ArrayList<>();
        if (parsed.isAbsolute()) {
            candidates.add(parsed.toAbsolutePath().normalize());
        } else {
            if (projectRoot != null) {
                candidates.add(projectRoot.resolve(parsed).toAbsolutePath().normalize());
            }
            candidates.add(workspace.resolve(parsed).toAbsolutePath().normalize());
        }

        for (Path candidate : candidates) {
            Path resolved = resolveRealPathSafe(candidate);
            Optional<String> reason = checkResolvedProtectedPath(resolved, skillsRoot, lockedDirs);
            if (reason.isPresent()) {
                return reason;
            }
        }
        return Optional.empty();
    }

    private Optional<String> checkResolvedProtectedPath(
            Path resolved, Path skillsRoot, List<Path> lockedDirs) {
        Path usageFile = skillsRoot.resolve(USAGE_FILE_NAME).normalize();
        if (resolved.equals(usageFile)) {
            return Optional.of(
                    "Modification of '"
                            + USAGE_FILE_NAME
                            + "' is blocked by the skill lock guardrail to prevent tampering with"
                            + " pinned/lock flags.");
        }
        Path auditDir = skillsRoot.resolve(AUDIT_DIR_NAME).normalize();
        if (resolved.equals(auditDir) || resolved.startsWith(auditDir)) {
            return Optional.of(
                    "Modification of skill audit logs under '"
                            + AUDIT_DIR_NAME
                            + "/' is blocked by the skill lock guardrail.");
        }
        Path fileName = resolved.getFileName();
        if (resolved.startsWith(skillsRoot)
                && fileName != null
                && META_FILE_NAME.equals(fileName.toString())) {
            return Optional.of(
                    "Modification of '"
                            + META_FILE_NAME
                            + "' is blocked by the skill lock guardrail to prevent autonomous"
                            + " unlocking.");
        }
        for (Path lockedDir : lockedDirs) {
            if (resolved.equals(lockedDir) || resolved.startsWith(lockedDir)) {
                String dirName =
                        lockedDir.getFileName() != null
                                ? lockedDir.getFileName().toString()
                                : lockedDir.toString();
                SkillLockStatus status = SkillLockStatus.locked(dirName, "", "");
                return Optional.of(formatSkillLockDenial(status, "direct file mutation"));
            }
        }
        return Optional.empty();
    }

    /**
     * Checks whether a shell command appears to mutate a locked skill directory or protected lock
     * metadata/audit file, while permitting read-only operations such as executing locked skill
     * scripts.
     *
     * @param agentId owning agent identifier
     * @param projectRoot optional default shell working directory
     * @param command raw shell command string
     * @param workingDirectory optional explicit shell working directory
     * @return descriptive denial reason when blocked, or empty when allowed
     */
    public Optional<String> checkProtectedShellCommand(
            String agentId, Path projectRoot, String command, String workingDirectory) {
        if (agentId == null || agentId.isBlank() || command == null || command.isBlank()) {
            return Optional.empty();
        }
        if (!SHELL_MUTATION_PATTERN.matcher(command).find()) {
            return Optional.empty();
        }

        Path skillsRoot =
                resolveRealPathSafe(
                        appContext.skillsForWorkspace(agentId).toAbsolutePath().normalize());
        List<Path> lockedDirs =
                skillService.resolveLockedSkillDirs(agentId).stream()
                        .map(SkillLockGuard::resolveRealPathSafe)
                        .toList();

        Path effectiveWorkDir = resolveEffectiveWorkingDir(projectRoot, workingDirectory);
        String normalizedCmd = command.replace('\\', '/');
        String lowerCmd = normalizedCmd.toLowerCase(Locale.ROOT);

        if (lowerCmd.contains(META_FILE_NAME.toLowerCase(Locale.ROOT))
                || lowerCmd.contains(USAGE_FILE_NAME.toLowerCase(Locale.ROOT))
                || lowerCmd.contains("skills/" + AUDIT_DIR_NAME.toLowerCase(Locale.ROOT))
                || (effectiveWorkDir != null
                        && effectiveWorkDir.startsWith(skillsRoot.resolve(AUDIT_DIR_NAME)))) {
            return Optional.of(
                    "Shell mutation targeting protected skill lock metadata or audit logs is"
                            + " blocked by the human-control guardrail.");
        }

        for (Path lockedDir : lockedDirs) {
            String dirName =
                    lockedDir.getFileName() != null
                            ? lockedDir.getFileName().toString()
                            : lockedDir.toString();
            String fullPathNorm = lockedDir.toString().replace('\\', '/');
            boolean workDirInsideLocked =
                    effectiveWorkDir != null
                            && (effectiveWorkDir.equals(lockedDir)
                                    || effectiveWorkDir.startsWith(lockedDir));
            boolean cmdMentionsLockedDir =
                    normalizedCmd.contains(fullPathNorm)
                            || lowerCmd.contains("skills/" + dirName.toLowerCase(Locale.ROOT))
                            || (effectiveWorkDir != null
                                    && effectiveWorkDir.startsWith(skillsRoot)
                                    && lowerCmd.contains(dirName.toLowerCase(Locale.ROOT)));
            if (workDirInsideLocked || cmdMentionsLockedDir) {
                return Optional.of(
                        formatSkillLockDenial(
                                SkillLockStatus.locked(dirName, "", ""), "shell mutation"));
            }
        }
        return Optional.empty();
    }

    private Path resolveEffectiveWorkingDir(Path projectRoot, String workingDirectory) {
        if (workingDirectory != null && !workingDirectory.isBlank()) {
            try {
                Path parsed = Path.of(FileNameUtils.expandUserHome(workingDirectory.trim()));
                Path abs =
                        parsed.isAbsolute() || projectRoot == null
                                ? parsed.toAbsolutePath().normalize()
                                : projectRoot.resolve(parsed).toAbsolutePath().normalize();
                return resolveRealPathSafe(abs);
            } catch (InvalidPathException ignored) {
                return null;
            }
        }
        return projectRoot != null
                ? resolveRealPathSafe(projectRoot.toAbsolutePath().normalize())
                : null;
    }

    /**
     * Formats an actionable guardrail refusal message so the Agent knows to propose a separate
     * draft instead of retrying or bypassing the lock.
     */
    public String formatSkillLockDenial(SkillLockStatus status, String action) {
        String name = status != null ? status.skillName() : "unknown";
        String reasonSuffix =
                status != null && !status.lockReason().isBlank()
                        ? " (reason: " + status.lockReason() + ")"
                        : "";
        return "Skill '"
                + name
                + "' is LOCKED by the user"
                + reasonSuffix
                + ". Autonomous "
                + action
                + " is blocked by the human-control guardrail. Do NOT attempt to bypass this via"
                + " write_file, edit_file, delete_file, or shell commands. Instead, either propose"
                + " a forked skill named '"
                + name
                + "-proposed' via skill_manage(action=\"create\", ...) or describe your suggested"
                + " improvements to the user in your response.";
    }

    /**
     * Logs a blocked mutation attempt and appends a forensic {@code BLOCKED_LOCKED} record to
     * {@link SkillAuditLog}.
     */
    public void recordBlockedAttempt(
            String agentId,
            String actor,
            String target,
            String action,
            String reason,
            SkillAuditLog optionalAuditLog) {
        String effectiveActor = actor == null || actor.isBlank() ? "agent" : actor;
        String effectiveTarget = target == null ? "" : target;
        String effectiveReason = reason == null ? "" : reason;
        LOGGER.log(
                Level.WARNING,
                "Skill lock guardrail blocked mutation: agent={0}, actor={1}, target={2},"
                        + " action={3}, reason={4}",
                new Object[] {agentId, effectiveActor, effectiveTarget, action, effectiveReason});
        try {
            SkillAuditLog auditLog = optionalAuditLog;
            if (auditLog == null && agentId != null && !agentId.isBlank()) {
                Path workspace = appContext.workspaceFor(agentId).toAbsolutePath().normalize();
                LocalFilesystem fs = new LocalFilesystem(workspace);
                WorkspaceManager wsManager = new WorkspaceManager(workspace, fs);
                auditLog = new SkillAuditLog(fs, wsManager);
            }
            if (auditLog != null) {
                Map<String, Object> extra = new LinkedHashMap<>();
                extra.put("action", action == null ? "" : action);
                if (!effectiveReason.isBlank()) {
                    extra.put("reason", effectiveReason);
                }
                auditLog.append(
                        new SkillAuditLog.Entry(
                                Instant.now(),
                                effectiveActor,
                                "guardrail_block",
                                effectiveTarget,
                                "BLOCKED_LOCKED",
                                null,
                                null,
                                null,
                                null,
                                extra));
            }
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to append guardrail_block audit entry", e);
        }
    }

    /**
     * Resolves symlinks for both existing paths and not-yet-created paths by canonicalizing the
     * nearest existing ancestor and re-appending remaining relative segments.
     */
    private static Path resolveRealPathSafe(Path path) {
        Path normalized = path.toAbsolutePath().normalize();
        try {
            if (Files.exists(normalized)) {
                return normalized.toRealPath();
            }
        } catch (IOException ignored) {
            return normalized;
        }
        List<Path> suffix = new ArrayList<>();
        Path cursor = normalized;
        while (cursor != null && !Files.exists(cursor)) {
            Path fileName = cursor.getFileName();
            if (fileName != null) {
                suffix.add(0, fileName);
            }
            cursor = cursor.getParent();
        }
        if (cursor == null) {
            return normalized;
        }
        try {
            Path realAncestor = cursor.toRealPath();
            for (Path part : suffix) {
                realAncestor = realAncestor.resolve(part);
            }
            return realAncestor.normalize();
        } catch (IOException ignored) {
            return normalized;
        }
    }
}
