package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.domain.SimulationRun;
import com.clinicagent.clinic.domain.SimulationRunRepository;
import com.clinicagent.clinic.model.StopReason;
import io.swagger.v3.oas.annotations.Operation;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import io.swagger.v3.oas.annotations.media.Schema;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.temporal.ChronoUnit;
import java.util.List;

@RestController
@RequestMapping("/api/simulation")
@Validated
@Tag(name = "Simulation", description = "Start, stop and watch the clinic simulation")
public class SimulationController {

    private final SimulationEngine engine;
    private final SimulationRunRepository runs;

    public SimulationController(SimulationEngine engine, SimulationRunRepository runs) {
        this.engine = engine;
        this.runs = runs;
    }

    @PostMapping("/start")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Reset the clinic and start a run (clinic manager). Every field is optional")
    public SimulationStatus start(@Valid @RequestBody(required = false) StartSimulationRequest request) {
        StartSimulationRequest r = request != null ? request
                : new StartSimulationRequest(null, null, null, null, null, null, null, null, null, null);
        engine.start(new SimulationEngine.StartRequest(r.scenario(), r.seed(), r.tickIntervalSeconds(),
                r.minutesPerTick(), r.maxTicks(), r.autoTick(), r.trafficMultiplier(), r.speed(), r.startClock(), r.warmUp()));
        return status();
    }

    @PostMapping("/stop")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Stop the running simulation (clinic manager)")
    public SimulationStatus stop() {
        engine.stop();
        return status();
    }

    @PostMapping("/step")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Run ticks right now (clinic manager); for testing and runs started with autoTick=false")
    public List<TickService.TickResult> step(@RequestParam(defaultValue = "1") @Min(1) @Max(1440) int ticks) {
        return engine.step(ticks);
    }

    @PutMapping("/traffic")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Change the running simulation's traffic multiplier, 1 (a regular day) to 6 (clinic manager)")
    public SimulationStatus traffic(@Valid @RequestBody TrafficRequest request) {
        engine.setTraffic(request.multiplier());
        return status();
    }

    @PutMapping("/speed")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Change how fast the simulated clock runs, 1 (real time) to 60 (clinic manager)")
    public SimulationStatus speed(@Valid @RequestBody SpeedRequest request) {
        engine.setSpeed(request.speed());
        return status();
    }

    @PostMapping("/mass-casualty")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    @Operation(summary = "Start a mass-casualty event now (clinic manager): Emergency and Orthopedics flooded for about two hours")
    public SimulationStatus massCasualty() {
        engine.triggerMassCasualty();
        return status();
    }

    @GetMapping("/status")
    @Operation(summary = "The latest run: running or not, simulated clock, settings")
    public SimulationStatus status() {
        var live = engine.liveConditions();
        return runs.findFirstByOrderByIdDesc()
                .map(run -> SimulationStatus.of(run, run.isRunning() && engine.isAutoTicking(),
                        live.filter(c -> c.runId() == run.getId()).orElse(null)))
                .orElse(SimulationStatus.NONE);
    }

    public record StartSimulationRequest(
            SimulationScenario scenario,
            Long seed,
            @Min(1) @Max(60) Integer tickIntervalSeconds,
            @Min(1) @Max(15) Integer minutesPerTick,
            @Min(1) @Max(10080) Integer maxTicks,
            Boolean autoTick,
            @DecimalMin("1.0") @DecimalMax("6.0") Double trafficMultiplier,
            @DecimalMin("1.0") @DecimalMax("60.0") Double speed,
            @Schema(type = "string", example = "08:00", description = "Simulated start time; default the real time now")
            LocalTime startClock,
            @Schema(description = "Play the two simulated hours before the start at once, so the clinic is not empty (default true)")
            Boolean warmUp) {
    }

    public record SpeedRequest(@NotNull @DecimalMin("1.0") @DecimalMax("60.0") Double speed) {
    }

    public record TrafficRequest(@NotNull @DecimalMin("1.0") @DecimalMax("6.0") Double multiplier) {
    }

    /**
     * A mass-casualty event going on now.
     *
     * @param manual        started by the clinic manager rather than by the War scenario
     * @param startedClock  simulated time it started, HH:mm
     * @param endsClock     simulated time arrivals are back to regular, HH:mm
     */
    public record MassCasualtyStatus(boolean manual, String startedClock, String endsClock) {
    }

    /**
     * @param simDay   1 for the first simulated day
     * @param simClock simulated time of day, HH:mm (runs start at 08:00)
     * @param trafficMultiplier the running run's traffic multiplier; null once it has stopped
     * @param speed             simulated minutes per real minute (1 = real time); null once it has stopped
     * @param massCasualty      the mass-casualty event going on now, or null
     */
    public record SimulationStatus(Long runId, boolean running, boolean autoTick, String scenario, Long seed,
                                   long tick, Integer maxTicks, Integer minutesPerTick, Integer tickIntervalSeconds,
                                   int simDay, String simClock, Instant simNow, Instant startedAt, Instant stoppedAt,
                                   StopReason stopReason, Double trafficMultiplier, Double speed,
                                   MassCasualtyStatus massCasualty) {

        static final SimulationStatus NONE = new SimulationStatus(
                null, false, false, null, null, 0, null, null, null, 0, null, null, null, null, null, null, null, null);

        static SimulationStatus of(SimulationRun run, boolean autoTick, SimulationEngine.LiveConditions live) {
            // Day 1 is the day the run became visible, after its warm-up.
            Instant visibleStart = run.getSimStartedAt().plus(Duration.ofMinutes(SimulationEngine.WARM_UP_MINUTES));
            int day = (int) ChronoUnit.DAYS.between(visibleStart.atZone(ClinicModel.ZONE).toLocalDate(),
                    run.getSimNow().atZone(ClinicModel.ZONE).toLocalDate()) + 1;
            MassCasualtyStatus event = live == null || live.massCasualty() == null ? null : new MassCasualtyStatus(
                    live.massCasualty().manual(), clockAt(run, live.massCasualty().start()), clockAt(run, live.massCasualty().end()));
            return new SimulationStatus(run.getId(), run.isRunning(), autoTick, run.getScenarioName(), run.getSeed(),
                    run.getCurrentTick(), run.getMaxTicks(), run.getMinutesPerTick(), run.getTickIntervalSec(),
                    day, ClinicModel.clock(run.getSimNow()), run.getSimNow(), run.getStartedAt(), run.getStoppedAt(),
                    run.getStopReason(), live == null ? null : live.traffic(), live == null ? null : live.speed(), event);
        }

        private static String clockAt(SimulationRun run, long minutesSinceStart) {
            return ClinicModel.clock(run.getSimStartedAt().plus(Duration.ofMinutes(minutesSinceStart)));
        }
    }
}
