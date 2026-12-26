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
package ai.emailclaw.emailclaw.service;

import ai.emailclaw.emailclaw.model.GlobalConfig;
import ai.emailclaw.emailclaw.model.SkillInfo;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import io.agentscope.harness.agent.filesystem.local.LocalFilesystem;
import io.agentscope.harness.agent.skill.curator.SkillAuditLog;
import io.agentscope.harness.agent.skill.curator.SkillUsageRecord;
import io.agentscope.harness.agent.skill.curator.SkillUsageStore;
import io.agentscope.harness.agent.workspace.WorkspaceManager;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Instant;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.logging.Level;
import java.util.logging.Logger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;
import tools.jackson.databind.ObjectMapper;

/**
 * Skill management service.
 *
 * <p>Responsible for workspace/skill pool scanning, creation, and directory import copying.
 */
public class SkillService {
    private static final Logger LOGGER = Logger.getLogger(SkillService.class.getName());
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String META_FILE = ".emailclaw-skill.json";
    private static final Pattern BUILTIN_VARIANT_PATTERN = Pattern.compile("^(.+)-(en|zh)$");
    private final AppContext repository;

    public SkillService(AppContext repository) {
        this.repository = repository;
        LOGGER.info(
                "SkillService initialized, skill pool root directory: "
                        + repository.paths().skillsPoolRoot);
    }

    public List<SkillInfo> listWorkspaceSkills(String agentId) {
        LOGGER.log(Level.INFO, "Skill call start: scan workspace skills, agent={0}", agentId);
        Path skillsRoot = repository.skillsForWorkspace(agentId);
        List<SkillInfo> activeSkills = listSkillsFromDir(skillsRoot, false);

        Path workspace = repository.workspaceFor(agentId);
        LocalFilesystem fs = new LocalFilesystem(workspace);
        SkillUsageStore usageStore = new SkillUsageStore(fs);
        Map<String, SkillUsageRecord> usageMap = usageStore.load();

        Map<String, SkillInfo> combined = new LinkedHashMap<>();
        for (SkillInfo s : activeSkills) {
            combined.put(s.name(), enrichSkillWithUsage(s, usageMap.get(s.name())));
        }

        // Also scan skills/.archive/ for archived skills so they can be viewed in SkillsView
        Path archiveRoot = skillsRoot.resolve(".archive");
        if (Files.isDirectory(archiveRoot)) {
            try (Stream<Path> stream = Files.list(archiveRoot)) {
                stream.filter(Files::isDirectory)
                        .forEach(
                                dir -> {
                                    SkillInfo info = readSkillInfo(dir, false);
                                    if (info != null) {
                                        String name = info.name();
                                        if (!combined.containsKey(name)) {
                                            SkillUsageRecord rec = usageMap.get(name);
                                            SkillInfo enriched =
                                                    new SkillInfo(
                                                            name,
                                                            info.title(),
                                                            info.description(),
                                                            info.content(),
                                                            "archived",
                                                            info.installedFrom(),
                                                            info.storageName(),
                                                            info.builtIn(),
                                                            false,
                                                            info.updatedAt(),
                                                            info.channels(),
                                                            info.tags(),
                                                            info.config(),
                                                            "ARCHIVED",
                                                            rec != null ? (int) rec.useCount() : 0,
                                                            rec != null ? (int) rec.viewCount() : 0,
                                                            rec != null
                                                                    ? (int) rec.patchCount()
                                                                    : 0,
                                                            rec != null && rec.lastUsedAt() != null
                                                                    ? rec.lastUsedAt().toString()
                                                                    : "",
                                                            false,
                                                            "",
                                                            "");
                                            combined.put(name, enriched);
                                        }
                                    }
                                });
            } catch (IOException ignored) {
            }
        }

        List<SkillInfo> result = new ArrayList<>(combined.values());
        result.sort(Comparator.comparing(SkillInfo::name));
        return result;
    }

    private SkillInfo enrichSkillWithUsage(SkillInfo info, SkillUsageRecord rec) {
        if (rec == null) {
            return new SkillInfo(
                    info.name(),
                    info.title(),
                    info.description(),
                    info.content(),
                    info.source(),
                    info.installedFrom(),
                    info.storageName(),
                    info.builtIn(),
                    info.enabled(),
                    info.updatedAt(),
                    info.channels(),
                    info.tags(),
                    info.config(),
                    info.enabled() ? "ACTIVE" : "",
                    0,
                    0,
                    0,
                    "",
                    info.locked(),
                    info.lockedAt(),
                    info.lockReason());
        }
        String state = rec.state() != null ? rec.state().name() : (info.enabled() ? "ACTIVE" : "");
        boolean enabled = info.enabled();
        boolean locked = info.locked() || rec.pinned();
        if ("ARCHIVED".equalsIgnoreCase(state)) {
            enabled = false;
            locked = false;
        }
        return new SkillInfo(
                info.name(),
                info.title(),
                info.description(),
                info.content(),
                info.source(),
                info.installedFrom(),
                info.storageName(),
                info.builtIn(),
                enabled,
                info.updatedAt(),
                info.channels(),
                info.tags(),
                info.config(),
                state,
                (int) rec.useCount(),
                (int) rec.viewCount(),
                (int) rec.patchCount(),
                rec.lastUsedAt() != null ? rec.lastUsedAt().toString() : "",
                locked,
                info.lockedAt(),
                info.lockReason());
    }

