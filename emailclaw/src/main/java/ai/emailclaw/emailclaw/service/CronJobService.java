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

import ai.emailclaw.emailclaw.channel.ChannelIds;
import ai.emailclaw.emailclaw.model.AgentInfo;
import ai.emailclaw.emailclaw.model.ChatMessagePart;
import ai.emailclaw.emailclaw.model.ChatSessionInfo;
import ai.emailclaw.emailclaw.model.CronExpression;
import ai.emailclaw.emailclaw.model.CronJobModel.CronExecutionRecord;
import ai.emailclaw.emailclaw.model.CronJobModel.CronJobSpec;
import ai.emailclaw.emailclaw.model.CronJobModel.CronJobState;
import ai.emailclaw.emailclaw.model.CronJobModel.DispatchSpec;
import ai.emailclaw.emailclaw.model.CronJobModel.DispatchTarget;
import ai.emailclaw.emailclaw.model.CronJobModel.ScheduleSpec;
import ai.emailclaw.emailclaw.model.CronJobStatus;
import ai.emailclaw.emailclaw.model.CronJobTrigger;
import ai.emailclaw.emailclaw.model.DeliveryMode;
import ai.emailclaw.emailclaw.model.ProjectInfo;
import ai.emailclaw.emailclaw.model.ProviderInfo;
import ai.emailclaw.emailclaw.model.SessionDefaults;
import ai.emailclaw.emailclaw.plugin.PluginManager;
import ai.emailclaw.emailclaw.plugin.PluginRecord;
import ai.emailclaw.emailclaw.storage.AppContext;
import ai.emailclaw.emailclaw.storage.ConfigManager;
import ai.emailclaw.emailclaw.util.UuidUtils;
import io.agentscope.core.message.Msg;
import java.time.Duration;
import java.time.LocalDateTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;
import java.util.logging.Logger;

/**
 * Cron job configuration service.
 *
 * <p>Responsibilities:
 * <br>1) CRUD operations (based on ConfigManager's JSON file persistence)
 * <br>2) Task scheduling (uses ScheduledExecutorService to implement scheduled triggers)
 * <br>3) Execution history management
 * <br>4) Runtime state tracking
 */
public class CronJobService implements AutoCloseable {

    private static final Logger LOGGER = Logger.getLogger(CronJobService.class.getName());

    private static final int CRON_HISTORY_LIMIT = 50;

    private final AppContext appContext;

    private final ConfigManager configManager;

    /**
     * Scheduler thread pool.
     */
    private final ScheduledExecutorService scheduler =
            Executors.newSingleThreadScheduledExecutor(
                    r -> {
                        Thread t = new Thread(r, "CronJobScheduler");
                        t.setDaemon(true);
                        return t;
                    });

    /**
     * Registered scheduled jobs: jobId -> ScheduledFuture.
     */
    private final Map<String, ScheduledFuture<?>> scheduledJobs = new ConcurrentHashMap<>();

    /**
     * Runtime state: jobId -> CronJobState.
     */
    private final Map<String, CronJobState> jobStates = new ConcurrentHashMap<>();

    /**
     * Execution history cache: jobId -> list of execution records.
     */
    private final Map<String, List<CronExecutionRecord>> jobHistory = new ConcurrentHashMap<>();

    /**
     * Job-level concurrency semaphore: jobId -> current running count.
     */
    private final Map<String, Integer> runningCounts = new ConcurrentHashMap<>();

    /**
     * Dedicated lock for history persistence (isolated from ConfigManager's cronJobs lock).
     */
    private final Object historyLock = new Object();

    /**
     * Task execution thread pool (independent of the scheduler to avoid blocking it).
     */
    private final ExecutorService jobExecutor =
            java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor();

    private volatile boolean started = false;

    /**
     * Suppresses full scheduler reload when internal runtime persistence updates a job's anchor
     * session ID during execution, avoiding clearing active {@code runningCounts} or cancelling
     * live schedules.
     */
    private final ThreadLocal<Boolean> suppressInternalSaveReload =
            ThreadLocal.withInitial(() -> false);

    private final ChatService chatService;

    private final AgentService agentService;

    private final ProviderService providerService;

    private final PluginManager pluginManager;

    public CronJobService(
            AppContext appContext,
            ChatService chatService,
            AgentService agentService,
            ProviderService providerService,
            PluginManager pluginManager) {
        this.appContext = appContext;
        this.configManager = appContext.configManager();
        this.chatService = chatService;
        this.agentService = agentService;
        this.providerService = providerService;
        this.pluginManager = pluginManager;
        // Register hot reload listener: automatically reschedule when cron-jobs.json is modified
        // externally
        this.configManager.addChangeListener(
                ConfigManager.EVENT_CRON_JOBS, this::onCronJobsReloaded);
        LOGGER.info("CronJobService initialized, hot reload listener registered");
    }

    // ======================== Scheduler Lifecycle ========================
    /**
     * Start the scheduler, load all enabled jobs and register scheduled triggers.
     */
    public synchronized void start() {
        if (started) return;
        normalizeCronJobProjectIds();
        started = true;
        LOGGER.info("Starting Cron scheduler...");
        List<CronJobSpec> jobs = configManager.getCronJobs();
        for (CronJobSpec job : jobs) {
            // Initialize runtime state
            if (job.id() != null && !job.id().isBlank()) {
                jobStates.put(job.id(), CronJobState.empty());
                runningCounts.put(job.id(), 0);
            }
            if (job.enabled()) {
                try {
                    scheduleJob(job);
                } catch (Exception e) {
                    LOGGER.log(
                            Level.WARNING,
                            "Skipping invalid cron job on startup: id={0}, name={1}",
                            new Object[] {job.id(), job.name()});
                }
            }
        }
        LOGGER.log(Level.INFO, "Cron scheduler is ready, loaded {0} jobs", jobs.size());
    }

