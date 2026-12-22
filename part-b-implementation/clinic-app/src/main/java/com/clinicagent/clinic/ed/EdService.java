package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.AdvisorMode;
import com.clinicagent.clinic.ed.EdRecords.Diagnostics;
import com.clinicagent.clinic.ed.EdRecords.EventRecord;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import com.clinicagent.clinic.ed.EdRecords.StageStatus;
import com.clinicagent.clinic.history.DatabaseSizeGuard;
import com.clinicagent.clinic.simulation.ClinicModel;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.http.HttpStatus;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.TaskScheduler;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.server.ResponseStatusException;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Random;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.IntFunction;

/**
 * Owns ED runs: one live run at a time (played on the scheduler at a chosen speed, or stepped),
 * batch runs for comparisons, and storing every run's records in {@code ed_*} tables when it ends.
 * The live simulator lives in memory, like the clinic engine's run; a restart closes it as
 * INTERRUPTED. Separate from the clinic simulation: the two can run side by side.
 */
@Service
public class EdService {

    private static final Logger log = LoggerFactory.getLogger(EdService.class);

    public static final double MAX_SPEED = 120;
    static final Duration HEARTBEAT = Duration.ofMillis(250);
    static final int MAX_MINUTES_PER_BEAT = 10;

    private final EdConfig config;
    private final JdbcTemplate jdbc;
    private final TransactionTemplate tx;
    private final TaskScheduler scheduler;
    private final DatabaseSizeGuard sizeGuard;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private Live live;
    private EdAgentHook agent;
    private final java.util.concurrent.ExecutorService agentThread = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "ed-agent");
        t.setDaemon(true);
        return t;
    });

    /** Spending caps for the AI agent (US dollars), and how often it may wake. */
    public static final double AGENT_RUN_CAP_USD = 0.05;
    public static final double AGENT_DAY_CAP_USD = 0.50;
    public static final int AGENT_MAX_WAKES = 20;
    public static final int AGENT_MIN_GAP_MINUTES = 45;
    /** In a free run the agent also looks every hour, even when nothing triggered it. */
    public static final int AGENT_CHECK_EVERY_MINUTES = 60;
    /** Below this, one more wake could overshoot the cap, so the agent stops instead. */
    static final double AGENT_MIN_WAKE_BUDGET_USD = 0.002;

    private static final class Live {
        ClinicPlan plan = ClinicPlan.DEFAULT;
        long runId;
        EdSimulator sim;
        /** Run B: the same day (same patients) under another policy, advanced in lockstep with A. */
        Long mirrorRunId;
        EdSimulator mirror;
        /**
         * Run C: the AI agent's day. The same patients and rules as run B, plus the agent, so B vs C shows
         * what the agent itself adds. Made when the agent is turned on, caught up to B's minute (the
         * simulation is deterministic, so until then it is identical to B).
         */
        Long agentRunId;
        EdSimulator agentSim;
        Instant simStart;
        double speed;
        boolean autoTick;
        ScheduledFuture<?> scheduled;
        Instant lastBeat;
        double minutesDue;
        // The AI agent: off on every new run until a manager turns it on, confirming the cost.
        boolean agentOn;
        boolean agentUsed;
        boolean agentBusy;
        int agentWakes;
        int agentLastWake = -AGENT_MIN_GAP_MINUTES;
        double agentCost;
        String agentNote;
        /** How many of the acting run's events have been offered to the pager. */
        int pagerCursor;
    }

    /**
     * Free run: when the agent can run on this server, every new mirrored day starts with it on, in
     * its own day (run C), without a manager turning it on. The spending caps still apply.
     */
    @org.springframework.beans.factory.annotation.Value("${ed.agent.auto-start:false}")
    private boolean agentAutoStart;

    /** Tests: turn free run on or off. */
    public void setAgentAutoStart(boolean on) {
        this.agentAutoStart = on;
    }

    /** Installed by the agent component at startup; null in a server without it. */
    public void setAgent(EdAgentHook agent) {
        this.agent = agent;
    }

    public EdService(EdConfig config, JdbcTemplate jdbc, TransactionTemplate tx, TaskScheduler scheduler,
                     DatabaseSizeGuard sizeGuard, Clock clock) {
        this.config = config;
        this.jdbc = jdbc;
        this.tx = tx;
        this.scheduler = scheduler;
        this.sizeGuard = sizeGuard;
        this.clock = clock;
    }

    private EdPager pager = (runId, clock, event) -> { };

    /** The on-call pager (see {@link EdPager}); set by Spring, a no-op until then. */
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    public void setPager(EdPager pager) {
        if (pager != null) this.pager = pager;
    }

    public ClinicPlan planFor(long id) {
        lock.lock();
        try {
            if (live != null && (live.runId==id || Objects.equals(live.mirrorRunId,id) || Objects.equals(live.agentRunId,id))) return live.plan;
        } finally { lock.unlock(); }
        return ClinicPlan.parse(jdbc.queryForObject("select clinic_plan::text from ed_runs where id=?", String.class,id));
    }

    public EdConfig configFor(long id) {
        lock.lock();
        try {
            if (live != null && (live.runId==id || Objects.equals(live.mirrorRunId,id) || Objects.equals(live.agentRunId,id))) return live.sim.config();
        } finally { lock.unlock(); }
        return planFor(id).apply(config);
    }

    public EdConfig config() {
        return config;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void closeInterruptedRuns() {
        int closed = jdbc.update("update ed_runs set status = 'INTERRUPTED', stopped_at = now() where status = 'RUNNING'");
        if (closed > 0) log.warn("{} ED run(s) were still running at startup, marked INTERRUPTED", closed);
    }

    // ------------------------------------------------------------------ live runs

    public record StartRequest(Long seed, Double traffic, Diagnostics diagnostics, AdvisorMode advisor, Double speed,
                               Boolean autoTick, Policy mirror, ClinicPlan clinicPlan) {
        public StartRequest(Long seed, Double traffic, Diagnostics diagnostics, AdvisorMode advisor, Double speed, Boolean autoTick, Policy mirror) {
            this(seed,traffic,diagnostics,advisor,speed,autoTick,mirror,null);
        }
        public StartRequest(Long seed, Double traffic, Diagnostics diagnostics, AdvisorMode advisor, Double speed, Boolean autoTick) {
            this(seed, traffic, diagnostics, advisor, speed, autoTick, null);
        }
    }

    public record RunStatus(Long runId, boolean live, boolean running, String status, Long seed, Double traffic,
                            Policy policy, Double speed, EdViews.Time now, String simDate, int horizonMinute,
                            String configVersion, String configHash, String notice, Long mirrorRunId, Long mirrorOf,
                            boolean agentUsed, Long agentRunId) {
    }

    public RunStatus start(StartRequest request, String user) {
        lock.lock();
        try {
            if (live != null) throw new ResponseStatusException(HttpStatus.CONFLICT, "An ED run is already going, stop it first");
            long seed = request.seed() != null ? request.seed() : new Random().nextLong(1, 10_000_000);
            double traffic = request.traffic() != null ? request.traffic() : 1.0;
            if (traffic < 0.5 || traffic > 3.0) throw bad("traffic must be between 0.5 and 3.0");
            double speed = request.speed() != null ? request.speed() : 30;
            checkSpeed(speed);
            Policy policy = new Policy(request.diagnostics() != null ? request.diagnostics() : Diagnostics.SEQUENTIAL,
                    request.advisor() != null ? request.advisor() : AdvisorMode.SUGGEST);
            Instant simStart = simStart();
            EdRules rules = currentRules();
            ClinicPlan plan = request.clinicPlan()==null ? ClinicPlan.DEFAULT : request.clinicPlan();
            EdConfig dayConfig = plan.apply(config);
            EdSimulator sim = new EdSimulator(dayConfig, EdInputs.generate(dayConfig, seed, traffic), policy, rules);
            long runId = insertRun("LIVE", null, seed, traffic, policy, rules, simStart, "RUNNING", user, plan, dayConfig);
            Live l = new Live();
            l.plan = plan;
            l.runId = runId;
            l.sim = sim;
            l.simStart = simStart;
            l.speed = speed;
            l.autoTick = request.autoTick() == null || request.autoTick();
            if (request.mirror() != null) {
                l.mirror = new EdSimulator(dayConfig, sim.inputs(), request.mirror(), rules);
                l.mirrorRunId = insertRun("LIVE", null, seed, traffic, request.mirror(), rules, simStart, "RUNNING", user, plan, dayConfig);
                jdbc.update("update ed_runs set mirror_of = ? where id = ?", runId, l.mirrorRunId);
                log.info("ED run {} mirrors run {} (same patients) with policy {}", l.mirrorRunId, runId, request.mirror());
            }
            sim.restrictTools(plan.deniedTools());
            if (l.mirror != null) l.mirror.restrictTools(plan.deniedTools());
            live = l;
            if (agentAutoStart && l.mirror != null && agent != null && agent.unavailableReason().isEmpty()
                    && agentCostToday() < AGENT_DAY_CAP_USD - AGENT_MIN_WAKE_BUDGET_USD) {
                turnAgentOn(l, "free run");
            }
            if (l.autoTick) {
                l.lastBeat = clock.instant();
                l.scheduled = scheduler.scheduleAtFixedRate(this::heartbeat, HEARTBEAT);
            }
            log.info("ED run {} started: seed {}, traffic {}×, policy {}, speed {}×", runId, seed, traffic, policy, speed);
            return status(l);
        } finally {
            lock.unlock();
        }
    }

    public RunStatus stop() {
        lock.lock();
        try {
            Live l = requireLive();
            finish(l, "STOPPED");
            return runStatus(l.runId);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Throws the live run away without storing anything and starts it again from 08:00 with the
     * same seed and settings, so the day replays from zero.
     */
    public RunStatus restart(String user) {
        lock.lock();
        try {
            Live l = requireLive();
            if (l.scheduled != null) l.scheduled.cancel(false);
            Policy mirror = l.mirror == null ? null : l.mirror.policy();
            StartRequest same = jdbc.queryForObject(
                    "select seed, traffic, diagnostics_policy, advisor_mode from ed_runs where id = ?",
                    (rs, i) -> new StartRequest(rs.getLong(1), rs.getDouble(2), Diagnostics.valueOf(rs.getString(3)),
                            AdvisorMode.valueOf(rs.getString(4)), l.speed, l.autoTick, mirror, l.plan), l.runId);
            live = null;
            jdbc.update("delete from ed_runs where id = ?", l.runId);
            log.info("ED run {} discarded at simulated minute {} and restarted from zero", l.runId, l.sim.now());
            return start(same, user);
        } finally {
            lock.unlock();
        }
    }

    /**
     * Deletes the stored live runs that have ended, with their patients, stages, events and
     * findings (cascade). The run going now and the comparisons are kept.
     */
    public int deleteStoredRuns() {
        lock.lock();
        try {
            int deleted = jdbc.update("delete from ed_runs where mode = 'LIVE' and status <> 'RUNNING'");
            log.info("Deleted {} stored ED runs", deleted);
            return deleted;
        } finally {
            lock.unlock();
        }
    }

    /** Plays {@code minutes} simulated minutes right now (manual runs, tests, demos). */
    public RunStatus step(int minutes) {
        lock.lock();
        try {
            Live l = requireLive();
            int target = l.sim.now() + minutes;
            while (l.sim.now() < target && !finished(l)) {
                advance(l, Math.min(target, l.sim.now() + 5));
                if (!finished(l)) maybeWakeAgent(l, true);
            }
            if (finished(l)) {
                finish(l, "COMPLETED");
                return runStatus(l.runId);
            }
            return status(l);
        } finally {
            lock.unlock();
        }
    }

    public RunStatus speed(double speed) {
        checkSpeed(speed);
        lock.lock();
        try {
            Live l = requireLive();
            l.speed = speed;
            return status(l);
        } finally {
            lock.unlock();
        }
    }

    void heartbeat() {
        lock.lock();
        try {
            Live l = live;
            if (l == null) return;
            Instant beat = clock.instant();
            if (l.agentBusy) {
                // The simulated clock waits while the agent decides, so its thinking time costs the day nothing.
                l.lastBeat = beat;
                return;
            }
            l.minutesDue += Duration.between(l.lastBeat, beat).toMillis() / 60_000.0 * l.speed;
            l.lastBeat = beat;
            int whole = (int) Math.min(MAX_MINUTES_PER_BEAT, Math.floor(l.minutesDue));
            if (whole <= 0) return;
            l.minutesDue -= whole;
            advance(l, l.sim.now() + whole);
            if (finished(l)) finish(l, "COMPLETED");
            else maybeWakeAgent(l, false);
        } catch (RuntimeException e) {
            log.error("ED heartbeat failed, stopping the run", e);
            if (live != null) finish(live, "STOPPED");
        } finally {
            lock.unlock();
        }
    }

    public RunStatus status() {
        lock.lock();
        try {
            if (live != null) return status(live);
        } finally {
            lock.unlock();
        }
        Long last = jdbc.query("select id from ed_runs where mode = 'LIVE' and mirror_of is null order by id desc limit 1",
                rs -> rs.next() ? rs.getLong(1) : null);
        return last == null ? new RunStatus(null, false, false, null, null, null, null, null, null, null,
                config.clock().horizonMinutes(), config.version(), config.hash(), config.notice(), null, null, false, null) : runStatus(last);
    }

    // ------------------------------------------------------------------ the AI agent

    public record AgentStatus(boolean available, String unavailableReason, String model, boolean runGoing, Long actingRunId,
                              boolean on, boolean thinking, int wakes, int maxWakes, double costUsd, double runCapUsd,
                              double costTodayUsd, double dayCapUsd, String note, String mode) {
    }

    public AgentStatus agentStatus() {
        lock.lock();
        try {
            Optional<String> why = agent == null ? Optional.of("No AI agent is installed on this server") : agent.unavailableReason();
            Live l = live;
            return new AgentStatus(why.isEmpty(), why.orElse(null), agent == null ? null : agent.model(), l != null,
                    l == null ? null : actingId(l), l != null && l.agentOn, l != null && l.agentBusy,
                    l == null ? 0 : l.agentWakes, AGENT_MAX_WAKES, l == null ? 0 : round6(l.agentCost), AGENT_RUN_CAP_USD,
                    round6(agentCostToday()), AGENT_DAY_CAP_USD, l == null ? null : l.agentNote,
                    agent == null ? null : agent.actsOnItsOwnDay() ? "ACTOR" : "ADVISOR");
        } finally {
            lock.unlock();
        }
    }

    /**
     * Turns the AI agent on or off for the run going. Turning it on spends money (Claude API), so it
     * needs the server flag and key, a run going, and the manager's explicit confirmation of the cost.
     * It is off again on every new run and after a restart.
     */
    public AgentStatus setAgent(boolean on, boolean costConfirmed, String user) {
        lock.lock();
        try {
            Live l = requireLive();
            if (on) {
                Optional<String> why = agent == null ? Optional.of("No AI agent is installed on this server") : agent.unavailableReason();
                if (why.isPresent()) throw new ResponseStatusException(HttpStatus.CONFLICT, why.get());
                if (!costConfirmed) throw bad("Turning the AI agent on calls the Claude API and costs money: confirm the cost first");
                if (agentCostToday() >= AGENT_DAY_CAP_USD - AGENT_MIN_WAKE_BUDGET_USD)
                    throw new ResponseStatusException(HttpStatus.CONFLICT, "Today's AI agent spending cap of $%.2f is reached"
                            .formatted(AGENT_DAY_CAP_USD));
                turnAgentOn(l, user);
            } else {
                l.agentOn = false;
                l.agentNote = "Turned off by " + user + " at " + clock(l.simStart).apply(l.sim.now());
            }
            log.info("ED agent {} for run {} by {}", on ? "on" : "off", actingId(l), user);
        } finally {
            lock.unlock();
        }
        return agentStatus();
    }

    /** Turns the agent on, making its own day (run C) first when the day is mirrored. Lock held. */
    private void turnAgentOn(Live l, String by) {
        if (l.mirror != null && l.agentSim == null && agent != null && agent.actsOnItsOwnDay()) {
            l.agentSim = new EdSimulator(l.sim.config(), l.mirror.inputs(), l.mirror.policy(), l.mirror.rules());
            l.agentSim.restrictTools(l.plan.deniedTools());
            l.agentSim.advanceTo(l.mirror.now());
            l.agentRunId = insertRun("LIVE", null, l.mirror.inputs().seed(), l.mirror.inputs().traffic(), l.mirror.policy(), l.mirror.rules(),
                    l.simStart, "RUNNING", by, l.plan, l.sim.config());
            jdbc.update("update ed_runs set mirror_of = ? where id = ?", l.runId, l.agentRunId);
            l.pagerCursor = l.agentSim.eventsFrom(0).size();
            log.info("ED run {} is the AI agent's day: run {} plus the agent", l.agentRunId, l.mirrorRunId);
        }
        jdbc.update("update ed_runs set agent_enabled_by = ? where id = ?", by, actingId(l));
        l.agentNote = (by.equals("free run") ? "Running on its own (free run)" : "Turned on by " + by) + " at "
                + clock(l.simStart).apply(l.sim.now());
        l.agentOn = true;
        l.agentUsed = true;
    }

    /** Wakes the agent when something is worth a look: a queue forming, or someone waiting long for a clinician. */
    private void maybeWakeAgent(Live l, boolean synchronous) {
        if (!l.agentOn || l.agentBusy || agent == null) return;
        EdSimulator sim = actingSim(l);
        int now = sim.now();
        if (l.agentWakes >= AGENT_MAX_WAKES || now - l.agentLastWake < AGENT_MIN_GAP_MINUTES) return;
        String found = agentTrigger(sim);
        if (found == null && now - l.agentLastWake >= AGENT_CHECK_EVERY_MINUTES) found = "the regular hourly check";
        if (found == null) return;
        String trigger = found;
        double budget = Math.min(AGENT_RUN_CAP_USD - l.agentCost, AGENT_DAY_CAP_USD - agentCostToday());
        if (budget < AGENT_MIN_WAKE_BUDGET_USD) {
            l.agentOn = false;
            l.agentNote = "Stopped at %s: the spending cap is reached ($%.4f this run)".formatted(clock(l.simStart).apply(now), l.agentCost);
            sim.agentNote(l.agentNote);
            return;
        }
        l.agentBusy = true;
        l.agentLastWake = now;
        long runId = actingId(l);
        if (synchronous) {
            completeWake(l, sim, now, trigger, runAgent(runId, trigger, budget));
        } else {
            agentThread.submit(() -> {
                EdAgentHook.WakeResult result = runAgent(runId, trigger, budget);
                lock.lock();
                try {
                    if (live == l) completeWake(l, sim, now, trigger, result);
                    else l.agentBusy = false;
                } finally {
                    lock.unlock();
                }
            });
        }
    }

    private EdAgentHook.WakeResult runAgent(long runId, String trigger, double budget) {
        try {
            return agent.wake(runId, trigger, budget);
        } catch (RuntimeException e) {
            log.warn("ED agent wake failed: {}", e.toString());
            String why = String.valueOf(e.getMessage()).contains("daily quota") ? "the model's free daily quota is used up"
                    : String.valueOf(e.getMessage()).contains(" 429") ? "the model's rate limit was reached"
                    : e.getClass().getSimpleName();
            return new EdAgentHook.WakeResult(0, 0, 0, 0, FAILED_CALL + " (" + why + "), nothing was changed");
        }
    }

    /** A wake whose model call failed changed nothing and cost nothing, so it does not count toward the wake limit. */
    static final String FAILED_CALL = "The agent call failed";

    private void completeWake(Live l, EdSimulator sim, int minute, String trigger, EdAgentHook.WakeResult r) {
        l.agentBusy = false;
        if (r.stopAgent()) l.agentOn = false;
        if (!r.note().startsWith(FAILED_CALL)) l.agentWakes++;
        l.agentCost += r.costUsd();
        l.lastBeat = clock.instant();
        l.agentNote = r.note();
        sim.agentNote("Woke (%s): %s · %d tool call%s · $%.4f".formatted(trigger, r.note(), r.toolCalls(),
                r.toolCalls() == 1 ? "" : "s", r.costUsd()));
        jdbc.update("""
                insert into ed_agent_calls (run_id, sim_minute, model, trigger, input_tokens, output_tokens, cost_usd, tool_calls, note)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)""", actingId(l), minute, agent.model(), trigger, r.inputTokens(), r.outputTokens(),
                r.costUsd(), r.toolCalls(), r.note());
    }

    /** Null when nothing is worth waking the agent for. */
    static String agentTrigger(EdSimulator sim) {
        int now = sim.now();
        Map<String, Integer> waiting = new LinkedHashMap<>();
        int longestToClinician = 0;
        for (StageRecord st : sim.records().stages()) {
            if (st.status() != StageStatus.WAITING || st.readyMinute() == null) continue;
            if (sim.config().stages().get(st.stage()).kind() != EdConfig.Kind.SERVICE) continue;
            waiting.merge(st.stage(), 1, Integer::sum);
            if (st.stage().equals("FIRST_ASSESSMENT")) longestToClinician = Math.max(longestToClinician, now - st.readyMinute());
        }
        if (longestToClinician >= 60) return "a patient has waited %d min for a first clinician".formatted(longestToClinician);
        return waiting.entrySet().stream().filter(e -> e.getValue() >= 3).findFirst()
                .map(e -> "%d waiting for %s".formatted(e.getValue(), sim.config().stages().get(e.getKey()).label()))
                .orElse(null);
    }

    /** The last finished AI-improved live day (the rule designer reads it), if any. */
    public Optional<Long> lastFinishedAiDay() {
        // Run B of the latest finished mirrored day: the rules alone (run C, the acting agent's copy, is the second mirror).
        return jdbc.query("""
                select (select m.id from ed_runs m where m.mirror_of = r.id order by m.id limit 1) as b
                from ed_runs r where r.mode = 'LIVE' and r.mirror_of is null and r.status = 'COMPLETED'
                    and exists (select 1 from ed_runs m where m.mirror_of = r.id and m.diagnostics_policy = 'SMART' and m.advisor_mode = 'AUTO')
                order by r.id desc limit 1""", (rs, i) -> rs.getLong(1)).stream().findFirst();
    }

    /** What the agent may still spend today under the daily cap (the rule designer shares it). */
    public double agentBudgetLeftToday() {
        return Math.max(0, AGENT_DAY_CAP_USD - agentCostToday());
    }

    /** Logs one agent call that is not a live wake (the rule designer), so it counts toward the daily cap. */
    public void recordAgentCall(Long runId, String model, String trigger, EdAgentHook.WakeResult r) {
        jdbc.update("""
                insert into ed_agent_calls (run_id, sim_minute, model, trigger, input_tokens, output_tokens, cost_usd, tool_calls, note)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?)""", runId, 0, model, trigger, r.inputTokens(), r.outputTokens(), r.costUsd(),
                r.toolCalls(), r.note());
    }

    private double agentCostToday() {
        Double v = jdbc.queryForObject("select coalesce(sum(cost_usd), 0) from ed_agent_calls where created_at >= ?", Double.class,
                Timestamp.from(clock.instant().atZone(ClinicModel.ZONE).toLocalDate().atStartOfDay(ClinicModel.ZONE).toInstant()));
        return v == null ? 0 : v;
    }

    private static long actingId(Live l) {
        return l.agentSim != null ? l.agentRunId : l.mirror != null ? l.mirrorRunId : l.runId;
    }

    private static EdSimulator actingSim(Live l) {
        return l.agentSim != null ? l.agentSim : l.mirror != null ? l.mirror : l.sim;
    }

    private static double round6(double v) {
        return Math.round(v * 1_000_000) / 1_000_000.0;
    }

    // ------------------------------------------------------------------ operational actions

    /** Who asked for an action: the advisor, a manager (with their login) or the AI agent. */
    public record Actor(String kind, String name) {
        String label() {
            return kind;
        }
    }

    public record ActionOutcome(boolean executed, String message, Long runId, EdViews.Time simTime) {
    }

    /*
     * With a mirrored day, run A is the untouched regular day: improvements (opening a station,
     * routing, suggestions) act on run B only. A change in staff availability is something that
     * happens to the department (a nurse called away), so it is applied to both runs, keeping the
     * two days comparable; the result reported is run B's.
     */

    public ActionOutcome openStation(String stationId, String reason, Actor actor) {
        return act(actor, sim -> sim.openStation(stationId, actor.label(), withName(reason, actor)));
    }

    /** The AI agent keeps one person on one stage for a while (run C only). */
    public ActionOutcome focusStaff(String staffId, String stage, Integer minutes, String reason, Actor actor) {
        return act(actor, sim -> sim.focusStaff(staffId, stage, minutes, actor.label(), withName(reason, actor)));
    }

    /** The AI agent pages the next on-call doctor now (run C only). */
    public ActionOutcome pageOnCall(String reason, Actor actor) {
        return act(actor, sim -> sim.pageOnCall(actor.label(), withName(reason, actor)));
    }

    public ActionOutcome setAvailability(String resourceId, boolean available, String reason, Actor actor) {
        lock.lock();
        try {
            if (live != null && live.mirror != null) {
                live.sim.setAvailability(resourceId, available, actor.label(), withName(reason, actor));
                if (live.agentSim != null) live.agentSim.setAvailability(resourceId, available, actor.label(), withName(reason, actor));
            }
            return act(new Actor("MANAGER", null), sim -> sim.setAvailability(resourceId, available, actor.label(), withName(reason, actor)));
        } finally {
            lock.unlock();
        }
    }

    public ActionOutcome routePatient(String patientId, String stage, String reason, Actor actor) {
        return act(actor, sim -> sim.routePatient(patientId, stage, actor.label(), withName(reason, actor)));
    }

    public ActionOutcome suggest(String text, Actor actor) {
        return act(actor, sim -> sim.suggest(actor.label(), withName(text, actor)));
    }

    /** The AI agent acts on its own day (run C) when there is one, everyone else on run B (else the live run). */
    private ActionOutcome act(Actor actor, java.util.function.Function<EdSimulator, EdSimulator.ActionResult> action) {
        lock.lock();
        try {
            if (live == null) return new ActionOutcome(false, "no ED run is in progress", null, null);
            boolean agentDay = "AGENT".equals(actor.kind()) && live.agentSim != null;
            EdSimulator target = agentDay ? live.agentSim : live.mirror != null ? live.mirror : live.sim;
            long targetId = agentDay ? live.agentRunId : live.mirror != null ? live.mirrorRunId : live.runId;
            EdSimulator.ActionResult result = action.apply(target);
            int now = target.now();
            return new ActionOutcome(result.executed(), result.message(), targetId,
                    new EdViews.Time(now, clock(live.simStart).apply(now)));
        } finally {
            lock.unlock();
        }
    }

    private static String withName(String text, Actor actor) {
        if (text == null) return null;
        return actor.name() == null || text.strip().length() < 10 ? text : text.strip() + " [" + actor.name() + "]";
    }

    /** The agent's tools that cannot work now in a live run, with why (none when the run is not live). */
    public Map<String, String> blockedAgentTools(long runId) {
        lock.lock();
        try {
            if (live == null) return Map.of();
            EdSimulator sim = Objects.equals(live.agentRunId, runId) ? live.agentSim
                    : Objects.equals(live.mirrorRunId, runId) ? live.mirror : live.runId == runId ? live.sim : null;
            return sim == null ? Map.of() : sim.blockedAgentTools();
        } finally {
            lock.unlock();
        }
    }

    /** On-call doctors and staff kept on one stage in a live run, for the agent's picture of the state. */
    public List<String> agentFacts(long runId) {
        lock.lock();
        try {
            if (live == null) return List.of();
            EdSimulator sim = Objects.equals(live.agentRunId, runId) ? live.agentSim
                    : Objects.equals(live.mirrorRunId, runId) ? live.mirror : live.runId == runId ? live.sim : null;
            return sim == null ? List.of() : sim.agentFacts();
        } finally {
            lock.unlock();
        }
    }

    /** The live simulated time, for logging agent actions; null if no run is going. */
    public Instant liveSimTime() {
        lock.lock();
        try {
            return live == null ? null : live.simStart.plus(Duration.ofMinutes(live.sim.now()));
        } finally {
            lock.unlock();
        }
    }

    // ------------------------------------------------------------------ reading a run

    /** A run's records and its clock, from memory if it is the live run, else from the database. */
    public record RunView(long runId, boolean live, RunRecords records, int nowMinute, IntFunction<String> clock,
                          List<EdSimulator.ResourceView> resources, List<String> openExceptions, boolean finished) {
    }

    public Optional<RunView> view(long runId) {
        lock.lock();
        try {
            if (live != null && (live.runId == runId || Objects.equals(live.mirrorRunId, runId)
                    || Objects.equals(live.agentRunId, runId))) {
                EdSimulator sim = live.runId == runId ? live.sim : Objects.equals(live.mirrorRunId, runId) ? live.mirror : live.agentSim;
                return Optional.of(new RunView(runId, true, sim.records(), sim.now(), clock(live.simStart),
                        sim.resources(), sim.openExceptions(), sim.finished()));
            }
        } finally {
            lock.unlock();
        }
        return load(runId);
    }

    /** Run metrics for all patients and per route and priority slice, in simulated minutes. */
    public record MetricsView(EdViews.Time at, boolean live, String notice, EdMetrics.RunMetrics all,
                              Map<String, EdMetrics.RunMetrics> slices) {
    }

    public Optional<MetricsView> metrics(long runId) {
        return view(runId).map(v -> {
            EdConfig config = configFor(runId);
            Map<String, java.util.function.Predicate<PatientRecord>> slices = new LinkedHashMap<>();
            slices.put("Route: assessment only", p -> EdInputs.NO_DIAGNOSTICS.equals(p.pathway()));
            slices.put("Route: with diagnostics", p -> EdInputs.WITH_DIAGNOSTICS.equals(p.pathway()));
            slices.put("Route: X-ray only", p -> EdInputs.XRAY_ONLY.equals(p.pathway()));
            slices.put("Priority levels 1–2", p -> p.level() <= 2);
            slices.put("Priority level 3", p -> p.level() == 3);
            slices.put("Priority levels 4–5", p -> p.level() >= 4);
            Map<String, EdMetrics.RunMetrics> bySlice = new LinkedHashMap<>();
            slices.forEach((name, test) -> bySlice.put(name, EdMetrics.of(config, v.records(), v.nowMinute(), test)));
            return new MetricsView(new EdViews.Time(v.nowMinute(), v.clock().apply(v.nowMinute())), v.live(), config.notice(),
                    EdMetrics.of(config, v.records(), v.nowMinute()), bySlice);
        });
    }

    /** The run that operational actions and the agent work on: run B of a mirrored day, else the live run. */
    public Optional<Long> actingRunId() {
        lock.lock();
        try {
            if (live != null) return Optional.of(actingId(live));
        } finally {
            lock.unlock();
        }
        return Optional.empty();
    }

    /** The live run's id, or the latest run's, for "current run" views. */
    public Optional<Long> currentRunId() {
        lock.lock();
        try {
            if (live != null) return Optional.of(live.runId);
        } finally {
            lock.unlock();
        }
        return Optional.ofNullable(jdbc.query("select id from ed_runs where mode = 'LIVE' and mirror_of is null order by id desc limit 1",
                rs -> rs.next() ? rs.getLong(1) : null));
    }

    public record RunSummary(long id, String mode, Long comparisonId, long seed, double traffic, Policy policy,
                             String status, Instant startedAt, Instant stoppedAt, int patients, Long mirrorOf, Long mirrorRunId,
                             boolean agentUsed) {
    }

    public List<RunSummary> runs(int limit) {
        return jdbc.query("""
                select r.*, (select count(*) from ed_patients p where p.run_id = r.id) as patients,
                       (select m.id from ed_runs m where m.mirror_of = r.id order by m.id limit 1) as mirror_run_id
                from ed_runs r order by r.id desc limit ?
                """, (rs, i) -> new RunSummary(rs.getLong("id"), rs.getString("mode"),
                (Long) rs.getObject("comparison_id"), rs.getLong("seed"), rs.getDouble("traffic"),
                new Policy(Diagnostics.valueOf(rs.getString("diagnostics_policy")), AdvisorMode.valueOf(rs.getString("advisor_mode"))),
                rs.getString("status"), rs.getTimestamp("started_at").toInstant(),
                rs.getTimestamp("stopped_at") == null ? null : rs.getTimestamp("stopped_at").toInstant(), rs.getInt("patients"),
                (Long) rs.getObject("mirror_of"), (Long) rs.getObject("mirror_run_id"), rs.getString("agent_enabled_by") != null), limit);
    }

    public RunStatus runStatus(long runId) {
        lock.lock();
        try {
            if (live != null && live.runId == runId) return status(live);
            if (live != null && Objects.equals(live.mirrorRunId, runId)) return mirrorStatus(live);
            if (live != null && Objects.equals(live.agentRunId, runId))
                return status(live, live.agentSim, live.agentRunId, null, live.runId);
        } finally {
            lock.unlock();
        }
        Long mirrorRunId = jdbc.query("select id from ed_runs where mirror_of = ? order by id limit 1",
                rs -> rs.next() ? rs.getLong(1) : null, runId);
        // Run C, the AI agent's day, is the second run mirroring the same day.
        Long agentRunId = jdbc.query("select id from ed_runs where mirror_of = ? order by id offset 1 limit 1",
                rs -> rs.next() ? rs.getLong(1) : null, runId);
        return jdbc.query("select * from ed_runs where id = ?", rs -> {
            if (!rs.next()) throw new ResponseStatusException(HttpStatus.NOT_FOUND, "ED run " + runId + " not found");
            Instant simStart = rs.getTimestamp("sim_started_at").toInstant();
            int now = (int) Duration.between(simStart, rs.getTimestamp("sim_now").toInstant()).toMinutes();
            return new RunStatus(runId, false, false, rs.getString("status"), rs.getLong("seed"), rs.getDouble("traffic"),
                    new Policy(Diagnostics.valueOf(rs.getString("diagnostics_policy")), AdvisorMode.valueOf(rs.getString("advisor_mode"))),
                    null, new EdViews.Time(now, clock(simStart).apply(now)), simStart.atZone(ClinicModel.ZONE).toLocalDate().toString(),
                    rs.getInt("horizon_minutes"), rs.getString("config_version"), rs.getString("config_hash"), config.notice(),
                    mirrorRunId, (Long) rs.getObject("mirror_of"), rs.getString("agent_enabled_by") != null, agentRunId);
        }, runId);
    }

    // ------------------------------------------------------------------ batch runs and storage

    /** Stores a finished simulator as a run (batch runs of a comparison). Returns the run id. */
    /**
     * Stores a comparison's runs as header rows only (seed, traffic, policy, config hash). The
     * simulation is deterministic, so their patients, stages and events are rebuilt on demand by
     * {@link #replay}: identical to what the comparison computed, at a few hundred bytes per run.
     */
    public List<Long> storeBatchHeaders(List<EdSimulator> sims, Long comparisonId, String user) {
        Instant simStart = simStart();
        return tx.execute(status -> sims.stream().map(sim -> {
            long runId = insertRun("BATCH", comparisonId, sim.inputs().seed(), sim.inputs().traffic(), sim.policy(), sim.rules(), simStart,
                    "COMPLETED", user);
            jdbc.update("update ed_runs set sim_now = ?, stopped_at = ? where id = ?", ts(simStart, sim.now()),
                    Timestamp.from(clock.instant()), runId);
            return runId;
        }).toList());
    }

    public boolean historyWritesAllowed() {
        return sizeGuard.historyWritesAllowed();
    }

    private void finish(Live l, String status) {
        if (l.scheduled != null) l.scheduled.cancel(false);
        live = null;
        tx.executeWithoutResult(s -> {
            writeRecords(l.runId, l.sim, l.simStart, status);
            if (l.mirror != null) writeRecords(l.mirrorRunId, l.mirror, l.simStart, status);
            if (l.agentSim != null) writeRecords(l.agentRunId, l.agentSim, l.simStart, status);
        });
        log.info("ED run {} {} at simulated minute {}", l.runId, status.toLowerCase(), l.sim.now());
    }

    private void writeRecords(long runId, EdSimulator sim, Instant simStart, String status) {
        jdbc.update("update ed_runs set status = ?, sim_now = ?, stopped_at = ? where id = ?", status,
                ts(simStart, sim.now()), Timestamp.from(clock.instant()), runId);
        if (!sizeGuard.historyWritesAllowed()) {
            log.warn("ED run {}: history writes are paused by the database size guard, records not stored", runId);
            jdbc.update("insert into ed_events (run_id, sim_time, type, actor, detail) values (?, ?, 'NOT_STORED', 'SYSTEM', ?)",
                    runId, ts(simStart, sim.now()), "Records not stored: the database size guard has paused history writes");
            return;
        }
        RunRecords r = sim.records();
        jdbc.batchUpdate("""
                insert into ed_patients (run_id, patient_id, priority_level, pathway, route_revealed, arrived_at,
                    triage_started_at, first_clinician_at, departed_at, outcome, reason)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", r.patients(), 500, (ps, p) -> {
            ps.setLong(1, runId);
            ps.setString(2, p.patientId());
            ps.setInt(3, p.level());
            ps.setString(4, p.pathway());
            ps.setBoolean(5, p.routeRevealed());
            ps.setTimestamp(6, ts(simStart, p.arrivalMinute()));
            ps.setTimestamp(7, ts(simStart, p.triageStartMinute()));
            ps.setTimestamp(8, ts(simStart, p.firstClinicianMinute()));
            ps.setTimestamp(9, ts(simStart, p.departedMinute()));
            ps.setString(10, p.outcome().name());
            ps.setString(11, p.reason());
        });
        jdbc.batchUpdate("""
                insert into ed_stage_records (run_id, patient_id, stage, stage_order, status, prerequisites, ready_at,
                    started_at, ended_at, staff_id, station_id, delay_reason)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""", r.stages(), 500, (ps, s) -> {
            ps.setLong(1, runId);
            ps.setString(2, s.patientId());
            ps.setString(3, s.stage());
            ps.setInt(4, s.order());
            ps.setString(5, s.status().name());
            ps.setString(6, String.join(",", s.prerequisites()));
            ps.setTimestamp(7, ts(simStart, s.readyMinute()));
            ps.setTimestamp(8, ts(simStart, s.startedMinute()));
            ps.setTimestamp(9, ts(simStart, s.endedMinute()));
            ps.setString(10, s.staffId());
            ps.setString(11, s.stationId());
            ps.setString(12, s.delayReason());
        });
        jdbc.batchUpdate("""
                insert into ed_events (run_id, sim_time, type, patient_id, stage, resource_id, actor, detail)
                values (?, ?, ?, ?, ?, ?, ?, ?)""", r.events(), 500, (ps, e) -> {
            ps.setLong(1, runId);
            ps.setTimestamp(2, ts(simStart, e.minute()));
            ps.setString(3, e.type());
            ps.setString(4, e.patientId());
            ps.setString(5, e.stage());
            ps.setString(6, e.resourceId());
            ps.setString(7, e.actor());
            ps.setString(8, e.detail());
        });
    }

    private Optional<RunView> load(long runId) {
        List<Object[]> run = jdbc.query("""
                select sim_started_at, sim_now, mode, seed, traffic, diagnostics_policy, advisor_mode, config_hash, rules::text
                from ed_runs where id = ?""",
                (rs, i) -> new Object[] {rs.getTimestamp(1).toInstant(), rs.getTimestamp(2).toInstant(), rs.getString(3),
                        rs.getLong(4), rs.getDouble(5), rs.getString(6), rs.getString(7), rs.getString(8), rs.getString(9)}, runId);
        if (run.isEmpty()) return Optional.empty();
        Object[] r = run.getFirst();
        Instant simStart = (Instant) r[0];
        if ("BATCH".equals(r[2])) {
            return Optional.of(replay(runId, simStart, (long) r[3], (double) r[4],
                    new Policy(Diagnostics.valueOf((String) r[5]), AdvisorMode.valueOf((String) r[6])), (String) r[7], rulesFrom((String) r[8])));
        }
        int now = minute(simStart, (Instant) run.getFirst()[1]);
        List<PatientRecord> patients = jdbc.query("select * from ed_patients where run_id = ? order by arrived_at, patient_id",
                (rs, i) -> new PatientRecord(rs.getString("patient_id"), rs.getInt("priority_level"), rs.getString("pathway"),
                        rs.getBoolean("route_revealed"), minute(simStart, rs.getTimestamp("arrived_at")),
                        minuteOrNull(simStart, rs.getTimestamp("triage_started_at")),
                        minuteOrNull(simStart, rs.getTimestamp("first_clinician_at")),
                        minuteOrNull(simStart, rs.getTimestamp("departed_at")), Outcome.valueOf(rs.getString("outcome")),
                        rs.getString("reason")), runId);
        List<StageRecord> stages = jdbc.query("select * from ed_stage_records where run_id = ? order by id",
                (rs, i) -> new StageRecord(rs.getString("patient_id"), rs.getString("stage"), rs.getInt("stage_order"),
                        StageStatus.valueOf(rs.getString("status")),
                        rs.getString("prerequisites").isEmpty() ? List.of() : Arrays.asList(rs.getString("prerequisites").split(",")),
                        minuteOrNull(simStart, rs.getTimestamp("ready_at")), minuteOrNull(simStart, rs.getTimestamp("started_at")),
                        minuteOrNull(simStart, rs.getTimestamp("ended_at")), rs.getString("staff_id"), rs.getString("station_id"),
                        rs.getString("delay_reason")), runId);
        List<EventRecord> events = jdbc.query("select * from ed_events where run_id = ? order by sim_time, id",
                (rs, i) -> new EventRecord(minute(simStart, rs.getTimestamp("sim_time")), rs.getString("type"),
                        rs.getString("patient_id"), rs.getString("stage"), rs.getString("resource_id"), rs.getString("actor"),
                        rs.getString("detail")), runId);
        return Optional.of(new RunView(runId, false, new RunRecords(patients, stages, events), now, clock(simStart),
                List.of(), List.of(), true));
    }

    /** Rebuilds a comparison run from its seed: same config, same inputs, same policy, same result. */
    private RunView replay(long runId, Instant simStart, long seed, double traffic, Policy policy, String configHash, EdRules rules) {
        if (!config.hash().equals(configHash)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "This test day was played with older rules (config %s, now %s), "
                    .formatted(configHash, config.hash()) + "so it cannot be replayed exactly. Run the comparison again to see it.");
        }
        EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, seed, traffic), policy, rules).runToEnd();
        return new RunView(runId, false, sim.records(), sim.now(), clock(simStart), List.of(), List.of(), true);
    }

    private long insertRun(String mode, Long comparisonId, long seed, double traffic, Policy policy, EdRules rules,
                           Instant simStart, String status, String user) {
        return insertRun(mode,comparisonId,seed,traffic,policy,rules,simStart,status,user,ClinicPlan.DEFAULT,config);
    }

    private long insertRun(String mode, Long comparisonId, long seed, double traffic, Policy policy, EdRules rules,
                           Instant simStart, String status, String user, ClinicPlan plan, EdConfig dayConfig) {
        return jdbc.queryForObject("""
                insert into ed_runs (mode, comparison_id, seed, traffic, diagnostics_policy, advisor_mode, config_version,
                    config_hash, sim_started_at, sim_now, horizon_minutes, status, created_by, rules, clinic_plan)
                values (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?::jsonb, ?::jsonb) returning id""", Long.class,
                mode, comparisonId, seed, traffic, policy.diagnostics().name(), policy.advisor().name(), config.version(),
                dayConfig.hash(), Timestamp.from(simStart), Timestamp.from(simStart), config.clock().horizonMinutes(), status, user,
                rulesJson(rules), plan.json());
    }

    // ------------------------------------------------------------------ the AI engine's rules

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = new com.fasterxml.jackson.databind.ObjectMapper();
    private java.util.function.Supplier<EdRules> rulesSource;

    /** Where the rules in force come from (the approved rule changes); defaults from the config until set. */
    public void setRulesSource(java.util.function.Supplier<EdRules> source) {
        this.rulesSource = source;
    }

    /** The AI engine's rules in force now: new days use them. */
    public EdRules currentRules() {
        return rulesSource == null ? EdRules.defaults(config) : rulesSource.get();
    }

    static String rulesJson(EdRules rules) {
        try {
            return rules == null ? null : JSON.writeValueAsString(rules.values());
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            throw new IllegalStateException(e);
        }
    }

    /** The rules a stored run was played with (older runs, before rules were stored, used the defaults). */
    EdRules rulesFrom(String json) {
        EdRules rules = EdRules.defaults(config);
        if (json == null || json.isBlank()) return rules;
        try {
            Map<String, Object> m = JSON.readValue(json, new com.fasterxml.jackson.core.type.TypeReference<Map<String, Object>>() { });
            for (var e : m.entrySet()) {
                if (EdRules.knob(e.getKey()).isPresent() && e.getValue() instanceof Number n) rules = rules.with(e.getKey(), n.doubleValue());
            }
            return rules;
        } catch (com.fasterxml.jackson.core.JsonProcessingException e) {
            return rules;
        }
    }

    // ------------------------------------------------------------------ helpers

    private RunStatus status(Live l) {
        return status(l, l.sim, l.runId, l.mirrorRunId, null);
    }

    private RunStatus mirrorStatus(Live l) {
        return status(l, l.mirror, l.mirrorRunId, null, l.runId);
    }

    private RunStatus status(Live l, EdSimulator sim, long runId, Long mirrorRunId, Long mirrorOf) {
        int now = sim.now();
        return new RunStatus(runId, true, true, "RUNNING", sim.inputs().seed(), sim.inputs().traffic(), sim.policy(),
                l.speed, new EdViews.Time(now, clock(l.simStart).apply(now)),
                l.simStart.atZone(ClinicModel.ZONE).toLocalDate().toString(), sim.horizon(), config.version(),
                sim.config().hash(), config.notice(), mirrorRunId, mirrorOf, sim == actingSim(l) && l.agentUsed,
                mirrorOf == null ? l.agentRunId : null);
    }

    private void advance(Live l, int minute) {
        l.sim.advanceTo(minute);
        if (l.mirror != null) l.mirror.advanceTo(minute);
        if (l.agentSim != null) l.agentSim.advanceTo(minute);
        EdSimulator acting = actingSim(l);
        List<EventRecord> fresh = acting.eventsFrom(l.pagerCursor);
        l.pagerCursor += fresh.size();
        for (EventRecord e : fresh) {
            if (!e.type().startsWith("PAGE_")) continue;
            try {
                pager.page(actingId(l), clock(l.simStart).apply(e.minute()), e);
            } catch (RuntimeException ex) {
                log.warn("ED pager failed for run {}: {}", actingId(l), ex.toString());
            }
        }
    }

    private static boolean finished(Live l) {
        return l.sim.finished() && (l.mirror == null || l.mirror.finished()) && (l.agentSim == null || l.agentSim.finished());
    }

    private Live requireLive() {
        if (live == null) throw new ResponseStatusException(HttpStatus.CONFLICT, "No ED run is going");
        return live;
    }

    private static void checkSpeed(double speed) {
        if (speed < 1 || speed > MAX_SPEED) throw bad("speed must be between 1 and " + (int) MAX_SPEED);
    }

    private static ResponseStatusException bad(String message) {
        return new ResponseStatusException(HttpStatus.BAD_REQUEST, message);
    }

    /** The simulated day starts at the config's start time, today, on the clinic's clock. */
    private Instant simStart() {
        LocalDate today = clock.instant().atZone(ClinicModel.ZONE).toLocalDate();
        return today.atTime(config.clock().startTime()).atZone(ClinicModel.ZONE).toInstant();
    }

    private static IntFunction<String> clock(Instant simStart) {
        // The day ends at midnight: show it as 24:00, not as the next day's 00:00.
        return minute -> {
            String c = ClinicModel.clock(simStart.plus(Duration.ofMinutes(minute)));
            return minute > 0 && c.equals("00:00") ? "24:00" : c;
        };
    }

    private static Timestamp ts(Instant simStart, Integer minute) {
        return minute == null ? null : Timestamp.from(simStart.plus(Duration.ofMinutes(minute)));
    }

    private static int minute(Instant simStart, Instant at) {
        return (int) Duration.between(simStart, at).toMinutes();
    }

    private static int minute(Instant simStart, Timestamp at) {
        return minute(simStart, at.toInstant());
    }

    private static Integer minuteOrNull(Instant simStart, Timestamp at) {
        return at == null ? null : minute(simStart, at);
    }
}