    public List<SkillInfo> listSkillPool() {
        List<Path> roots = collectSkillPoolRoots();
        Map<String, SkillInfo> grouped = new LinkedHashMap<>();
        for (Path root : roots) {
            if (!Files.isDirectory(root)) {
                continue;
            }
            try (Stream<Path> stream = Files.list(root)) {
                stream.filter(Files::isDirectory)
                        .forEach(
                                dir -> {
                                    SkillInfo info = readSkillInfo(dir, true);
                                    if (info == null) {
                                        return;
                                    }
                                    SkillInfo existing = grouped.get(info.name());
                                    if (existing == null
                                            || shouldReplaceGroupedSkill(existing, info)) {
                                        grouped.put(info.name(), info);
                                    }
                                });
            } catch (IOException ignored) {
            }
        }
        List<SkillInfo> result = new ArrayList<>(grouped.values());
        result.sort(Comparator.comparing(s -> s.name()));
        return result;
    }

    private List<Path> collectSkillPoolRoots() {
        List<Path> roots = new ArrayList<>();
        roots.add(repository.paths().skillsPoolRoot);
        try {
            GlobalConfig config = repository.loadGlobalConfig();
            if (config != null && config.getSkillPoolPaths() != null) {
                for (String path : config.getSkillPoolPaths()) {
                    if (path == null || path.isBlank()) {
                        continue;
                    }
                    String expanded = FileNameUtils.expandUserHome(path.trim());
                    Path extra = Paths.get(expanded);
                    if (!extra.isAbsolute()) {
                        extra = repository.paths().root.resolve(extra).normalize();
                    }
                    if (!roots.contains(extra)) {
                        roots.add(extra);
                    }
                }
            }
        } catch (Exception ignored) {
        }
        return roots;
    }

    public SkillInfo createSkill(String agentId, String skillName, String content) {
        Path dir = repository.skillsForWorkspace(agentId).resolve(skillName);
        try {
            Files.createDirectories(dir);
            Files.writeString(dir.resolve("SKILL.md"), content);
            LOGGER.log(
                    Level.INFO,
                    "Created Skill successfully: agent={0}, skill={1}",
                    new Object[] {agentId, skillName});
        } catch (IOException e) {
            throw new RuntimeException("Failed to create skill", e);
        }
        SkillInfo info =
                new SkillInfo(
                        skillName,
                        skillName,
                        "",
                        "",
                        "",
                        "",
                        skillName,
                        false,
                        true,
                        LocalDateTime.now().toString(),
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new LinkedHashMap<>());
        return info;
    }

    public void saveSkill(String agentId, String oldName, SkillInfo updated) {
        // The workspace may still retain historical "xxx-en/xxx-zh" directories; parse the real
        // directory first when saving,
        // then uniformly write back the normalized directory name, avoiding the UI seeing multiple
        // language variants of the same built-in Skill.
        Path oldDir = resolveSkillDir(repository.skillsForWorkspace(agentId), oldName);
        if (!Files.isDirectory(oldDir)) {
            throw new IllegalArgumentException("Skill not found: " + oldName);
        }
        SkillInfo previous = readSkillInfo(oldDir, false);
        String newName = normalizeSkillName(updated.name());
        if (newName == null || newName.isBlank()) {
            throw new IllegalArgumentException("Skill name is required");
        }
        Path skillsRoot = repository.skillsForWorkspace(agentId);
        Path newDir = skillsRoot.resolve(newName).normalize();
        if (!newDir.startsWith(skillsRoot)) {
            throw new IllegalArgumentException("Invalid skill name: " + newName);
        }
        try {
            if (!oldDir.equals(newDir)) {
                if (Files.exists(newDir)) {
                    throw new IllegalArgumentException("Skill already exists: " + newName);
                }
                Files.createDirectories(newDir.getParent());
                Files.move(oldDir, newDir);
            }
            String content = updated.content() == null ? "" : updated.content();
            Files.writeString(newDir.resolve("SKILL.md"), content);
            boolean locked = updated.locked();
            String lockedAt = "";
            String lockReason = "";
            String lockedContentSha256 = "";
            if (locked) {
                if (updated.lockedAt() != null && !updated.lockedAt().isBlank()) {
                    lockedAt = updated.lockedAt().trim();
                } else if (previous != null
                        && previous.lockedAt() != null
                        && !previous.lockedAt().isBlank()) {
                    lockedAt = previous.lockedAt().trim();
                } else {
                    lockedAt = Instant.now().toString();
                }
                lockReason = updated.lockReason() == null ? "" : updated.lockReason().trim();
                lockedContentSha256 = sha256Hex(content);
            }
            writeMeta(
                    newDir,
                    updated.enabled(),
                    updated.channels(),
                    updated.tags(),
                    updated.config(),
                    updated.source(),
                    updated.installedFrom(),
                    locked,
                    lockedAt,
                    lockReason,
                    lockedContentSha256);

            String canonicalOldName = canonicalSkillName(oldName);
            String canonicalNewName = canonicalSkillName(newName);
            Path workspace = repository.workspaceFor(agentId);
            SkillUsageStore usageStore = new SkillUsageStore(new LocalFilesystem(workspace));
            syncUsageStoreAfterSave(usageStore, canonicalOldName, canonicalNewName, locked);
            LOGGER.log(
                    Level.INFO,
                    "Saved Skill successfully: agent={0}, old={1}, new={2}, locked={3}",
                    new Object[] {agentId, oldName, newName, locked});
        } catch (IOException e) {
            throw new RuntimeException("Failed to save skill", e);
        }
    }