    /**
     * Stop the scheduler and cancel all pending tasks.
     */
    public synchronized void stop() {
        if (!started) return;
        started = false;
        LOGGER.info("Stopping Cron scheduler...");
        for (Map.Entry<String, ScheduledFuture<?>> entry : scheduledJobs.entrySet()) {
            entry.getValue().cancel(false);
        }
        scheduledJobs.clear();
        scheduler.shutdown();
        try {
            if (!scheduler.awaitTermination(5, TimeUnit.SECONDS)) {
                scheduler.shutdownNow();
            }
        } catch (InterruptedException e) {
            scheduler.shutdownNow();
            Thread.currentThread().interrupt();
        }
        jobExecutor.shutdown();
        try {
            if (!jobExecutor.awaitTermination(5, TimeUnit.SECONDS)) {
                jobExecutor.shutdownNow();
            }
        } catch (InterruptedException e) {
            jobExecutor.shutdownNow();
            Thread.currentThread().interrupt();
        }
    }

    @Override
    public void close() {
        stop();
    }

    /**
     * Get all chat sessions for an agent.
     */
    public List<ai.emailclaw.emailclaw.model.ChatSessionInfo> sessions(String agentId) {
        return chatService.sessions(agentId);
    }

    /**
     * Find a chat/task session by session ID.
     *
     * @param sessionId Session ID
     * @return ChatSessionInfo if found, null otherwise
     */
    public ChatSessionInfo findSession(String sessionId) {
        if (chatService != null && sessionId != null && !sessionId.isBlank()) {
            return chatService.findSession(sessionId);
        }
        return null;
    }

    /**
     * Determines whether the scheduled task creates a brand-new isolated session for each run.
     * Defaults to {@code false} (reuses the target session across executions).
     *
     * @param spec Cron job specification
     * @return {@code true} only when {@code runtime.alwaysNewSession} is explicitly enabled
     */
    private static boolean isAlwaysNewSessionEnabled(CronJobSpec spec) {
        return spec != null && spec.runtime() != null && spec.runtime().effectiveAlwaysNewSession();
    }

    /**
     * Determines whether reasoning for the scheduled task should include prior chat history of the
     * target session. Defaults to {@code false}, and always evaluates to {@code false} when
     * {@code alwaysNewSession} is {@code true}.
     *
     * @param spec Cron job specification
     * @return {@code true} only when reusing a session and {@code includeChatHistory} is enabled
     */
    private static boolean isIncludeChatHistoryEnabled(CronJobSpec spec) {
        if (isAlwaysNewSessionEnabled(spec)) {
            return false;
        }
        return spec != null
                && spec.runtime() != null
                && spec.runtime().effectiveIncludeChatHistory();
    }

    /**
     * Parse and complete the task session (ChatSessionInfo) associated with the job.
     *
     * <p>When {@code runtime.alwaysNewSession} is {@code false} (the default) and {@code
     * spec.taskId} is empty or {@code default}, a reusable anchor task session is automatically
     * created based on the job name (ID will be UUID v7), and the {@code taskId} is written back to
     * the spec. When {@code runtime.alwaysNewSession} is {@code true}, each execution creates an
     * isolated fresh session so no anchor task session needs to be pre-created.
     *
     * @param spec    Cron job spec to be saved
     * @param agentId Current agent ID
     * @return Job spec with completed taskId when reusing sessions, or unchanged spec otherwise
     */
    public CronJobSpec resolveTask(CronJobSpec spec, String agentId) {
        LOGGER.log(
                Level.FINE,
                "Parsing cron job associated task: job={0}, agent={1}",
                new Object[] {spec.name(), agentId});
        String targetTaskId = spec.taskId();
        if (targetTaskId != null && !targetTaskId.isBlank() && !"default".equals(targetTaskId)) {
            LOGGER.log(
                    Level.FINE,
                    "Target task specified, skipping auto-creation: taskId={0}",
                    targetTaskId);
            return spec;
        }
        if (isAlwaysNewSessionEnabled(spec)) {
            LOGGER.log(
                    Level.FINE,
                    "Always-new-session mode (alwaysNewSession=true), skipping auto-creation of"
                            + " reusable task session: job={0}",
                    spec.name());
            return spec;
        }
        // Need to automatically create an associated Session
        String channel = spec.dispatch() != null ? spec.dispatch().channel() : ChannelIds.CONSOLE;
        ChatSessionInfo task =
                chatService.newSession(
                        agentId, ChatSessionInfo.KIND_TASK, spec.name(), spec.projectId());
        task.setChannel(channel);
        task.setDescription("Underlying task automatically created for cron job: " + spec.name());
        task.setStatus(ChatSessionInfo.TaskStatus.ACTIVE);
        // Trigger save to database
        chatService.updateSession(task);
        LOGGER.log(
                Level.INFO,
                "Cron job didn't specify associated task, auto-created: taskId={0}, name={1}",
                new Object[] {task.getId(), task.getName()});
        return withBoundTaskSession(spec, task.getId());
    }

    /**
     * Returns a copy of {@code spec} bound to {@code sessionId} in both {@code taskId} and
     * {@code dispatch.target.sessionId}.
     */
    private static CronJobSpec withBoundTaskSession(CronJobSpec spec, String sessionId) {
        String channel = spec.dispatch() != null ? spec.dispatch().channel() : ChannelIds.CONSOLE;
        DispatchSpec oldDispatch = spec.dispatch();
        DispatchTarget oldTarget =
                oldDispatch != null ? oldDispatch.target() : new DispatchTarget("", "");
        DispatchSpec newDispatch =
                new DispatchSpec(
                        oldDispatch != null ? oldDispatch.type() : "channel",
                        oldDispatch != null ? oldDispatch.channel() : channel,
                        new DispatchTarget(oldTarget.userId(), sessionId),
                        oldDispatch != null && oldDispatch.mode() != null
                                ? oldDispatch.mode()
                                : DeliveryMode.FINAL,
                        oldDispatch != null ? oldDispatch.meta() : Collections.emptyMap());
        return new CronJobSpec(
                spec.id(),
                spec.projectId(),
                spec.name(),
                spec.enabled(),
                spec.schedule(),
                sessionId,
                spec.inputPrompt(),
                newDispatch,
                spec.saveResultToInbox(),
                spec.runtime(),
                spec.meta(),
                spec.countdown());
    }

