package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.domain.SimulationRun;
import com.clinicagent.clinic.domain.SimulationRunRepository;
import com.clinicagent.clinic.model.StopReason;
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

import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZonedDateTime;
import java.time.temporal.ChronoUnit;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Starts, stops and drives simulation runs. One run at a time. Ticks run on the scheduler at the
 * run's tick interval ({@code autoTick}), or on demand through {@link #step} (tests and the
 * evaluation harness). The run's random generator lives in memory, so a run cannot survive an
 * application restart: on startup any run still marked running is closed as INTERRUPTED.
 */
@Service
public class SimulationEngine {

    private static final Logger log = LoggerFactory.getLogger(SimulationEngine.class);

    private final SimulationRunRepository runs;
    private final ClinicResetService reset;
    private final TickService ticks;
    private final TaskScheduler scheduler;
    private final TransactionTemplate tx;
    private final JdbcTemplate jdbc;
    private final SimulationProperties properties;
    private final Clock clock;
    private final ReentrantLock lock = new ReentrantLock();

    private Long activeRunId;
    private SimulationScenario activeScenario;
    private double traffic;
    private double speed;
    private MassCasualtyPlan massCasualties;
    private int activeMinutesPerTick;
    private Random random;
    private ScheduledFuture<?> scheduled;
    /** Simulated minutes owed to the run since the last heartbeat, as a fraction of a tick. */
    private double ticksDue;
    private Instant lastBeat;

    /** Real time between heartbeats; each one runs the ticks that are due at the current speed. */
    static final Duration HEARTBEAT = Duration.ofMillis(250);
    /** Most ticks one heartbeat runs, so a slow database cannot make the run race to catch up. */
    static final int MAX_TICKS_PER_BEAT = 5;
    /** Simulated minutes played before the visible start, so a run begins with a clinic in mid-day. */
    public static final int WARM_UP_MINUTES = 120;

    public SimulationEngine(SimulationRunRepository runs, ClinicResetService reset, TickService ticks,
                            TaskScheduler scheduler, TransactionTemplate tx, JdbcTemplate jdbc,
                            SimulationProperties properties, Clock clock) {
        this.runs = runs;
        this.reset = reset;
        this.ticks = ticks;
        this.scheduler = scheduler;
        this.tx = tx;
        this.jdbc = jdbc;
        this.properties = properties;
        this.clock = clock;
    }

    @EventListener(ApplicationReadyEvent.class)
    public void closeInterruptedRuns() {
        tx.executeWithoutResult(status -> runs.findByStoppedAtIsNull().forEach(run -> {
            run.stop(clock.instant(), StopReason.INTERRUPTED);
            log.warn("Simulation run {} was still running at startup; marked INTERRUPTED", run.getId());
        }));
    }

    /** Resets the clinic and starts a new run. 409 if one is already running. */
    public SimulationRun start(StartRequest request) {
        lock.lock();
        try {
            if (activeRunId != null || !runs.findByStoppedAtIsNull().isEmpty()) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "A simulation is already running; stop it first");
            }
            SimulationScenario scenario = request.scenario() != null ? request.scenario() : SimulationScenario.NORMAL;
            // Random seeds stay short, so they are easy to read, copy and type back in to replay a run.
            long seed = request.seed() != null ? request.seed() : new Random().nextLong(1, 10_000_000);
            int minutesPerTick = request.minutesPerTick() != null ? request.minutesPerTick() : properties.minutesPerTick();
            // Speed = simulated minutes per real minute. A tick interval, if given, sets it instead.
            double startSpeed = request.speed() != null ? request.speed()
                    : request.tickIntervalSeconds() != null ? minutesPerTick * 60.0 / request.tickIntervalSeconds()
                    : minutesPerTick * 60.0 / properties.tickInterval().toSeconds();
            if (request.speed() != null) checkSpeed(startSpeed);
            int interval = (int) Math.max(1, Math.round(tickInterval(minutesPerTick, startSpeed).toMillis() / 1000.0));
            boolean warmUp = request.warmUp() == null || request.warmUp();
            int warmUpTicks = warmUp ? WARM_UP_MINUTES / minutesPerTick : 0;
            Instant visibleStart = simStart(request.startClock());
            Instant simStart = visibleStart.minus(Duration.ofMinutes((long) warmUpTicks * minutesPerTick));
            int maxTicks = (request.maxTicks() != null ? request.maxTicks() : properties.maxTicks()) + warmUpTicks;
            boolean autoTick = request.autoTick() == null || request.autoTick();
            double startTraffic = request.trafficMultiplier() != null ? request.trafficMultiplier() : scenario.defaultTraffic();
            checkTraffic(startTraffic);