    private void syncUsageStoreAfterSave(
            SkillUsageStore usageStore, String oldName, String newName, boolean locked) {
        if (!oldName.equals(newName)) {
            SkillUsageRecord oldRec = usageStore.get(oldName).orElse(null);
            if (oldRec != null) {
                Map<String, SkillUsageRecord> all = new LinkedHashMap<>(usageStore.load());
                SkillUsageRecord.State targetState =
                        (locked && oldRec.state() == SkillUsageRecord.State.STALE)
                                ? SkillUsageRecord.State.ACTIVE
                                : oldRec.state();
                all.put(
                        newName,
                        new SkillUsageRecord(
                                oldRec.createdBy(),
                                oldRec.useCount(),
                                oldRec.viewCount(),
                                oldRec.patchCount(),
                                oldRec.lastUsedAt(),
                                oldRec.lastViewedAt(),
                                oldRec.lastPatchedAt(),
                                oldRec.createdAt(),
                                targetState,
                                locked,
                                oldRec.archivedAt(),
                                oldRec.promotedAt(),
                                oldRec.promotedBy(),
                                oldRec.sourceSessionId(),
                                oldRec.environments()));
                all.remove(oldName);
                usageStore.save(all);
                return;
            }
            usageStore.setPinned(newName, locked);
            usageStore.forget(oldName);
            return;
        }
        usageStore.setPinned(newName, locked);
        if (locked) {
            usageStore
                    .get(newName)
                    .filter(rec -> rec.state() == SkillUsageRecord.State.STALE)
                    .ifPresent(rec -> usageStore.setState(newName, SkillUsageRecord.State.ACTIVE));
        }
    }

    public void deleteSkill(String agentId, String skillName) {
        // Clean up active skill directories and any archived directories in .archive/
        Path skillsRoot = repository.skillsForWorkspace(agentId);
        List<Path> skillDirs = resolveSkillDirs(skillsRoot, skillName);
        if (skillDirs.isEmpty()) {
            Path archiveDir = skillsRoot.resolve(".archive");
            if (Files.isDirectory(archiveDir)) {
                try (Stream<Path> stream = Files.list(archiveDir)) {
                    stream.filter(Files::isDirectory)
                            .filter(
                                    p ->
                                            p.getFileName().toString().startsWith(skillName + "-")
                                                    || p.getFileName().toString().equals(skillName))
                            .forEach(this::deleteDir);
                } catch (IOException ignored) {
                }
            }
        } else {
            skillDirs.forEach(this::deleteDir);
        }
        Path workspace = repository.workspaceFor(agentId);
        LocalFilesystem fs = new LocalFilesystem(workspace);
        SkillUsageStore usageStore = new SkillUsageStore(fs);
        usageStore.forget(skillName);
        LOGGER.log(
                Level.INFO,
                "Deleted Skill successfully: agent={0}, skill={1}",
                new Object[] {agentId, skillName});
    }

    public void importSkillDirToWorkspace(String agentId, Path fromDir) {
        Path target = repository.skillsForWorkspace(agentId).resolve(fromDir.getFileName());
        copyDir(fromDir, target);
        LOGGER.log(
                Level.INFO,
                "Imported Skill to workspace: agent={0}, source={1}",
                new Object[] {agentId, fromDir});
    }

    public void importSkillToPool(Path fromDir) {
        Path target = repository.paths().skillsPoolRoot.resolve(fromDir.getFileName());
        copyDir(fromDir, target);
    }