    /**
     * Persists a newly created reusable anchor session ID onto the matching job specification
     * without triggering a mid-execution scheduler reload.
     */
    private void persistResolvedAnchorSession(CronJobSpec spec, String sessionId) {
        if (spec == null
                || spec.id() == null
                || spec.id().isBlank()
                || sessionId == null
                || sessionId.isBlank()) {
            return;
        }
        List<CronJobSpec> jobs = new ArrayList<>(configManager.getCronJobs());
        boolean updated = false;
        for (int i = 0; i < jobs.size(); i++) {
            CronJobSpec existing = jobs.get(i);
            if (spec.id().equals(existing.id())) {
                jobs.set(i, withBoundTaskSession(existing, sessionId));
                updated = true;
                break;
            }
        }
        if (!updated) {
            return;
        }
        suppressInternalSaveReload.set(true);
        try {
            configManager.saveCronJobs(jobs);
            LOGGER.log(
                    Level.INFO,
                    "Bound reusable anchor session to cron job: jobId={0}, sessionId={1}",
                    new Object[] {spec.id(), sessionId});
        } finally {
            suppressInternalSaveReload.remove();
        }
    }

    // ======================== Project Resolution ========================
    /**
     * Resolve the effective project ID for a cron job specification.
     *
     * <p>If {@code job.projectId()} is non-blank and not "default", returns it. Otherwise, falls
     * back to inspecting the associated session or dispatch target, and if that session belongs
     * to a specific project, returns that project's ID.
     *
     * @param job Cron job specification
     * @return Effective project ID ("default" if unassociated or belongs to default project)
     */
    public String resolveJobProjectId(CronJobSpec job) {
        if (job == null) {
            return "default";
        }
        String pId = job.projectId();
        if (pId != null && !pId.isBlank() && !"default".equals(pId)) {
            return pId;
        }
        // Fallback: check session if projectId is missing, blank, or "default"
        String sessionId = null;
        if (job.dispatch() != null && job.dispatch().target() != null) {
            sessionId = job.dispatch().target().sessionId();
        }
        if (sessionId == null || sessionId.isBlank()) {
            sessionId = job.taskId();
        }
        if (sessionId != null && !sessionId.isBlank()) {
            if (chatService != null) {
                ChatSessionInfo session = chatService.findSession(sessionId);
                if (session != null && !session.getProjectId().isBlank()) {
                    return session.getProjectId();
                }
            }
            if (configManager != null && configManager.getProjects() != null) {
                for (ProjectInfo p : configManager.getProjects()) {
                    if (sessionId.equals(p.getId())) {
                        return p.getId();
                    }
                }
            }
        }
        if (configManager != null && configManager.getProjects() != null && job.id() != null) {
            for (ProjectInfo p : configManager.getProjects()) {
                if (!"default".equals(p.getId()) && job.id().startsWith(p.getId())) {
                    return p.getId();
                }
            }
        }
        return (pId != null && !pId.isBlank()) ? pId : "default";
    }

    /**
     * Normalize project IDs for cron jobs that are marked as "default" or blank,
     * but are associated with a project-specific session.
     */
    public void normalizeCronJobProjectIds() {
        List<CronJobSpec> current = configManager.getCronJobs();
        boolean changed = false;
        List<CronJobSpec> updated = new ArrayList<>(current.size());
        for (CronJobSpec job : current) {
            String resolved = resolveJobProjectId(job);
            String original =
                    (job.projectId() == null || job.projectId().isBlank())
                            ? "default"
                            : job.projectId();
            if (!resolved.equals(original)) {
                LOGGER.log(
                        Level.INFO,
                        "Normalizing cron job project ID: id={0}, name={1}, oldProjectId={2},"
                                + " newProjectId={3}",
                        new Object[] {job.id(), job.name(), original, resolved});
                updated.add(job.withProjectId(resolved));
                changed = true;
            } else {
                updated.add(job);
            }
        }
        if (changed) {
            LOGGER.log(Level.INFO, "Persisting normalized cron jobs to configManager...");
            configManager.saveCronJobs(updated);
        }
    }

    // ======================== CRUD Operations ========================
    /**
     * List all cron jobs.
     */
    public List<CronJobSpec> list() {
        return configManager.getCronJobs().stream()
                .map(
                        j -> {
                            String resolved = resolveJobProjectId(j);
                            return (!resolved.equals(j.projectId()))
                                    ? j.withProjectId(resolved)
                                    : j;
                        })
                .toList();
    }

    /**
     * List cron jobs for a specific project.
     *
     * @param projectId Project ID to filter by; null or blank defaults to "default"
     * @return List of matching cron job specifications
     */
    public List<CronJobSpec> listByProject(String projectId) {
        String target = (projectId == null || projectId.isBlank()) ? "default" : projectId;
        return configManager.getCronJobs().stream()
                .filter(j -> target.equals(resolveJobProjectId(j)))
                .map(
                        j -> {
                            String resolved = resolveJobProjectId(j);
                            return (!resolved.equals(j.projectId()))
                                    ? j.withProjectId(resolved)
                                    : j;
                        })
                .toList();
    }

    /**
     * Get a single job by ID.
     */
    public CronJobSpec get(String jobId) {
        return configManager.getCronJobs().stream()
                .filter(j -> jobId.equals(j.id()))
                .map(
                        j -> {
                            String resolved = resolveJobProjectId(j);
                            return (!resolved.equals(j.projectId()))
                                    ? j.withProjectId(resolved)
                                    : j;
                        })
                .findFirst()
                .orElse(null);
    }

