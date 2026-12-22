package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.AdvisorMode;
import com.clinicagent.clinic.ed.EdRecords.Diagnostics;
import com.clinicagent.clinic.ed.EdRecords.EventRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Predicate;
import java.util.stream.LongStream;

/**
 * The ED workflow API (docs/ed-workflow.md). Separate from /api/simulation, which keeps serving the
 * clinic demo unchanged. Any signed-in staff member can read; starting runs, operational actions
 * and comparisons are for the clinic manager, like the clinic simulation controls.
 */
@RestController
@RequestMapping("/api/ed")
@Validated
@Tag(name = "ED workflow", description = "Synthetic emergency-department workflow simulation")
public class EdController {

    private final EdService ed;
    private final EdComparisonService comparisons;
    private final EdFindings findings;

    public EdController(EdService ed, EdComparisonService comparisons, EdFindings findings) {
        this.ed = ed;
        this.comparisons = comparisons;
        this.findings = findings;
    }

    // ------------------------------------------------------------------ config and runs

    public record ConfigView(String version, String hash, String notice, String start, int arrivalMinutes, int horizonMinutes,
                             List<EdConfig.Staff> staff, List<EdConfig.Station> stations, Map<String, EdConfig.StageDef> stages,
                             Map<String, EdConfig.Pathway> pathways, Map<String, EdConfig.ParallelGroup> parallelGroups,
                             EdConfig.Advisor advisor, List<EdConfig.Target> targets,
                             List<EdConfig.AvailabilityChange> availabilityChanges) {
    }

    @GetMapping("/config")
    public ConfigView config() {
        EdConfig c = ed.config();
        return new ConfigView(c.version(), c.hash(), c.notice(), c.clock().start(), c.clock().arrivalMinutes(),
                c.clock().horizonMinutes(), c.staff(), c.stations(), c.stages(), c.pathways(), c.parallelGroups(), c.advisor(),
                c.targets(), c.availabilityChanges());
    }

    @GetMapping("/runs/{runId}/clinic-plan")
    public ClinicPlan plan(@PathVariable long runId) {
        ed.runStatus(runId);
        return ed.planFor(runId);
    }

    @GetMapping("/status")
    public EdService.RunStatus status() {
        return ed.status();
    }

    public record StartRunRequest(
            @Min(1) Long seed,
            @DecimalMin("0.5") @DecimalMax("3.0") Double traffic,
            Diagnostics diagnostics,
            AdvisorMode advisor,
            @DecimalMin("1.0") @DecimalMax("120.0") Double speed,
            Boolean autoTick,
            /* Run B: the same day (same patients) under this policy, played side by side with run A. */
            Diagnostics mirrorDiagnostics,
            AdvisorMode mirrorAdvisor, ClinicPlan clinicPlan) {
    }

    @PostMapping("/runs")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.RunStatus start(@Valid @RequestBody(required = false) StartRunRequest body, Authentication auth) {
        StartRunRequest r = body != null ? body : new StartRunRequest(null, null, null, null, null, null, null, null, null);
        EdRecords.Policy mirror = r.mirrorDiagnostics() == null && r.mirrorAdvisor() == null ? null
                : new EdRecords.Policy(r.mirrorDiagnostics() != null ? r.mirrorDiagnostics() : Diagnostics.SMART,
                r.mirrorAdvisor() != null ? r.mirrorAdvisor() : AdvisorMode.OFF);
        return ed.start(new EdService.StartRequest(r.seed(), r.traffic(), r.diagnostics(), r.advisor(), r.speed(), r.autoTick(),
                mirror, r.clinicPlan()), auth.getName());
    }

    @PostMapping("/runs/stop")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.RunStatus stop() {
        return ed.stop();
    }

    @PostMapping("/runs/restart")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.RunStatus restart(Authentication auth) {
        return ed.restart(auth.getName());
    }

    public record Deleted(int runs) {
    }

    /** Deletes stored live runs that have ended (not the run going now, not comparisons). */
    @DeleteMapping("/runs")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public Deleted deleteStoredRuns() {
        return new Deleted(ed.deleteStoredRuns());
    }

    @PostMapping("/runs/step")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.RunStatus step(@RequestParam(defaultValue = "1") @Min(1) @Max(1440) int minutes) {
        return ed.step(minutes);
    }