    public void importSkillZip(String agentId, Path zipFile) {
        Path target = repository.skillsForWorkspace(agentId);
        try (ZipInputStream zis = new ZipInputStream(Files.newInputStream(zipFile))) {
            ZipEntry entry;
            while ((entry = zis.getNextEntry()) != null) {
                Path out = target.resolve(entry.getName()).normalize();
                if (!out.startsWith(target)) {
                    throw new IOException("Zip entry escapes target directory: " + entry.getName());
                }
                if (entry.isDirectory()) {
                    Files.createDirectories(out);
                } else {
                    Files.createDirectories(out.getParent());
                    Files.copy(zis, out, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                }
                zis.closeEntry();
            }
        } catch (IOException e) {
            throw new RuntimeException("Failed to import skill ZIP", e);
        }
        LOGGER.log(Level.INFO, "Imported skills from zip: {0}", zipFile);
    }

    public void setSkillEnabled(String agentId, String skillName, boolean enabled) {
        Path skillsRoot = repository.skillsForWorkspace(agentId);
        Path skillDir = resolveSkillDir(skillsRoot, skillName);
        if (!Files.isDirectory(skillDir)) {
            // If the skill was archived in .archive/, restore it to the live skills/ directory
            Path archiveDir = skillsRoot.resolve(".archive");
            if (Files.isDirectory(archiveDir)) {
                try (Stream<Path> stream = Files.list(archiveDir)) {
                    Path archivedMatch =
                            stream.filter(Files::isDirectory)
                                    .filter(
                                            p ->
                                                    p.getFileName()
                                                                    .toString()
                                                                    .startsWith(skillName + "-")
                                                            || p.getFileName()
                                                                    .toString()
                                                                    .equals(skillName))
                                    .findFirst()
                                    .orElse(null);
                    if (archivedMatch != null) {
                        Path restoredDir = skillsRoot.resolve(skillName);
                        Files.move(archivedMatch, restoredDir);
                        skillDir = restoredDir;
                    }
                } catch (IOException ignored) {
                }
            }
        }
        if (!Files.isDirectory(skillDir)) {
            throw new IllegalArgumentException("Skill not found: " + skillName);
        }
        SkillInfo current = readSkillInfo(skillDir, false);
        String lockedSha =
                current.locked()
                        ? sha256Hex(current.content() == null ? "" : current.content())
                        : "";
        writeMeta(
                skillDir,
                enabled,
                current.channels(),
                current.tags(),
                current.config(),
                current.source(),
                current.installedFrom(),
                current.locked(),
                current.lockedAt(),
                current.lockReason(),
                lockedSha);
        if (enabled) {
            Path workspace = repository.workspaceFor(agentId);
            LocalFilesystem fs = new LocalFilesystem(workspace);
            SkillUsageStore usageStore = new SkillUsageStore(fs);
            usageStore.setState(skillName, SkillUsageRecord.State.ACTIVE);
        }
    }

    /**
     * Locks or unlocks a workspace skill without a reason string.
     *
     * @param agentId agent identifier
     * @param skillName canonical or directory skill name
     * @param locked {@code true} to block autonomous Agent modifications, {@code false} to allow
     */
    public void setSkillLocked(String agentId, String skillName, boolean locked) {
        setSkillLocked(agentId, skillName, locked, "");
    }

    /**
     * Locks or unlocks a workspace skill as an explicit human-control action.
     *
     * <p>Persists the authoritative lock flag in {@code .emailclaw-skill.json}, mirrors it to
     * {@link SkillUsageStore#setPinned(String, boolean)}, reactivates {@code STALE} skills when
     * locked, and records an entry in {@link SkillAuditLog}.
     *
     * @param agentId agent identifier
     * @param skillName canonical or directory skill name
     * @param locked {@code true} to lock, {@code false} to unlock
     * @param reason optional human-provided reason stored when locking
     */
    public void setSkillLocked(String agentId, String skillName, boolean locked, String reason) {
        if (skillName == null || skillName.isBlank()) {
            throw new IllegalArgumentException("Skill name is required");
        }
        Path skillsRoot = repository.skillsForWorkspace(agentId);
        Path skillDir = resolveSkillDir(skillsRoot, skillName.trim());
        if (!Files.isDirectory(skillDir)) {
            throw new IllegalArgumentException(
                    "Skill not found (restore archived skills before locking): " + skillName);
        }
        SkillInfo current = readSkillInfo(skillDir, false);
        if (current == null) {
            throw new IllegalArgumentException("Skill SKILL.md missing: " + skillName);
        }
        String canonicalName = current.name();
        String lockedAt = locked ? Instant.now().toString() : "";
        String cleanReason = locked && reason != null ? reason.trim() : "";
        String contentSha =
                locked ? sha256Hex(current.content() == null ? "" : current.content()) : "";

        writeMeta(
                skillDir,
                current.enabled(),
                current.channels(),
                current.tags(),
                current.config(),
                current.source(),
                current.installedFrom(),
                locked,
                lockedAt,
                cleanReason,
                contentSha);

        Path workspace = repository.workspaceFor(agentId);
        LocalFilesystem fs = new LocalFilesystem(workspace);
        SkillUsageStore usageStore = new SkillUsageStore(fs);
        usageStore.setPinned(canonicalName, locked);
        if (locked) {
            usageStore
                    .get(canonicalName)
                    .filter(rec -> rec.state() == SkillUsageRecord.State.STALE)
                    .ifPresent(
                            rec ->
                                    usageStore.setState(
                                            canonicalName, SkillUsageRecord.State.ACTIVE));
        }

        WorkspaceManager wsManager = new WorkspaceManager(workspace, fs);
        SkillAuditLog auditLog = new SkillAuditLog(fs, wsManager);
        Map<String, Object> extra = new LinkedHashMap<>();
        if (!cleanReason.isBlank()) {
            extra.put("reason", cleanReason);
        }
        auditLog.append(
                new SkillAuditLog.Entry(
                        Instant.now(),
                        "user",
                        locked ? "lock" : "unlock",
                        canonicalName,
                        locked ? "LOCKED" : "UNLOCKED",
                        null,
                        null,
                        locked ? contentSha : null,
                        null,
                        extra.isEmpty() ? null : extra));

        LOGGER.log(
                Level.INFO,
                "Updated skill lock state: agent={0}, skill={1}, locked={2}, reason={3}",
                new Object[] {agentId, canonicalName, locked, cleanReason});
    }

    /**
     * Batch-locks or unlocks multiple skills, collecting per-skill error messages without aborting
     * the remaining items.
     */
    public Map<String, String> setSkillsLocked(
            String agentId, List<String> skillNames, boolean locked) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (String skillName : skillNames) {
            try {
                setSkillLocked(agentId, skillName, locked);
            } catch (Exception e) {
                errors.put(skillName, e.getMessage());
            }
        }
        return errors;
    }