    /**
     * Add a cron job. Server auto-generates UUID.
     */
    public CronJobSpec add(CronJobSpec spec) {
        String jobId = UuidUtils.randomUUIDv7().toString();
        String resolvedProjectId = resolveJobProjectId(spec);
        CronJobSpec created = spec.withId(jobId).withProjectId(resolvedProjectId);
        LOGGER.log(
                Level.INFO,
                "Added cron job: id={0}, name={1}, projectId={2}, cron={3}",
                new Object[] {
                    jobId,
                    created.name(),
                    created.projectId(),
                    created.schedule() != null ? created.schedule().cron() : "N/A"
                });
        List<CronJobSpec> jobs = new ArrayList<>(configManager.getCronJobs());
        jobs.add(created);
        // Initialize runtime state
        jobStates.put(jobId, CronJobState.empty());
        runningCounts.put(jobId, 0);
        configManager.saveCronJobs(jobs);
        // Register schedule if started, job is enabled, and not already scheduled by reload
        // listener
        if (started && created.enabled() && !scheduledJobs.containsKey(jobId)) {
            scheduleJob(created);
        }
        return created;
    }

    /**
     * Update (replace) a cron job.
     */
    public CronJobSpec update(CronJobSpec spec) {
        LOGGER.log(
                Level.INFO,
                "Updating cron job: id={0}, name={1}",
                new Object[] {spec.id(), spec.name()});
        // Cancel old schedule
        unscheduleJob(spec.id());
        List<CronJobSpec> jobs = new ArrayList<>(configManager.getCronJobs());
        boolean found = false;
        for (int i = 0; i < jobs.size(); i++) {
            if (spec.id().equals(jobs.get(i).id())) {
                jobs.set(i, spec);
                found = true;
                break;
            }
        }
        if (!found) {
            jobs.add(spec);
        }
        configManager.saveCronJobs(jobs);
        // Register new schedule if started, job is enabled, and not already scheduled by reload
        // listener
        if (started && spec.enabled() && !scheduledJobs.containsKey(spec.id())) {
            scheduleJob(spec);
        }
        return spec;
    }

    /**
     * Remove a cron job.
     */
    public boolean remove(String jobId) {
        LOGGER.log(Level.INFO, "Removed cron job: id={0}", jobId);
        unscheduleJob(jobId);
        jobStates.remove(jobId);
        runningCounts.remove(jobId);
        jobHistory.remove(jobId);
        // Clean up history
        deleteHistory(jobId);
        List<CronJobSpec> jobs = new ArrayList<>(configManager.getCronJobs());
        boolean removed = jobs.removeIf(j -> jobId.equals(j.id()));
        if (removed) {
            configManager.saveCronJobs(jobs);
        }
        return removed;
    }

    /**
     * Toggle enable/disable status.
     */
    public CronJobSpec toggleEnabled(String jobId) {
        CronJobSpec spec = get(jobId);
        if (spec == null) return null;
        boolean newEnabled = !spec.enabled();
        CronJobSpec updated = spec.withEnabled(newEnabled);
        LOGGER.log(
                Level.INFO,
                "Toggled cron job status: id={0}, enabled={1}",
                new Object[] {jobId, newEnabled});
        if (newEnabled) {
            // Enable: register schedule
            unscheduleJob(jobId);
            if (started) {
                scheduleJob(updated);
            }
        } else {
            // Disable: cancel schedule
            unscheduleJob(jobId);
        }
        List<CronJobSpec> jobs = new ArrayList<>(configManager.getCronJobs());
        for (int i = 0; i < jobs.size(); i++) {
            if (jobId.equals(jobs.get(i).id())) {
                jobs.set(i, updated);
                break;
            }
        }
        configManager.saveCronJobs(jobs);
        return updated;
    }

    /**
     * Execute a specified job immediately once (manual trigger).
     */
    public boolean executeNow(String jobId) {
        CronJobSpec spec = get(jobId);
        if (spec == null) {
            LOGGER.log(
                    Level.WARNING,
                    "Failed to execute immediately, job does not exist: id={0}",
                    jobId);
            return false;
        }
        LOGGER.log(
                Level.INFO,
                "Executing cron job immediately: id={0}, name={1}",
                new Object[] {jobId, spec.name()});
        jobExecutor.execute(() -> executeJob(spec, CronJobTrigger.MANUAL));
        return true;
    }

    // ======================== Runtime State ========================
    /**
     * Get runtime state of a job.
     */
    public CronJobState getState(String jobId) {
        return jobStates.getOrDefault(jobId, CronJobState.empty());
    }

    /**
     * Get a state view of all jobs.
     */
    public Map<String, CronJobState> getAllStates() {
        return Collections.unmodifiableMap(jobStates);
    }

    // ======================== Execution History ========================
    /**
     * Get the execution history of a job.
     */
    public List<CronExecutionRecord> getHistory(String jobId) {
        if (jobHistory.containsKey(jobId)) {
            return jobHistory.get(jobId);
        }
        List<CronExecutionRecord> records = loadHistory(jobId);
        jobHistory.put(jobId, records);
        return records;
    }

    // ======================== Internal Methods (Scheduling) ========================
    /**
     * Register a scheduled trigger for a job.
     */
    private synchronized void scheduleJob(CronJobSpec spec) {
        if (spec.id() == null || spec.id().isBlank()) return;
        unscheduleJob(spec.id());
        ScheduleSpec schedule = spec.schedule();
        if (schedule == null) return;
        String jobId = spec.id();
        Runnable task = () -> executeJob(spec, CronJobTrigger.SCHEDULED);
        if ("once".equals(schedule.type())) {
            scheduleOnce(jobId, schedule, task);
        } else if ("cron".equals(schedule.type())) {
            scheduleCron(jobId, schedule, task);
        }
    }