            // A run always opens on a regular clinic; the scenario begins when the run becomes visible.
            SimulationRun run = tx.execute(status -> {
                reset.reset();
                return runs.save(new SimulationRun(seed, scenario.name(), interval, minutesPerTick, maxTicks,
                        clock.instant(), simStart));
            });
            activeRunId = run.getId();
            activeScenario = SimulationScenario.NORMAL;
            traffic = startTraffic;
            speed = startSpeed;
            massCasualties = MassCasualtyPlan.forRun(scenario, seed, (long) warmUpTicks * minutesPerTick);
            activeMinutesPerTick = minutesPerTick;
            random = new Random(seed);
            // The hours before the visible start, played at once: patients are already waiting.
            for (int i = 0; i < warmUpTicks; i++) {
                tickOnce();
            }
            tx.executeWithoutResult(status -> reset.applyScenario(scenario));
            activeScenario = scenario;
            if (autoTick) {
                ticksDue = 0;
                lastBeat = clock.instant();
                scheduled = scheduler.scheduleAtFixedRate(this::heartbeat, HEARTBEAT);
            }
            log.info("Simulation run {} started: scenario {}, traffic {}×, speed {}×, seed {}, clock {}{}, {} min per tick, max {} ticks{}",
                    run.getId(), scenario, startTraffic, startSpeed, seed, ClinicModel.clock(visibleStart),
                    warmUp ? " after a " + WARM_UP_MINUTES + "-minute warm-up" : "", minutesPerTick, maxTicks,
                    autoTick ? "" : ", manual ticks");
            return runs.findById(run.getId()).orElseThrow();
        } finally {
            lock.unlock();
        }
    }

    /** Stops the running run. 409 if none is running. */
    public SimulationRun stop() {
        lock.lock();
        try {
            if (activeRunId == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "No simulation is running");
            }
            return finish(StopReason.STOPPED);
        } finally {
            lock.unlock();
        }
    }

    /** Runs {@code count} ticks right now. 409 if no run is active. */
    public List<TickService.TickResult> step(int count) {
        lock.lock();
        try {
            if (activeRunId == null) {
                throw new ResponseStatusException(HttpStatus.CONFLICT, "No simulation is running");
            }
            List<TickService.TickResult> results = new ArrayList<>();
            for (int i = 0; i < count && activeRunId != null; i++) {
                results.add(tickOnce());
            }
            return results;
        } finally {
            lock.unlock();
        }
    }

    /** Changes the running run's traffic multiplier from the next tick on. 409 if no run is active. */
    public double setTraffic(double multiplier) {
        checkTraffic(multiplier);
        lock.lock();
        try {
            requireActive();
            log.info("Simulation run {}: traffic {}× → {}×", activeRunId, traffic, multiplier);
            traffic = multiplier;
            return traffic;
        } finally {
            lock.unlock();
        }
    }

    /**
     * Changes how fast the running run's clock goes: 1 is real time, 10 is ten simulated minutes per
     * real minute. Takes effect from the next tick. 409 if no run is active.
     */
    public double setSpeed(double newSpeed) {
        checkSpeed(newSpeed);
        lock.lock();
        try {
            requireActive();
            log.info("Simulation run {}: speed {}× → {}×", activeRunId, speed, newSpeed);
            speed = newSpeed;   // the next heartbeat runs at the new speed
            return speed;
        } finally {
            lock.unlock();
        }
    }

    /** Real time between ticks for a speed (simulated minutes per real minute). */
    static Duration tickInterval(int minutesPerTick, double speed) {
        return Duration.ofMillis(Math.round(minutesPerTick * 60_000 / speed));
    }

    /** The simulated clock starts at the given time today, or at the real time now. */
    private Instant simStart(LocalTime startClock) {
        ZonedDateTime now = clock.instant().atZone(ClinicModel.ZONE).truncatedTo(ChronoUnit.MINUTES);
        return (startClock == null ? now : now.with(startClock.withSecond(0).withNano(0))).toInstant();
    }

    private static void checkSpeed(double value) {
        if (!(value >= 1.0 && value <= ClinicModel.MAX_SPEED)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Speed must be between 1 and " + ClinicModel.MAX_SPEED);
        }
    }

    /** Starts a mass-casualty event now, in any scenario. 409 if no run is active. */
    public MassCasualtyPlan.Event triggerMassCasualty() {
        lock.lock();
        try {
            requireActive();
            MassCasualtyPlan.Event event = massCasualties.trigger(currentMinute());
            log.info("Simulation run {}: mass-casualty event triggered at minute {}", activeRunId, event.start());
            return event;
        } finally {
            lock.unlock();
        }
    }

    /** Traffic and any mass-casualty event of the active run, or empty when none is running. */
    public java.util.Optional<LiveConditions> liveConditions() {
        lock.lock();
        try {
            if (activeRunId == null) return java.util.Optional.empty();
            long minute = currentMinute();
            return java.util.Optional.of(new LiveConditions(activeRunId, traffic, speed, massCasualties.activeAt(minute).orElse(null)));
        } finally {
            lock.unlock();
        }
    }

    private long currentMinute() {
        long tick = runs.findById(activeRunId).orElseThrow().getCurrentTick();
        return tick * activeMinutesPerTick;
    }

    private void requireActive() {
        if (activeRunId == null) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "No simulation is running");
        }
    }

    private static void checkTraffic(double multiplier) {
        if (!(multiplier >= 1.0 && multiplier <= ClinicModel.MAX_TRAFFIC)) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST,
                    "Traffic multiplier must be between 1 and " + ClinicModel.MAX_TRAFFIC);
        }
    }

    public boolean isAutoTicking() {
        return scheduled != null;
    }

    /**
     * Runs the ticks owed since the last heartbeat at the current speed. A speed change needs no
     * rescheduling: it only changes how fast ticks fall due.
     */
    private void heartbeat() {
        lock.lock();
        try {
            if (activeRunId == null) return;
            Instant now = clock.instant();
            double tickMillis = tickInterval(activeMinutesPerTick, speed).toMillis();
            ticksDue = Math.min(ticksDue + Duration.between(lastBeat, now).toMillis() / tickMillis, MAX_TICKS_PER_BEAT);
            lastBeat = now;
            while (ticksDue >= 1 && activeRunId != null) {
                tickOnce();
                ticksDue -= 1;
            }
        } catch (RuntimeException e) {
            log.error("Simulation tick failed; stopping run {}", activeRunId, e);
            recordFailure(e);
            finish(StopReason.ERROR);
        } finally {
            lock.unlock();
        }
    }

    private TickService.TickResult tickOnce() {
        TickService.TickResult result = ticks.tick(activeRunId,
                new TickService.RunConditions(activeScenario, traffic, massCasualties), random);
        if (result.runCompleted()) {
            log.info("Simulation run {} completed after {} ticks", activeRunId, result.tick());
            clearActive();
        }
        return result;
    }

    private SimulationRun finish(StopReason reason) {
        Long runId = activeRunId;
        clearActive();
        SimulationRun run = tx.execute(status -> {
            SimulationRun r = runs.findById(runId).orElseThrow();
            if (r.isRunning()) r.stop(clock.instant(), reason);
            return r;
        });
        log.info("Simulation run {} stopped ({})", runId, reason);
        return run;
    }

    private void clearActive() {
        if (scheduled != null) {
            scheduled.cancel(false);
            scheduled = null;
        }
        activeRunId = null;
        activeScenario = null;
        massCasualties = null;
        random = null;
    }

    private void recordFailure(RuntimeException e) {
        try {
            jdbc.update("""
                    insert into system_events (level, component, message, details)
                    values ('ERROR', 'simulation', ?, jsonb_build_object('run_id', ?, 'error', ?))
                    """, "Simulation tick failed; run stopped", activeRunId, String.valueOf(e));
        } catch (RuntimeException ignored) {
            // the database itself may be the problem; the log has the details
        }
    }

    /**
     * Every field is optional; null means the configured default (traffic: the scenario's; speed:
     * real time; start clock: the real time now; warm-up: on).
     */
    public record StartRequest(SimulationScenario scenario, Long seed, Integer tickIntervalSeconds,
                               Integer minutesPerTick, Integer maxTicks, Boolean autoTick, Double trafficMultiplier,
                               Double speed, LocalTime startClock, Boolean warmUp) {

        /** For tests and the evaluation harness: the clock starts at 08:00 with no warm-up, so runs are comparable. */
        public StartRequest(SimulationScenario scenario, Long seed, Integer tickIntervalSeconds,
                            Integer minutesPerTick, Integer maxTicks, Boolean autoTick) {
            this(scenario, seed, tickIntervalSeconds, minutesPerTick, maxTicks, autoTick, null, null, LocalTime.of(8, 0), false);
        }
    }

    /** @param massCasualty the event going on now, or null */
    public record LiveConditions(long runId, double traffic, double speed, MassCasualtyPlan.Event massCasualty) {
    }
}