    /**
     * Performs a real-time fail-closed lock check against disk metadata and {@link SkillUsageStore}.
     *
     * <p>Returns {@code true} if either {@code .emailclaw-skill.json} has {@code locked=true} or
     * {@code skills/.usage.json} has {@code pinned=true}.
     */
    public boolean isSkillLocked(String agentId, String skillName) {
        if (skillName == null || skillName.isBlank()) {
            return false;
        }
        String trimmed = skillName.trim();
        String canonicalName = canonicalSkillName(trimmed);
        Path skillsRoot = repository.skillsForWorkspace(agentId).toAbsolutePath().normalize();

        List<Path> candidateDirs = new ArrayList<>(resolveSkillDirs(skillsRoot, canonicalName));
        Path exact = skillsRoot.resolve(trimmed).normalize();
        if (exact.startsWith(skillsRoot)
                && Files.isDirectory(exact)
                && !candidateDirs.contains(exact)) {
            candidateDirs.add(exact);
        }
        for (Path dir : candidateDirs) {
            if (isMetaFileLocked(dir)) {
                return true;
            }
        }

        Path workspace = repository.workspaceFor(agentId);
        SkillUsageStore usageStore = new SkillUsageStore(new LocalFilesystem(workspace));
        if (usageStore.get(canonicalName).map(SkillUsageRecord::pinned).orElse(false)) {
            return true;
        }
        return !trimmed.equals(canonicalName)
                && usageStore.get(trimmed).map(SkillUsageRecord::pinned).orElse(false);
    }

    /**
     * Looks up a single live workspace skill with enriched usage and lock state without scanning
     * unrelated skills.
     */
    public Optional<SkillInfo> findWorkspaceSkillMeta(String agentId, String skillName) {
        if (skillName == null || skillName.isBlank()) {
            return Optional.empty();
        }
        String trimmed = skillName.trim();
        String canonicalName = canonicalSkillName(trimmed);
        Path skillsRoot = repository.skillsForWorkspace(agentId).toAbsolutePath().normalize();
        Path dir = resolveSkillDir(skillsRoot, canonicalName);
        if (!dir.startsWith(skillsRoot) || !Files.isDirectory(dir)) {
            dir = skillsRoot.resolve(trimmed).normalize();
        }
        SkillInfo info =
                dir.startsWith(skillsRoot) && Files.isDirectory(dir)
                        ? readSkillInfo(dir, false)
                        : null;
        if (info == null) {
            return Optional.empty();
        }
        Path workspace = repository.workspaceFor(agentId);
        SkillUsageStore usageStore = new SkillUsageStore(new LocalFilesystem(workspace));
        SkillUsageRecord rec =
                usageStore.get(info.name()).orElseGet(() -> usageStore.get(trimmed).orElse(null));
        return Optional.of(enrichSkillWithUsage(info, rec));
    }

    /**
     * Returns all non-archived workspace skills that are currently locked, sorted by name.
     */
    public List<SkillInfo> listLockedSkills(String agentId) {
        return listWorkspaceSkills(agentId).stream()
                .filter(s -> s.locked() && !"ARCHIVED".equalsIgnoreCase(s.lifecycleState()))
                .toList();
    }

    /**
     * Resolves all normalized absolute directory paths under {@code skills/} (including {@code
     * -en}/{@code -zh} variants) belonging to currently locked skills.
     */
    public List<Path> resolveLockedSkillDirs(String agentId) {
        Path skillsRoot = repository.skillsForWorkspace(agentId).toAbsolutePath().normalize();
        if (!Files.isDirectory(skillsRoot)) {
            return List.of();
        }
        Path workspace = repository.workspaceFor(agentId);
        Map<String, SkillUsageRecord> usageMap =
                new SkillUsageStore(new LocalFilesystem(workspace)).load();
        List<Path> lockedDirs = new ArrayList<>();
        try (Stream<Path> stream = Files.list(skillsRoot)) {
            stream.filter(Files::isDirectory)
                    .forEach(
                            dir -> {
                                String dirName = dir.getFileName().toString();
                                if (dirName.startsWith(".") || dirName.startsWith("_")) {
                                    return;
                                }
                                String canonical = canonicalSkillName(dirName);
                                SkillInfo info = readSkillInfo(dir, false);
                                String effectiveName = info != null ? info.name() : canonical;
                                boolean metaLocked =
                                        (info != null && info.locked()) || isMetaFileLocked(dir);
                                boolean usagePinned =
                                        Optional.ofNullable(usageMap.get(effectiveName))
                                                        .map(SkillUsageRecord::pinned)
                                                        .orElse(false)
                                                || Optional.ofNullable(usageMap.get(dirName))
                                                        .map(SkillUsageRecord::pinned)
                                                        .orElse(false);
                                if (metaLocked || usagePinned) {
                                    lockedDirs.add(dir.toAbsolutePath().normalize());
                                }
                            });
        } catch (IOException e) {
            LOGGER.log(Level.FINE, "Failed to scan locked skill directories for " + agentId, e);
        }
        return lockedDirs;
    }