    private void scheduleOnce(String jobId, ScheduleSpec schedule, Runnable task) {
        if (schedule.runAt() == null || schedule.runAt().isBlank()) return;
        try {
            ZoneId zone = ZoneId.of(schedule.timezone());
            LocalDateTime runAt =
                    LocalDateTime.parse(schedule.runAt(), DateTimeFormatter.ISO_LOCAL_DATE_TIME);
            ZonedDateTime runZdt = runAt.atZone(zone);
            ZonedDateTime now = ZonedDateTime.now(zone);
            long delayMs = Duration.between(now, runZdt).toMillis();
            if (delayMs < 0) {
                LOGGER.log(
                        Level.WARNING,
                        "Task execution time has expired: id={0}, runAt={1}",
                        new Object[] {jobId, schedule.runAt()});
                return;
            }
            updateState(
                    jobId, runZdt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), null, null, null);
            if (schedule.repeatEveryDays() != null && schedule.repeatEveryDays() > 0) {
                // Repeated execution: use fixed rate
                ScheduledFuture<?> future =
                        scheduler.scheduleAtFixedRate(
                                task,
                                delayMs,
                                (long) schedule.repeatEveryDays() * 24 * 3600 * 1000,
                                TimeUnit.MILLISECONDS);
                scheduledJobs.put(jobId, future);
                LOGGER.log(
                        Level.INFO,
                        "Scheduled repeating one-time task: id={0}, delayMs={1}, intervalDays={2}",
                        new Object[] {jobId, delayMs, schedule.repeatEveryDays()});
            } else {
                // Single execution
                ScheduledFuture<?> future =
                        scheduler.schedule(task, delayMs, TimeUnit.MILLISECONDS);
                scheduledJobs.put(jobId, future);
                LOGGER.log(
                        Level.INFO,
                        "Scheduled one-time task: id={0}, delayMs={1}",
                        new Object[] {jobId, delayMs});
            }
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to schedule one-time task: id=" + jobId, e);
        }
    }

    private void scheduleCron(String jobId, ScheduleSpec schedule, Runnable task) {
        try {
            String cronExpr = schedule.cron();
            if (cronExpr == null || cronExpr.isBlank()) return;
            ZoneId zone = ZoneId.of(schedule.timezone());
            CronExpression cron = new CronExpression(cronExpr);
            // Calculate initial execution delay
            ZonedDateTime now = ZonedDateTime.now(zone);
            ZonedDateTime next = cron.nextAfter(now);
            if (next == null) {
                LOGGER.log(
                        Level.WARNING,
                        "Failed to calculate next execution time for cron job: id={0}",
                        jobId);
                return;
            }
            long delayMs = Duration.between(now, next).toMillis();
            if (delayMs < 0) delayMs = 0;
            updateState(
                    jobId, next.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME), null, null, null);
            // Reschedule next execution after each run
            ScheduledFuture<?> future =
                    scheduler.schedule(
                            () -> {
                                jobExecutor.execute(
                                        () -> {
                                            try {
                                                task.run();
                                            } finally {
                                                // Reschedule next execution after completion
                                                if (started) {
                                                    CronJobSpec currentSpec = get(jobId);
                                                    if (currentSpec != null
                                                            && currentSpec.enabled()) {
                                                        scheduleCron(
                                                                jobId,
                                                                currentSpec.schedule(),
                                                                () ->
                                                                        executeJob(
                                                                                currentSpec,
                                                                                CronJobTrigger
                                                                                        .SCHEDULED));
                                                    }
                                                }
                                            }
                                        });
                            },
                            delayMs,
                            TimeUnit.MILLISECONDS);
            scheduledJobs.put(jobId, future);
            LOGGER.log(
                    Level.INFO,
                    "Scheduled cron job: id={0}, cron={1}, delayMs={2}",
                    new Object[] {jobId, cronExpr, delayMs});
        } catch (Exception e) {
            LOGGER.log(Level.WARNING, "Failed to schedule cron job: id=" + jobId, e);
        }
    }

    /**
     * Cancel the scheduling of a specified job.
     */
    private void unscheduleJob(String jobId) {
        ScheduledFuture<?> future = scheduledJobs.remove(jobId);
        if (future != null && !future.isDone()) {
            future.cancel(false);
            LOGGER.log(Level.FINE, "Cancelled job scheduling: id={0}", jobId);
        }
    }

    // ======================== Internal Methods (Execution) ========================
    /**
     * Execute a job (update state and simulate execution via callback).
     */
    private void executeJob(CronJobSpec spec, CronJobTrigger trigger) {
        String jobId = spec.id();
        if (jobId == null || jobId.isBlank()) return;
        // Concurrency control with atomic check-and-increment
        int maxConcurrency = spec.runtime() != null ? spec.runtime().maxConcurrency() : 1;
        int currentRunning = runningCounts.compute(jobId, (k, v) -> (v == null ? 0 : v) + 1);
        if (currentRunning > maxConcurrency) {
            runningCounts.compute(jobId, (k, v) -> (v == null || v <= 1 ? 0 : v - 1));
            LOGGER.log(
                    Level.WARNING,
                    "Job has reached maximum concurrency, skipping execution: id={0}, running={1},"
                            + " max={2}",
                    new Object[] {jobId, currentRunning - 1, maxConcurrency});
            recordExecution(
                    jobId,
                    CronJobStatus.SKIPPED,
                    "Reached maximum concurrency " + maxConcurrency,
                    trigger,
                    spec.taskId(),
                    resolveJobProjectId(spec));
            return;
        }
        ZonedDateTime runAt = ZonedDateTime.now();
        String runAtStr = runAt.format(DateTimeFormatter.ISO_OFFSET_DATE_TIME);
        // Update status: running
        updateState(jobId, null, runAtStr, CronJobStatus.RUNNING, null);
        String resolvedProjectId = resolveJobProjectId(spec);
        ChatSessionInfo session = null;
        try {
            LOGGER.log(
                    Level.INFO,
                    "Executing scheduled task: id={0}, name={1}, trigger={2}",
                    new Object[] {jobId, spec.name(), trigger});
            AgentInfo agent = agentService.currentDefault();
            if (agent == null || !agent.isEnabled()) {
                throw new RuntimeException("No available Agent");
            }
            ProviderInfo provider = chatService.resolveEffectiveProvider(agent);
            String modelId = chatService.resolveEffectiveModelId(agent, provider);
            boolean alwaysNewSession = isAlwaysNewSessionEnabled(spec);
            boolean includeChatHistory = !alwaysNewSession && isIncludeChatHistoryEnabled(spec);
            String resolvedTaskId = spec.taskId();
            if ((resolvedTaskId == null
                            || resolvedTaskId.isBlank()
                            || "default".equals(resolvedTaskId))
                    && spec.dispatch() != null
                    && spec.dispatch().target() != null
                    && spec.dispatch().target().sessionId() != null
                    && !spec.dispatch().target().sessionId().isBlank()) {
                resolvedTaskId = spec.dispatch().target().sessionId().trim();
            }
            final String targetTaskId = resolvedTaskId;
            ChatSessionInfo originSession = null;
            if (targetTaskId != null
                    && !targetTaskId.isBlank()
                    && !"default".equals(targetTaskId)) {
                originSession = chatService.findSession(targetTaskId);
                if (originSession == null) {
                    List<ChatSessionInfo> existingSessions = chatService.sessions(agent.getId());
                    originSession =
                            existingSessions.stream()
                                    .filter(t -> targetTaskId.equals(t.getId()))
                                    .findFirst()
                                    .orElse(null);
                }
            }
            if (!alwaysNewSession) {
                if (originSession != null) {
                    session = originSession;
                    LOGGER.log(
                            Level.INFO,
                            "Scheduled task reusing target session (alwaysNewSession=false,"
                                    + " includeChatHistory={0}): jobId={1}, sessionId={2}",
                            new Object[] {includeChatHistory, jobId, session.getId()});
                } else {
                    if (targetTaskId != null
                            && !targetTaskId.isBlank()
                            && !"default".equals(targetTaskId)) {
                        LOGGER.log(
                                Level.WARNING,
                                "Target task session not found, creating new reusable session:"
                                        + " taskId={0}",
                                targetTaskId);
                    }
                    session =
                            chatService.newSession(
                                    agent.getId(),
                                    ChatSessionInfo.KIND_TASK,
                                    spec.name(),
                                    resolvedProjectId);
                    persistResolvedAnchorSession(spec, session.getId());
                }
            } else {
                String isolatedSessionName =
                        (spec.name() != null && !spec.name().isBlank())
                                ? spec.name()
                                : (originSession != null ? originSession.getName() : "");
                session =
                        chatService.newSession(
                                agent.getId(),
                                ChatSessionInfo.KIND_TASK,
                                isolatedSessionName,
                                resolvedProjectId);
                if (originSession != null
                        && originSession.getDescription() != null
                        && originSession.getDescription().startsWith("originMailboxId=")) {
                    session.setDescription(originSession.getDescription());
                }
                LOGGER.log(
                        Level.INFO,
                        "Scheduled task created isolated execution session (alwaysNewSession=true):"
                                + " jobId={0}, sessionId={1}, originSessionId={2}",
                        new Object[] {
                            jobId,
                            session.getId(),
                            originSession != null ? originSession.getId() : "none"
                        });
            }
            // Determine effective channel and target user using originSession for routing when
            // running in isolated mode
            ChatSessionInfo routingSource = originSession != null ? originSession : session;
            String dispatchChannel = spec.dispatch() != null ? spec.dispatch().channel() : null;
            String dispatchUserId =
                    (spec.dispatch() != null && spec.dispatch().target() != null)
                            ? spec.dispatch().target().userId()
                            : null;
            if (dispatchChannel == null
                    || dispatchChannel.isBlank()
                    || ChannelIds.CONSOLE.equals(dispatchChannel)) {
                // If the target task session originated from a specific channel (e.g. emailclaw),
                // preserve it
                if (routingSource.getChannel() != null
                        && !SessionDefaults.DEFAULT_CHANNEL.equals(routingSource.getChannel())) {
                    dispatchChannel = routingSource.getChannel();
                } else if (dispatchUserId != null && dispatchUserId.contains("@")) {
                    dispatchChannel = ChannelIds.EMAILCLAW;
                } else {
                    dispatchChannel = SessionDefaults.DEFAULT_CHANNEL;
                }
            }
            session.setChannel(dispatchChannel);
            if (dispatchUserId != null && !dispatchUserId.isBlank()) {
                session.setUserId(dispatchUserId);
            } else if (routingSource.getUserId() != null
                    && !routingSource.getUserId().isBlank()
                    && !SessionDefaults.LOCAL_USER_ID.equals(routingSource.getUserId())) {
                session.setUserId(routingSource.getUserId());
            } else if (ChannelIds.CONSOLE.equals(session.getChannel())) {
                session.setUserId(SessionDefaults.LOCAL_USER_ID);
            }
            chatService.updateSession(session);
            LOGGER.log(
                    Level.INFO,
                    "Scheduled task session set up: channel={0}, userId={1},"
                            + " alwaysNewSession={2}, includeChatHistory={3}",
                    new Object[] {
                        session.getChannel(),
                        session.getUserId(),
                        alwaysNewSession,
                        includeChatHistory
                    });
            String prompt = spec.inputPrompt() != null ? spec.inputPrompt().trim() : "";
            if (prompt.isBlank()
                    && session != null
                    && session.getName() != null
                    && !session.getName().isBlank()) {
                prompt = session.getName().trim();
                LOGGER.log(
                        Level.INFO,
                        "Cron job input prompt is empty, falling back to session name: id={0},"
                                + " fallbackPrompt={1}",
                        new Object[] {jobId, prompt});
            }
            if (prompt.isBlank()) {
                LOGGER.log(
                        Level.WARNING,
                        "Cron job execution rejected: task prompt cannot be empty: id={0}",
                        jobId);
                CronJobStatus status = CronJobStatus.ERROR;
                String error = "Task prompt cannot be empty";
                updateState(jobId, null, runAtStr, status, error);
                recordExecution(
                        jobId,
                        status,
                        error,
                        trigger,
                        session != null ? session.getId() : "",
                        resolvedProjectId);
                return;
            }
            int timeoutSeconds =
                    appContext
                            .loadAgentConfig(agent.getId())
                            .effectiveTaskExecutionTimeoutSeconds();
            DeliveryMode mode =
                    spec.dispatch() != null && spec.dispatch().mode() != null
                            ? spec.dispatch().mode()
                            : DeliveryMode.FINAL;
            LOGGER.log(
                    Level.INFO,
                    "Starting scheduled task execution: id={0}, mode={1}, channel={2}",
                    new Object[] {jobId, mode, session.getChannel()});
            CountDownLatch latch = new CountDownLatch(1);
            final Msg[] capturedMsg = new Msg[1];
            final ChatSessionInfo activeSession = session;
            chatService.sendMessage(
                    agent,
                    provider,
                    modelId,
                    activeSession,
                    prompt,
                    List.of(),
                    Map.of(
                            "deliveryMode",
                            mode,
                            MessagePipeline.ROUTE_KEY_INCLUDE_CHAT_HISTORY,
                            includeChatHistory),
                    new ai.emailclaw.emailclaw.service.StreamCallback() {

                        @Override
                        public void onPart(ChatMessagePart part, boolean startsNew) {
                            if (mode == DeliveryMode.STREAM) {
                                deliverStreamChunk(activeSession, part, startsNew);
                            }
                        }

                        @Override
                        public void onCompleted(Msg message) {
                            capturedMsg[0] = message;
                            latch.countDown();
                        }
                    });
            long maxWaitSeconds = (long) timeoutSeconds * (agent.getMaxRetries() + 1);
            boolean finished = latch.await(maxWaitSeconds, TimeUnit.SECONDS);
            String replyText = capturedMsg[0] == null ? null : capturedMsg[0].getTextContent();
            CronJobStatus status;
            String error = null;
            if (!finished) {
                status = CronJobStatus.ERROR;
                error = "Task execution timed out after waiting " + maxWaitSeconds + " seconds";
                LOGGER.log(
                        Level.WARNING,
                        "Scheduled task wait timed out: id={0}, waitedSeconds={1}",
                        new Object[] {jobId, maxWaitSeconds});
            } else if (replyText != null && replyText.contains("[Error]")) {
                status = CronJobStatus.ERROR;
                error = replyText.trim();
                LOGGER.log(Level.WARNING, "Scheduled task ended with error result: id={0}", jobId);
            } else if (replyText == null || replyText.isBlank()) {
                status = CronJobStatus.ERROR;
                error = "Agent returned an empty result";
                LOGGER.log(Level.WARNING, "Scheduled task returned empty result: id={0}", jobId);
            } else {
                status = CronJobStatus.SUCCESS;
            }
            updateState(jobId, null, runAtStr, status, error);
            recordExecution(
                    jobId,
                    status,
                    error,
                    trigger,
                    session != null ? session.getId() : "",
                    resolvedProjectId);
            LOGGER.log(
                    Level.INFO,
                    "Scheduled task execution complete: id={0}, status={1}",
                    new Object[] {jobId, status});
            // Deliver Agent reply to channel based on DeliveryMode and channel capabilities
            if (capturedMsg[0] != null
                    && session.getChannel() != null
                    && !SessionDefaults.DEFAULT_CHANNEL.equals(session.getChannel())) {
                String text = capturedMsg[0].getTextContent();
                if (text != null && !text.isBlank()) {
                    deliverFinalReply(session, text, mode);
                }
            }
        } catch (Exception e) {
            CronJobStatus status = CronJobStatus.ERROR;
            String error = e.getMessage();
            LOGGER.log(Level.WARNING, "Scheduled task execution failed: id=" + jobId, e);
            updateState(jobId, null, runAtStr, status, error);
            recordExecution(
                    jobId,
                    status,
                    error,
                    trigger,
                    session != null ? session.getId() : "",
                    resolvedProjectId);
        } finally {
            runningCounts.compute(jobId, (k, v) -> (v == null || v <= 1 ? 0 : v - 1));
            // Countdown logic
            CronJobSpec latestSpec = get(jobId);
            if (latestSpec != null
                    && latestSpec.countdown() != null
                    && latestSpec.countdown() != -1) {
                int newCountdown = latestSpec.countdown() - 1;
                boolean enabled = latestSpec.enabled();
                if (newCountdown <= 0) {
                    enabled = false;
                    // After disabling, reset newCountdown to default -1
                    newCountdown = -1;
                    LOGGER.log(
                            Level.INFO,
                            "Scheduled task execution count exhausted, automatically disabled:"
                                    + " id={0}",
                            jobId);
                }
                CronJobSpec updatedSpec =
                        new CronJobSpec(
                                latestSpec.id(),
                                latestSpec.projectId(),
                                latestSpec.name(),
                                enabled,
                                latestSpec.schedule(),
                                latestSpec.taskId(),
                                latestSpec.inputPrompt(),
                                latestSpec.dispatch(),
                                latestSpec.saveResultToInbox(),
                                latestSpec.runtime(),
                                latestSpec.meta(),
                                newCountdown);
                update(updatedSpec);
            }
        }
    }

    /**
     * Update runtime state of the job.
     */
    private void updateState(
            String jobId,
            String nextRunAt,
            String lastRunAt,
            CronJobStatus lastStatus,
            String lastError) {
        CronJobState oldState = jobStates.getOrDefault(jobId, CronJobState.empty());
        CronJobState newState =
                new CronJobState(
                        nextRunAt != null ? nextRunAt : oldState.nextRunAt(),
                        lastRunAt != null ? lastRunAt : oldState.lastRunAt(),
                        lastStatus != null ? lastStatus : oldState.lastStatus(),
                        lastError != null ? lastError : oldState.lastError());
        jobStates.put(jobId, newState);
    }

    /**
     * Record an execution history.
     */
    private void recordExecution(
            String jobId,
            CronJobStatus status,
            String error,
            CronJobTrigger trigger,
            String sessionId,
            String projectId) {
        CronExecutionRecord record =
                new CronExecutionRecord(
                        System.currentTimeMillis(),
                        status,
                        error,
                        trigger,
                        sessionId != null ? sessionId : "",
                        projectId != null ? projectId : "default");
        synchronized (historyLock) {
            List<CronExecutionRecord> records =
                    jobHistory.computeIfAbsent(jobId, k -> loadHistory(jobId));
            records.add(0, record);
            // Limit the number of history records
            if (records.size() > CRON_HISTORY_LIMIT) {
                records = new ArrayList<>(records.subList(0, CRON_HISTORY_LIMIT));
                jobHistory.put(jobId, records);
            }
            saveHistory(jobId, records);
        }
    }

    private void recordExecution(
            String jobId, CronJobStatus status, String error, CronJobTrigger trigger) {
        recordExecution(jobId, status, error, trigger, "", "default");
    }

    /**
     * Streams an incremental chunk/part to the target channel plugin.
     *
     * @param session   Target chat session
     * @param part      Incremental content part
     * @param startsNew Whether this part starts a new block
     */
    private void deliverStreamChunk(
            ChatSessionInfo session, ChatMessagePart part, boolean startsNew) {
        if (session == null || part == null) {
            return;
        }
        String channel = session.getChannel();
        if (channel == null
                || channel.isBlank()
                || SessionDefaults.DEFAULT_CHANNEL.equals(channel)) {
            return;
        }
        PluginRecord record = pluginManager.getPlugin(channel);
        if (record != null && record.instance != null) {
            try {
                record.instance.streamPartToSession(session.getId(), part, startsNew);
            } catch (Exception e) {
                LOGGER.log(
                        Level.WARNING,
                        "Failed to deliver stream chunk to channel: channel={0}, sessionId={1}",
                        new Object[] {channel, session.getId()});
            }
        }
    }

    /**
     * Delivers the final reply or finalizes streaming delivery on the target channel plugin.
     *
     * @param session Target chat session
     * @param text    Consolidated reply text content
     * @param mode    Configured delivery mode
     */
    private void deliverFinalReply(ChatSessionInfo session, String text, DeliveryMode mode) {
        String channel = session.getChannel();
        PluginRecord record = pluginManager.getPlugin(channel);
        if (record == null || record.instance == null) {
            return;
        }
        if (mode == DeliveryMode.STREAM && record.instance.supportsStreaming()) {
            LOGGER.log(
                    Level.INFO,
                    "Stream delivery completed for scheduled task: channel={0}, sessionId={1}",
                    new Object[] {channel, session.getId()});
            record.instance.onStreamCompleted(session.getId(), text);
        } else {
            LOGGER.log(
                    Level.INFO,
                    "Dispatching final reply to channel: channel={0}, sessionId={1}, mode={2}",
                    new Object[] {channel, session.getId(), mode});
            record.instance.replyToSession(session.getId(), text);
        }
    }

    // ======================== Hot Reload Handling ========================
    /**
     * Callback when ConfigManager detects external modification of cron-jobs.json and finishes hot reloading.
     *
     * <p>Reschedule all tasks: first cancel existing schedules, then re-register based on the latest configuration.
     */
    private synchronized void onCronJobsReloaded() {
        if (Boolean.TRUE.equals(suppressInternalSaveReload.get())) {
            LOGGER.log(
                    Level.FINE,
                    "Skipping cron scheduler reload during internal anchor session persistence");
            return;
        }
        LOGGER.info("External change detected in cron-jobs.json, starting to reschedule...");
        // 1. Cancel all existing schedules
        for (Map.Entry<String, ScheduledFuture<?>> entry : scheduledJobs.entrySet()) {
            ScheduledFuture<?> future = entry.getValue();
            if (future != null && !future.isDone()) {
                future.cancel(false);
            }
        }
        scheduledJobs.clear();
        // 2. Clear runtime state, prepare for reloading
        jobStates.clear();
        runningCounts.clear();
        // 3. Get latest configuration from ConfigManager memory state and reschedule
        List<CronJobSpec> jobs = configManager.getCronJobs();
        for (CronJobSpec job : jobs) {
            if (job.id() != null && !job.id().isBlank()) {
                jobStates.put(job.id(), CronJobState.empty());
                runningCounts.put(job.id(), 0);
            }
            if (started && job.enabled()) {
                try {
                    scheduleJob(job);
                } catch (Exception e) {
                    LOGGER.log(
                            Level.WARNING,
                            "Skipping invalid scheduled task after hot reload: id={0}, name={1}",
                            new Object[] {job.id(), job.name()});
                }
            }
        }
        LOGGER.log(
                Level.INFO,
                "cron-jobs.json hot reload complete, rescheduled {0} tasks",
                jobs.size());
    }

    private List<CronExecutionRecord> loadHistory(String jobId) {
        if (appContext != null && appContext.cronHistoryRepository() != null) {
            return appContext.cronHistoryRepository().loadHistory(jobId);
        }
        return new ArrayList<>();
    }

    private void saveHistory(String jobId, List<CronExecutionRecord> records) {
        if (appContext != null && appContext.cronHistoryRepository() != null) {
            appContext.cronHistoryRepository().saveHistory(jobId, records);
        }
    }

    private void deleteHistory(String jobId) {
        if (appContext != null && appContext.cronHistoryRepository() != null) {
            appContext.cronHistoryRepository().deleteHistory(jobId);
        }
    }
}
