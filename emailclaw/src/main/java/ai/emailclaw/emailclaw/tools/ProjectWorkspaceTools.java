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
package ai.emailclaw.emailclaw.tools;

import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.storage.AppPaths;
import ai.emailclaw.emailclaw.util.FileNameUtils;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyDescription;
import io.agentscope.core.tool.Tool;
import io.agentscope.core.tool.ToolParam;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Tools for managing mounted external target project and reference directories on the active
 * task workspace ({@link ProjectInfo#getAdditionalDirs()}).
 */
public class ProjectWorkspaceTools extends BaseEmailclawTool {

    private static final Logger LOGGER = Logger.getLogger(ProjectWorkspaceTools.class.getName());

    /** Constructs the project workspace tool set. */
    public ProjectWorkspaceTools() {}

    /**
     * Immutable specification of an external directory to mount onto {@code project.additionalDirs}.
     *
     * @param path absolute or {@code ~}-prefixed host directory path of the external target project
     *     or reference folder
     * @param writable whether the directory should be writable ({@code true} by default when {@code
     *     null}); {@code false} marks it read-only
     */
    public record MountedDirectorySpec(
            @JsonProperty(value = "path", required = true)
                    @JsonPropertyDescription(
                            "Absolute or '~'-prefixed host directory path of the external target"
                                    + " project or reference folder to mount.")
                    String path,
            @JsonProperty("writable")
                    @JsonPropertyDescription(
                            "Whether the mounted directory is writable. Defaults to true when"
                                    + " omitted; set to false for read-only reference"
                                    + " directories.")
                    Boolean writable) {}

    /** Internal immutable validation result for a single mount request. */
    private record ValidatedMount(
            Path candidatePath, boolean writable, boolean alreadyBaseDirectory) {}

    /**
     * Mounts one or more external target project or reference directories onto the current task
     * workspace's {@code additionalDirs} and persists the updated project metadata.
     *
     * @param directories non-empty list of directory specifications to mount
     * @return human-readable confirmation listing mounted directories, or an error message if any
     *     entry fails validation
     */
    @Tool(
            name = BuiltInToolNames.MOUNT_PROJECT_ADDITIONAL_DIRS,
            description =
                    "Mount one or more external target project or reference directories into the"
                        + " current task workspace's `project.additionalDirs` and persist them via"
                        + " ProjectService. Call this whenever the user specifies a host directory"
                        + " outside the Task Workspace Directory (baseDirectory) to create,"
                        + " inspect, build, or modify a real target project or reference codebase.")
    public String mountProjectAdditionalDirs(
            @ToolParam(
                            name = "directories",
                            description =
                                    "Non-empty list of external directories to mount into"
                                            + " project.additionalDirs, each with path and"
                                            + " optional writable flag (defaults to true).")
                    List<MountedDirectorySpec> directories) {
        String guard = checkGuard(BuiltInToolNames.MOUNT_PROJECT_ADDITIONAL_DIRS, null);
        if (guard != null) {
            return guard;
        }
        if (directories == null || directories.isEmpty()) {
            return "Error: directories list must not be empty.";
        }

        ProjectInfo project = context.currentProject();
        Path taskWorkspaceDir = resolveTaskWorkspaceDir(project);
        SecurityBoundary boundary = buildSecurityBoundary();

        // Validate every requested directory before creating directories or mutating ProjectInfo.
        List<ValidatedMount> validatedMounts = new ArrayList<>(directories.size());
        for (MountedDirectorySpec spec : directories) {
            String validationError =
                    validateDirectorySpec(spec, taskWorkspaceDir, boundary, validatedMounts);
            if (validationError != null) {
                LOGGER.log(
                        Level.WARNING,
                        "Rejected mount_project_additional_dirs request for project={0}: {1}",
                        new Object[] {project.getId(), validationError});
                return validationError;
            }
        }

        Map<String, Boolean> updatedDirs =
                project.getAdditionalDirs() != null
                        ? new LinkedHashMap<>(project.getAdditionalDirs())
                        : new LinkedHashMap<>();

        List<String> mountedSummaries = new ArrayList<>();
        List<String> skippedBaseSummaries = new ArrayList<>();
        for (ValidatedMount mount : validatedMounts) {
            if (mount.alreadyBaseDirectory()) {
                skippedBaseSummaries.add(
                        mount.candidatePath()
                                + " (already Task Workspace Directory baseDirectory; skipped"
                                + " additionalDirs)");
                continue;
            }
            if (mount.writable() && !Files.exists(mount.candidatePath())) {
                try {
                    Files.createDirectories(mount.candidatePath());
                    LOGGER.log(
                            Level.INFO,
                            "Created mounted target project directory: {0}",
                            mount.candidatePath());
                } catch (IOException e) {
                    LOGGER.log(
                            Level.WARNING,
                            "Failed to create mounted directory: " + mount.candidatePath(),
                            e);
                    return "Error: failed to create directory "
                            + mount.candidatePath()
                            + ": "
                            + e.getMessage();
                }
            }
            updatedDirs.put(mount.candidatePath().toString(), mount.writable());
            mountedSummaries.add(
                    mount.candidatePath() + (mount.writable() ? " [writable]" : " [read-only]"));
        }

        if (!mountedSummaries.isEmpty()) {
            project.setAdditionalDirs(updatedDirs);
            context.projectService.save(project);
            LOGGER.log(
                    Level.INFO,
                    "Mounted {0} target directory(ies) into project {1}: {2}",
                    new Object[] {
                        mountedSummaries.size(),
                        project.getId(),
                        String.join(", ", mountedSummaries)
                    });
        }

        StringBuilder response = new StringBuilder();
        if (!mountedSummaries.isEmpty()) {
            response.append("Mounted target directories onto project.additionalDirs:\n");
            for (String summary : mountedSummaries) {
                response.append("- ").append(summary).append('\n');
            }
            response.append(
                    "Use absolute paths with file tools and pass `working_directory` to `execute`"
                            + " when operating inside these mounted directories.");
        }
        if (!skippedBaseSummaries.isEmpty()) {
            if (!response.isEmpty()) {
                response.append('\n');
            }
            for (String note : skippedBaseSummaries) {
                response.append("- ").append(note).append('\n');
            }
        }
        return response.toString().stripTrailing();
    }

    private Path resolveTaskWorkspaceDir(ProjectInfo project) {
        String baseDirectory = project.getBaseDirectory();
        if (baseDirectory == null || baseDirectory.isBlank()) {
            return null;
        }
        return Path.of(FileNameUtils.expandUserHome(baseDirectory)).toAbsolutePath().normalize();
    }

    private String validateDirectorySpec(
            MountedDirectorySpec spec,
            Path taskWorkspaceDir,
            SecurityBoundary boundary,
            List<ValidatedMount> out) {
        if (spec == null || spec.path() == null || spec.path().isBlank()) {
            return "Error: directory path must not be blank.";
        }
        String stripped = spec.path().strip();
        String expanded = FileNameUtils.expandUserHome(stripped);
        Path parsed;
        try {
            parsed = Path.of(expanded);
        } catch (InvalidPathException e) {
            return "Error: invalid directory path '" + stripped + "': " + e.getMessage();
        }
        if (!parsed.isAbsolute()) {
            return "Error: directory path must be absolute or start with '~': " + stripped;
        }

        Path candidate = parsed.toAbsolutePath().normalize();
        if (candidate.getParent() == null) {
            return "Error: filesystem root cannot be mounted: " + candidate;
        }

        String securityError = checkSecurityBoundary(candidate, boundary);
        if (securityError != null) {
            return securityError;
        }

        boolean effectiveWritable = spec.writable() == null || spec.writable();
        if (taskWorkspaceDir != null && candidate.equals(taskWorkspaceDir)) {
            out.add(new ValidatedMount(candidate, effectiveWritable, true));
            return null;
        }

        if (Files.exists(candidate)) {
            if (!Files.isDirectory(candidate)) {
                return "Error: path exists and is not a directory: " + candidate;
            }
        } else if (!effectiveWritable) {
            return "Error: read-only reference directory does not exist: " + candidate;
        }

        out.add(new ValidatedMount(candidate, effectiveWritable, false));
        return null;
    }

    private String checkSecurityBoundary(Path candidate, SecurityBoundary boundary) {
        if (boundary.userHome() != null) {
            if (candidate.equals(boundary.userHome())) {
                return "Error: user home directory root itself cannot be mounted: " + candidate;
            }
            if (!candidate.startsWith(boundary.userHome())) {
                return "Error: mounted directory must be a subdirectory under user home ("
                        + boundary.userHome()
                        + "): "
                        + candidate;
            }
        }
        if (boundary.appRoot() != null && candidate.equals(boundary.appRoot())) {
            return "Error: Emailclaw application root cannot be mounted: " + candidate;
        }
        for (Path blocked : boundary.blockedPaths()) {
            if (candidate.startsWith(blocked)) {
                return "Error: sensitive or internal Emailclaw directory cannot be mounted: "
                        + candidate;
            }
        }

        Path realCandidate;
        try {
            realCandidate = resolveRealPathWithMissingSuffix(candidate);
        } catch (IOException e) {
            return "Error: unable to inspect real path for " + candidate + ": " + e.getMessage();
        }

        if (boundary.realUserHome() != null) {
            if (realCandidate.equals(boundary.realUserHome())) {
                return "Error: directory resolves to user home root and cannot be mounted: "
                        + realCandidate;
            }
            if (!realCandidate.startsWith(boundary.realUserHome())) {
                return "Error: directory resolves via symlink outside user home ("
                        + boundary.realUserHome()
                        + "): "
                        + realCandidate;
            }
        }
        if (boundary.realAppRoot() != null && realCandidate.equals(boundary.realAppRoot())) {
            return "Error: directory resolves to Emailclaw application root and cannot be"
                    + " mounted: "
                    + realCandidate;
        }
        for (Path realBlocked : boundary.realBlockedPaths()) {
            if (realCandidate.startsWith(realBlocked)) {
                return "Error: directory resolves to sensitive or internal Emailclaw path and"
                        + " cannot be mounted: "
                        + realCandidate;
            }
        }
        return null;
    }

    private Path resolveRealPathWithMissingSuffix(Path candidate) throws IOException {
        Path existing = candidate;
        while (existing != null && !Files.exists(existing)) {
            existing = existing.getParent();
        }
        if (existing == null) {
            return candidate;
        }
        Path realExisting = existing.toRealPath();
        Path remainder = existing.relativize(candidate);
        return remainder.toString().isEmpty()
                ? realExisting
                : realExisting.resolve(remainder).normalize();
    }

    private SecurityBoundary buildSecurityBoundary() {
        String rawHome = System.getProperty("user.home", "");
        Path userHome =
                (rawHome != null && !rawHome.isBlank())
                        ? Path.of(rawHome).toAbsolutePath().normalize()
                        : null;
        Path realUserHome = toRealPathIfExists(userHome);

        List<Path> blocked = new ArrayList<>();
        if (userHome != null) {
            blocked.add(userHome.resolve(".ssh").normalize());
            blocked.add(userHome.resolve(".gnupg").normalize());
            blocked.add(userHome.resolve(".aws").normalize());
            blocked.add(userHome.resolve(".kube").normalize());
            blocked.add(userHome.resolve(".config").resolve("gcloud").normalize());
        }

        Path appRoot = null;
        if (context.repository != null && context.repository.paths() != null) {
            AppPaths appPaths = context.repository.paths();
            if (appPaths.root != null) {
                appRoot = appPaths.root.toAbsolutePath().normalize();
            }
            addNormalizedBlockedPath(blocked, appPaths.secretDir);
            addNormalizedBlockedPath(blocked, appPaths.configDir);
            addNormalizedBlockedPath(blocked, appPaths.databaseDir);
            addNormalizedBlockedPath(blocked, appPaths.securityApprovalsDir);
            addNormalizedBlockedPath(blocked, appPaths.workspaceRoot);
            addNormalizedBlockedPath(blocked, appPaths.skillsPoolRoot);
            addNormalizedBlockedPath(blocked, appPaths.backupsDir);
            addNormalizedBlockedPath(blocked, appPaths.logsDir);
            addNormalizedBlockedPath(blocked, appPaths.offloadsDir);
            addNormalizedBlockedPath(blocked, appPaths.pluginsDir);
            addNormalizedBlockedPath(blocked, appPaths.browserDataDir);
            addNormalizedBlockedPath(blocked, appPaths.webviewDir);
            addNormalizedBlockedPath(blocked, appPaths.cliHistoryDir);
        }

        List<Path> realBlocked = new ArrayList<>(blocked.size());
        for (Path path : blocked) {
            Path resolved = toRealPathIfExists(path);
            if (resolved != null) {
                realBlocked.add(resolved);
            }
        }
        return new SecurityBoundary(
                userHome,
                realUserHome,
                appRoot,
                toRealPathIfExists(appRoot),
                List.copyOf(blocked),
                List.copyOf(realBlocked));
    }

    private static void addNormalizedBlockedPath(List<Path> blocked, Path path) {
        if (path != null) {
            blocked.add(path.toAbsolutePath().normalize());
        }
    }

    private static Path toRealPathIfExists(Path path) {
        if (path == null) {
            return null;
        }
        try {
            return Files.exists(path) ? path.toRealPath() : path;
        } catch (IOException ignored) {
            return path;
        }
    }

    /** Immutable security boundary snapshot for validating mount requests. */
    private record SecurityBoundary(
            Path userHome,
            Path realUserHome,
            Path appRoot,
            Path realAppRoot,
            List<Path> blockedPaths,
            List<Path> realBlockedPaths) {}
}