    /**
     * Mirrors all {@code .emailclaw-skill.json} lock flags into {@link SkillUsageStore#setPinned}
     * before background Curator passes run so Phase-1 transitions never touch locked skills.
     */
    public void syncLockedStateToUsageStore(String agentId, SkillUsageStore usageStore) {
        if (usageStore == null) {
            return;
        }
        Path skillsRoot = repository.skillsForWorkspace(agentId).toAbsolutePath().normalize();
        if (!Files.isDirectory(skillsRoot)) {
            return;
        }
        for (SkillInfo skill : listSkillsFromDir(skillsRoot, false)) {
            if (!skill.locked()) {
                continue;
            }
            boolean alreadyPinned =
                    usageStore.get(skill.name()).map(SkillUsageRecord::pinned).orElse(false);
            if (!alreadyPinned) {
                usageStore.setPinned(skill.name(), true);
                LOGGER.log(
                        Level.INFO,
                        "Synced lock flag to SkillUsageStore.pinned=true: agent={0}, skill={1}",
                        new Object[] {agentId, skill.name()});
            }
        }
    }

    public Map<String, String> setSkillsEnabled(
            String agentId, List<String> skillNames, boolean enabled) {
        Map<String, String> errors = new LinkedHashMap<>();
        for (String skillName : skillNames) {
            try {
                setSkillEnabled(agentId, skillName, enabled);
            } catch (Exception e) {
                errors.put(skillName, e.getMessage());
            }
        }
        return errors;
    }

    public void applySkillSelections(String agentId, List<String> desiredSkills) {
        // 1. Get pool skills so we can find paths to import
        java.util.Map<String, Path> poolPaths = new java.util.HashMap<>();
        for (Path root : collectSkillPoolRoots()) {
            if (!Files.isDirectory(root)) continue;
            try (Stream<Path> stream = Files.list(root)) {
                stream.filter(Files::isDirectory)
                        .forEach(
                                dir -> {
                                    String name = canonicalSkillName(dir.getFileName().toString());
                                    poolPaths.putIfAbsent(name, dir);
                                });
            } catch (IOException ignored) {
            }
        }

        // 2. Ensure ALL pool skills are imported
        for (java.util.Map.Entry<String, Path> entry : poolPaths.entrySet()) {
            String skillName = entry.getKey();
            Path poolDir = entry.getValue();
            Path workspaceSkillDir =
                    resolveSkillDir(repository.skillsForWorkspace(agentId), skillName);
            if (!Files.isDirectory(workspaceSkillDir)) {
                importSkillDirToWorkspace(agentId, poolDir);
            }
        }

        // 3. Set enabled state for all workspace skills
        List<SkillInfo> workspaceSkills = listWorkspaceSkills(agentId);
        for (SkillInfo wsSkill : workspaceSkills) {
            boolean shouldBeEnabled = desiredSkills.contains(wsSkill.name());
            if (wsSkill.enabled() != shouldBeEnabled) {
                setSkillEnabled(agentId, wsSkill.name(), shouldBeEnabled);
            }
        }
    }

    private List<SkillInfo> listSkillsFromDir(Path root, boolean builtIn) {
        List<SkillInfo> result = new ArrayList<>();
        if (!Files.exists(root)) {
            return result;
        }
        Map<String, SkillInfo> grouped = new LinkedHashMap<>();
        try (Stream<Path> stream = Files.list(root)) {
            stream.filter(Files::isDirectory)
                    .forEach(
                            dir -> {
                                SkillInfo info = readSkillInfo(dir, builtIn);
                                if (info == null) {
                                    return;
                                }
                                SkillInfo old = grouped.get(info.name());
                                if (old == null || shouldReplaceGroupedSkill(old, info)) {
                                    grouped.put(info.name(), info);
                                }
                            });
        } catch (IOException ignored) {
        }
        result.addAll(grouped.values());
        result.sort(Comparator.comparing(s -> s.name()));
        return result;
    }