    public record SpeedRequest(@NotNull @DecimalMin("1.0") @DecimalMax("120.0") Double speed) {
    }

    @PutMapping("/runs/speed")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.RunStatus speed(@Valid @RequestBody SpeedRequest body) {
        return ed.speed(body.speed());
    }

    @GetMapping("/runs")
    public List<EdService.RunSummary> runs(@RequestParam(defaultValue = "30") @Min(1) @Max(200) int limit) {
        return ed.runs(limit);
    }

    @GetMapping("/runs/{runId}")
    public EdService.RunStatus run(@PathVariable long runId) {
        return ed.runStatus(runId);
    }

    @GetMapping("/runs/{runId}/flow")
    public EdViews.Flow flow(@PathVariable long runId) {
        EdService.RunView v = view(runId);
        return EdViews.flow(ed.configFor(runId), v.records(), v.resources(), v.openExceptions(), v.nowMinute(), v.finished(), v.clock());
    }

    @GetMapping("/runs/{runId}/metrics")
    public EdService.MetricsView metrics(@PathVariable long runId) {
        return ed.metrics(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ED run " + runId + " not found"));
    }

    /** Written conclusions (from the agent) about a run or a comparison. */
    @GetMapping("/findings")
    public List<EdFindings.Finding> findings(@RequestParam(required = false) Long runId,
                                             @RequestParam(required = false) Long comparisonId) {
        return findings.list(runId, comparisonId);
    }

    /** Totals for a run: per patient, per stage and per area; optional filters by level and outcome. */
    @GetMapping("/runs/{runId}/summary")
    public EdViews.Summary summary(@PathVariable long runId, @RequestParam(required = false) List<Integer> levels,
                                   @RequestParam(required = false) List<String> outcomes) {
        EdService.RunView v = view(runId);
        return EdViews.summary(ed.configFor(runId), v.records(), v.nowMinute(), v.clock(),
                levels == null ? java.util.Set.of() : java.util.Set.copyOf(levels),
                outcomes == null ? java.util.Set.of() : java.util.Set.copyOf(outcomes));
    }

    @GetMapping("/runs/{runId}/patients")
    public List<EdViews.PatientRow> patients(@PathVariable long runId, @RequestParam(required = false) String q) {
        EdService.RunView v = view(runId);
        return EdViews.patients(ed.configFor(runId), v.records(), v.nowMinute(), q, v.clock());
    }

    /** One synthetic patient's journey: every stage with its times, time per area, total time in the ED. */
    @GetMapping("/runs/{runId}/patients/{patientId}")
    public EdViews.Journey journey(@PathVariable long runId, @PathVariable String patientId) {
        EdService.RunView v = view(runId);
        return EdViews.journey(ed.configFor(runId), v.records(), patientId, v.nowMinute(), v.clock())
                .orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND,
                        "No patient " + patientId + " in ED run " + runId));
    }

    @GetMapping("/runs/{runId}/events")
    public List<EventRecord> events(@PathVariable long runId, @RequestParam(required = false) List<String> type,
                                    @RequestParam(defaultValue = "200") @Min(1) @Max(5000) int limit) {
        EdService.RunView v = view(runId);
        return v.records().events().stream().filter(e -> type == null || type.contains(e.type()))
                .sorted((a, b) -> Integer.compare(b.minute(), a.minute())).limit(limit).toList();
    }

    /** Two runs side by side: settings, totals, stages, patients and the actions taken in each. */
    @GetMapping("/run-pairs")
    public EdRunPair.Pair pair(@RequestParam long a, @RequestParam long b) {
        if (a == b) throw new ResponseStatusException(HttpStatus.BAD_REQUEST, "Choose two different runs");
        EdService.RunView va = view(a), vb = view(b);
        return EdRunPair.compare(ed.configFor(a), ed.runStatus(a), va, ed.runStatus(b), vb);
    }

    private EdService.RunView view(long runId) {
        return ed.view(runId).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "ED run " + runId + " not found"));
    }

    // ------------------------------------------------------------------ operational actions

    /** The AI agent for the run going: whether it can run here, whether it is on, what it has cost. */
    @GetMapping("/agent")
    public EdService.AgentStatus agent() {
        return ed.agentStatus();
    }

    public record AgentSwitch(@NotNull Boolean on, Boolean confirmCost) {
    }

    /** Turning it on calls the Claude API and costs money: manager only, with the cost confirmed. */
    @PutMapping("/agent")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.AgentStatus agent(@Valid @RequestBody AgentSwitch body, Authentication auth) {
        return ed.setAgent(body.on(), Boolean.TRUE.equals(body.confirmCost()), auth.getName());
    }

    public record OpenStationRequest(@NotBlank String stationId, @NotBlank String reason) {
    }

    /** A manager applies the one authorized action; it goes through the same checks as the advisor and the agent. */
    @PostMapping("/actions/open-station")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.ActionOutcome openStation(@Valid @RequestBody OpenStationRequest body, Authentication auth) {
        return ed.openStation(body.stationId(), body.reason(), new EdService.Actor("MANAGER", auth.getName()));
    }

    public record RouteRequest(@NotBlank String patientId, @NotBlank String stage, @NotBlank String reason) {
    }

    /** A manager picks which ready station of an any-order group a patient takes first; same checks as the agent. */
    @PostMapping("/actions/route")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.ActionOutcome route(@Valid @RequestBody RouteRequest body, Authentication auth) {
        return ed.routePatient(body.patientId(), body.stage(), body.reason(), new EdService.Actor("MANAGER", auth.getName()));
    }

    public record AvailabilityRequest(@NotBlank String resourceId, @NotNull Boolean available, @NotBlank String reason) {
    }

    @PostMapping("/actions/availability")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdService.ActionOutcome availability(@Valid @RequestBody AvailabilityRequest body, Authentication auth) {
        return ed.setAvailability(body.resourceId(), body.available(), body.reason(), new EdService.Actor("MANAGER", auth.getName()));
    }

    // ------------------------------------------------------------------ comparisons

    public record ComparisonRequest(
            List<Long> seeds,
            @Min(1) @Max(EdComparison.MAX_SEEDS) Integer seedCount,
            @Min(1) Long firstSeed,
            List<Double> trafficLevels,
            Diagnostics baselineDiagnostics, AdvisorMode baselineAdvisor,
            Diagnostics candidateDiagnostics, AdvisorMode candidateAdvisor) {
    }

    /**
     * Defaults: seeds 1–10, normal (1.0×) and congested (1.4×) traffic, sequential diagnostics vs the
     * allowed parallel option, advisor off in both so only the diagnostics policy differs.
     */
    @PostMapping("/comparisons")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdComparisonService.Stored compare(@Valid @RequestBody(required = false) ComparisonRequest body, Authentication auth) {
        ComparisonRequest r = body != null ? body : new ComparisonRequest(null, null, null, null, null, null, null, null);
        List<Long> seeds = r.seeds() != null && !r.seeds().isEmpty() ? r.seeds()
                : LongStream.range(0, r.seedCount() != null ? r.seedCount() : 10)
                .map(i -> (r.firstSeed() != null ? r.firstSeed() : 1) + i).boxed().toList();
        List<Double> traffic = r.trafficLevels() != null && !r.trafficLevels().isEmpty() ? r.trafficLevels() : List.of(1.0, 1.4);
        Policy baseline = new Policy(r.baselineDiagnostics() != null ? r.baselineDiagnostics() : Diagnostics.SEQUENTIAL,
                r.baselineAdvisor() != null ? r.baselineAdvisor() : AdvisorMode.OFF);
        Policy candidate = new Policy(r.candidateDiagnostics() != null ? r.candidateDiagnostics() : Diagnostics.PARALLEL,
                r.candidateAdvisor() != null ? r.candidateAdvisor() : AdvisorMode.OFF);
        return comparisons.compare(new EdComparison.Request(seeds, traffic, baseline, candidate), auth.getName());
    }

    @GetMapping("/comparisons")
    public List<EdComparisonService.Listed> comparisons(@RequestParam(defaultValue = "20") @Min(1) @Max(100) int limit) {
        return comparisons.list(limit);
    }

    @GetMapping("/comparisons/{id}")
    public EdComparisonService.Stored comparison(@PathVariable long id) {
        return comparisons.find(id).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND, "Comparison " + id + " not found"));
    }
}