    private SkillInfo readSkillInfo(Path dir, boolean builtInRoot) {
        // Emailclaw uses SKILL.md as the content source, additional enabled state, tags, and
        // configuration are saved in a lightweight metadata file.
        Path skillMd = dir.resolve("SKILL.md");
        if (!Files.exists(skillMd)) {
            return null;
        }
        String storageName = dir.getFileName().toString();
        String name = canonicalSkillName(storageName);
        Path parent = dir.getParent();
        boolean isArchivedDir =
                parent != null && ".archive".equals(parent.getFileName().toString());
        boolean builtIn = !isArchivedDir && (builtInRoot || !storageName.equals(name));
        String source = isArchivedDir ? "archived" : (builtIn ? "builtin" : "customized");
        String content = "";
        String description = "";
        String updatedAt = "";
        try {
            content = Files.readString(skillMd);
            Map<String, String> frontmatter = parseFrontmatter(content);
            String fmName = frontmatter.get("name");
            if (fmName != null && !fmName.isBlank()) {
                name = canonicalSkillName(fmName.trim());
            } else if (isArchivedDir) {
                name = storageName.replaceFirst("-\\d{14}$", "");
            }
            description = frontmatter.getOrDefault("description", firstMeaningfulLine(content));
            updatedAt = Files.getLastModifiedTime(skillMd).toString();
        } catch (IOException ignored) {
        }
        SkillInfo info =
                new SkillInfo(
                        name,
                        name,
                        description,
                        content,
                        source,
                        "",
                        storageName,
                        builtIn,
                        !isArchivedDir,
                        updatedAt,
                        new ArrayList<>(),
                        new ArrayList<>(),
                        new LinkedHashMap<>());
        Path meta = dir.resolve(META_FILE);
        if (Files.exists(meta)) {
            try {
                info = applyMeta(info, JSON.readValue(meta.toFile(), Map.class));
            } catch (Exception ignored) {
            }
        }
        if (isArchivedDir) {
            info =
                    new SkillInfo(
                            info.name(),
                            info.title(),
                            info.description(),
                            info.content(),
                            info.source(),
                            info.installedFrom(),
                            info.storageName(),
                            info.builtIn(),
                            false,
                            info.updatedAt(),
                            info.channels(),
                            info.tags(),
                            info.config(),
                            "ARCHIVED",
                            info.useCount(),
                            info.viewCount(),
                            info.patchCount(),
                            info.lastUsedAt(),
                            false,
                            "",
                            "");
        }
        return info;
    }

    private SkillInfo applyMeta(SkillInfo info, Map<?, ?> payload) {
        // Jackson deserializes to primitive Map/List; here we centrally do type narrowing to
        // prevent the UI layer from processing non-string keys.
        String name = info.name();
        String title = info.title();
        String description = info.description();
        String content = info.content();
        String source = info.source();
        String installedFrom = info.installedFrom();
        String storageName = info.storageName();
        boolean builtIn = info.builtIn();
        boolean enabled = info.enabled();
        String updatedAt = info.updatedAt();
        List<String> channels = info.channels();
        List<String> tags = info.tags();
        Map<String, Object> config = info.config();
        boolean locked = info.locked();
        String lockedAt = info.lockedAt();
        String lockReason = info.lockReason();

        Object enabledObj = payload.get("enabled");
        if (enabledObj instanceof Boolean b) {
            enabled = b;
        }
        Object tagsObj = payload.get("tags");
        if (tagsObj instanceof List<?> t) {
            tags = t.stream().map(String::valueOf).toList();
        }
        Object channelsObj = payload.get("channels");
        if (channelsObj instanceof List<?> c) {
            channels = c.stream().map(String::valueOf).toList();
        }
        Object configObj = payload.get("config");
        if (configObj instanceof Map<?, ?> cfg) {
            Map<String, Object> typedConfig = new LinkedHashMap<>();
            cfg.forEach((key, value) -> typedConfig.put(String.valueOf(key), value));
            config = typedConfig;
        }
        Object sourceObj = payload.get("source");
        if (sourceObj instanceof String s && !s.isBlank()) {
            source = s;
            builtIn = "builtin".equals(s) || s.startsWith("builtin:");
        }
        Object installedFromObj = payload.get("installedFrom");
        if (installedFromObj instanceof String ifr) {
            installedFrom = ifr;
        }
        Object lockedObj = payload.get("locked");
        if (lockedObj instanceof Boolean b) {
            locked = b;
        }
        Object lockedAtObj = payload.get("lockedAt");
        if (lockedAtObj instanceof String s) {
            lockedAt = s;
        }
        Object lockReasonObj = payload.get("lockReason");
        if (lockReasonObj instanceof String s) {
            lockReason = s;
        }
        return new SkillInfo(
                name,
                title,
                description,
                content,
                source,
                installedFrom,
                storageName,
                builtIn,
                enabled,
                updatedAt,
                channels,
                tags,
                config,
                "",
                0,
                0,
                0,
                "",
                locked,
                locked ? lockedAt : "",
                locked ? lockReason : "");
    }

    private void writeMeta(
            Path skillDir,
            boolean enabled,
            List<String> channels,
            List<String> tags,
            Map<String, Object> config,
            String source,
            String installedFrom) {
        writeMeta(
                skillDir,
                enabled,
                channels,
                tags,
                config,
                source,
                installedFrom,
                false,
                "",
                "",
                "");
    }

    private void writeMeta(
            Path skillDir,
            boolean enabled,
            List<String> channels,
            List<String> tags,
            Map<String, Object> config,
            String source,
            String installedFrom,
            boolean locked,
            String lockedAt,
            String lockReason,
            String lockedContentSha256) {
        Map<String, Object> meta = new LinkedHashMap<>();
        meta.put("enabled", enabled);
        meta.put("locked", locked);
        if (locked) {
            if (lockedAt != null && !lockedAt.isBlank()) {
                meta.put("lockedAt", lockedAt);
            }
            meta.put("lockedBy", "user");
            if (lockReason != null && !lockReason.isBlank()) {
                meta.put("lockReason", lockReason);
            }
            if (lockedContentSha256 != null && !lockedContentSha256.isBlank()) {
                meta.put("lockedContentSha256", lockedContentSha256);
            }
        }
        meta.put("channels", channels == null || channels.isEmpty() ? List.of("all") : channels);
        meta.put("tags", tags == null ? List.of() : tags);
        meta.put("config", config == null ? Map.of() : config);
        if (source != null && !source.isBlank()) {
            meta.put("source", source);
        }
        if (installedFrom != null && !installedFrom.isBlank()) {
            meta.put("installedFrom", installedFrom);
        }
        meta.put("updatedAt", LocalDateTime.now().toString());
        JSON.writerWithDefaultPrettyPrinter()
                .writeValue(skillDir.resolve(META_FILE).toFile(), meta);
        LOGGER.info("META_FILE write successfully.");
    }

    private boolean isMetaFileLocked(Path skillDir) {
        Path meta = skillDir.resolve(META_FILE);
        if (!Files.isRegularFile(meta)) {
            return false;
        }
        try {
            Map<?, ?> payload = JSON.readValue(meta.toFile(), Map.class);
            Object lockedObj = payload.get("locked");
            return lockedObj instanceof Boolean b && b;
        } catch (Exception e) {
            LOGGER.log(Level.FINE, "Failed to parse meta lock flag for " + skillDir, e);
            return false;
        }
    }

    private static String sha256Hex(String content) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(content.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(hash);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 algorithm unavailable", e);
        }
    }

    private Path resolveSkillDir(Path root, String skillName) {
        Path exact = root.resolve(skillName).normalize();
        if (exact.startsWith(root) && Files.isDirectory(exact)) {
            return exact;
        }
        for (String suffix : List.of("-en", "-zh")) {
            Path candidate = root.resolve(skillName + suffix).normalize();
            if (candidate.startsWith(root) && Files.isDirectory(candidate)) {
                return candidate;
            }
        }
        return exact;
    }

    private List<Path> resolveSkillDirs(Path root, String skillName) {
        List<Path> result = new ArrayList<>();
        for (String candidateName : List.of(skillName, skillName + "-en", skillName + "-zh")) {
            Path candidate = root.resolve(candidateName).normalize();
            if (candidate.startsWith(root) && Files.isDirectory(candidate)) {
                result.add(candidate);
            }
        }
        return result;
    }

    private String canonicalSkillName(String name) {
        Matcher matcher = BUILTIN_VARIANT_PATTERN.matcher(name);
        return matcher.matches() ? matcher.group(1) : name;
    }

    private boolean shouldReplaceGroupedSkill(SkillInfo old, SkillInfo candidate) {
        // The same built-in Skill may exist in both en/zh resource directories simultaneously; the
        // list only shows one canonical entry.
        // If there is already a canonical directory, prioritize the canonical directory, otherwise
        // prioritize the Chinese variant, consistent with Emailclaw's language variant model.
        if (candidate.storageName().equals(candidate.name())) {
            return true;
        }
        if (old.storageName().equals(old.name())) {
            return false;
        }
        return candidate.storageName().endsWith("-zh") && !old.storageName().endsWith("-zh");
    }

    private Map<String, String> parseFrontmatter(String content) {
        Map<String, String> result = new LinkedHashMap<>();
        if (content == null || !content.startsWith("---")) {
            return result;
        }
        int end = content.indexOf("\n---", 3);
        if (end < 0) {
            return result;
        }
        String block = content.substring(3, end);
        for (String line : block.split("\\R")) {
            int colon = line.indexOf(':');
            if (colon > 0) {
                result.put(line.substring(0, colon).trim(), line.substring(colon + 1).trim());
            }
        }
        return result;
    }

    private String firstMeaningfulLine(String content) {
        if (content == null) {
            return "";
        }
        return content.lines()
                .map(String::trim)
                .filter(line -> !line.isBlank() && !line.equals("---") && !line.contains(":"))
                .findFirst()
                .orElse("");
    }

    private String normalizeSkillName(String name) {
        return FileNameUtils.sanitizeEnglishPathName(name);
    }

    private void copyDir(Path source, Path target) {
        try {
            Files.walk(source)
                    .forEach(
                            path -> {
                                Path rel = source.relativize(path);
                                Path out = target.resolve(rel.toString());
                                try {
                                    if (Files.isDirectory(path)) {
                                        Files.createDirectories(out);
                                    } else {
                                        Files.createDirectories(out.getParent());
                                        Files.copy(
                                                path,
                                                out,
                                                java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                                    }
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to copy skill", e);
        }
    }

    private void deleteDir(Path dir) {
        try (Stream<Path> stream = Files.walk(dir)) {
            stream.sorted(Comparator.reverseOrder())
                    .forEach(
                            path -> {
                                try {
                                    Files.deleteIfExists(path);
                                } catch (IOException e) {
                                    throw new RuntimeException(e);
                                }
                            });
        } catch (IOException e) {
            throw new RuntimeException("Failed to delete skill", e);
        }
    }
}
