package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.domain.AiAction;
import com.clinicagent.clinic.domain.AiActionRepository;
import com.clinicagent.clinic.ed.EdComparisonService;
import com.clinicagent.clinic.ed.EdFindings;
import com.clinicagent.clinic.ed.EdService;
import com.clinicagent.clinic.ed.EdViews;
import com.clinicagent.clinic.model.AgentTool;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The agent's ED tools, in the pattern of {@link ClinicToolService}: the backend validates every
 * call against the live ED state (through {@link EdService}, which applies the same checks to the
 * advisor and to managers), and every call is logged as an {@code ai_actions} row with its
 * explanation and outcome. The agent can read, open a standby station, choose which ready station of
 * an any-order group a patient takes first, or leave a suggestion; it cannot assign urgency, order
 * or skip tests, start stages or move a patient past a gate, because no such tool exists.
 */
@Service
public class EdToolService {

    private static final EdService.Actor AGENT = new EdService.Actor("AGENT", null);

    private final EdService ed;
    private final AiActionRepository actions;
    private final AgentRunService agentRuns;
    private final EdComparisonService comparisons;
    private final EdFindings findings;

    public EdToolService(EdService ed, AiActionRepository actions, AgentRunService agentRuns,
                         EdComparisonService comparisons, EdFindings findings) {
        this.ed = ed;
        this.actions = actions;
        this.agentRuns = agentRuns;
        this.comparisons = comparisons;
        this.findings = findings;
    }

    // ---------------------------------------------------------------- history (read-only)

    /** Recent ED runs (live and comparison runs) with their settings and status. */
    @Transactional
    public ToolResult listEdRuns(Integer limit) {
        int n = limit == null ? 20 : Math.max(1, Math.min(limit, 100));
        List<EdService.RunSummary> runs = ed.runs(n);
        logRead(Map.of("view", "runs", "limit", n), "OK: " + runs.size() + " runs");
        return ToolResult.done(runs.size() + " ED runs, newest first. BATCH runs belong to a comparison and are replayed "
                + "from their seed when opened.", Map.of("runs", runs, "comparisons", comparisons.list(10)));
    }

    /** Counts with denominators, medians and p90s, per stage and per route and priority slice. */
    @Transactional
    public ToolResult getEdRunMetrics(Long runId) {
        if (runId == null) return rejectedRead(Map.of("view", "metrics"), "runId is required");
        Optional<EdService.MetricsView> m = ed.metrics(runId);
        if (m.isEmpty()) return rejectedRead(Map.of("view", "metrics", "edRunId", runId), "no ED run " + runId);
        logRead(Map.of("view", "metrics", "edRunId", runId), "OK");
        return ToolResult.done("Metrics of ED run " + runId + " in simulated minutes (synthetic data).",
                Map.of("metrics", m.get(), "findings", findings.list(runId, null)));
    }

    /** One synthetic patient's journey: every stage with times, waits, staff, station and delay reason. */
    @Transactional
    public ToolResult getEdPatientJourney(Long runId, String patientId) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("view", "journey");
        params.put("edRunId", runId);
        params.put("patientId", patientId);
        if (runId == null || patientId == null || patientId.isBlank()) return rejectedRead(params, "runId and patientId are required");
        Optional<EdService.RunView> v = ed.view(runId);
        if (v.isEmpty()) return rejectedRead(params, "no ED run " + runId);
        Optional<EdViews.Journey> j = EdViews.journey(ed.configFor(runId), v.get().records(), patientId.strip(), v.get().nowMinute(), v.get().clock());
        if (j.isEmpty()) return rejectedRead(params, "no patient " + patientId + " in ED run " + runId);
        logRead(params, "OK");
        return ToolResult.done("Journey of " + j.get().patientId() + " in ED run " + runId + ".", Map.of("journey", j.get()));
    }

    /** A stored paired comparison: per-arm counts, slices, paired results, worse subgroups, limitations. */
    @Transactional
    public ToolResult getEdComparison(Long comparisonId) {
        if (comparisonId == null) return rejectedRead(Map.of("view", "comparison"), "comparisonId is required");
        Optional<EdComparisonService.Stored> c = comparisons.find(comparisonId);
        if (c.isEmpty()) return rejectedRead(Map.of("view", "comparison", "comparisonId", comparisonId), "no comparison " + comparisonId);
        logRead(Map.of("view", "comparison", "comparisonId", comparisonId), "OK");
        return ToolResult.done("Comparison " + comparisonId + " (synthetic data, identical inputs in both arms).",
                Map.of("comparison", c.get(), "findings", findings.list(null, comparisonId)));
    }

    // ---------------------------------------------------------------- findings (write)

    /** Saves the agent's conclusion about one run or one comparison, after the backend's checks. */
    @Transactional
    public ToolResult writeEdFinding(Long runId, Long comparisonId, String finding) {
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("edRunId", runId);
        params.put("comparisonId", comparisonId);
        String text = finding == null ? "" : finding.strip();
        Optional<String> rejection = findings.check(runId, comparisonId, text);
        if (rejection.isPresent()) {
            log(AgentTool.ED_WRITE_FINDING, params, text, rejection.get(), false);
            return ToolResult.rejected(rejection.get());
        }
        long id = findings.save(runId, comparisonId, "AGENT", text);
        params.put("findingId", id);
        log(AgentTool.ED_WRITE_FINDING, params, text, "OK: finding " + id, true);
        return ToolResult.done("Finding " + id + " saved for " + (runId != null ? "ED run " + runId : "comparison " + comparisonId)
                + ". Staff see it next to that run or comparison.", Map.of("findingId", id));
    }

    private void logRead(Map<String, Object> params, String outcome) {
        log(AgentTool.ED_READ_HISTORY, params, "read ED history: " + params.get("view"), outcome, true);
    }

    private ToolResult rejectedRead(Map<String, Object> params, String why) {
        log(AgentTool.ED_READ_HISTORY, params, "read ED history: " + params.get("view"), why, false);
        return ToolResult.rejected(why);
    }

    /** What the agent sees: the flow, the bottleneck, resources, open exceptions and recent decisions. */
    public record EdStateView(boolean running, Long runId, String simClock, String notice, EdViews.Flow flow,
                              List<String> allowedActions) {
    }

    @Transactional
    public EdStateView getEdState() {
        // With a mirrored day the agent works on run B; run A is the untouched regular day.
        Optional<Long> runId = ed.actingRunId().or(ed::currentRunId);
        EdService.RunStatus status = runId.map(ed::runStatus).orElseGet(ed::status);
        EdViews.Flow flow = runId.flatMap(ed::view)
                .map(v -> EdViews.flow(ed.configFor(v.runId()), v.records(), v.resources(), v.openExceptions(), v.nowMinute(), v.finished(), v.clock()))
                .orElse(null);
        log(AgentTool.ED_READ_STATE, Map.of(), "read the ED state", "OK", true);
        return new EdStateView(status.running(), status.runId(), status.now() == null ? null : status.now().clock(),
                ed.config().notice(), flow, List.of(
                "open_ed_station: open a STANDBY station (XR-2) when its queue is at the synthetic trigger and an eligible person is free",
                "route_ed_patient: send a patient to one READY station of an any-order group first (e.g. X-ray before "
                        + "the lab sample), only the order changes, the request lapses after "
                        + com.clinicagent.clinic.ed.EdSimulator.ROUTE_HOLD_LIMIT_MINUTES + " min",
                "suggest_ed_action: anything else, for staff review, changes nothing"));
    }

    @Transactional
    public ToolResult openEdStation(String stationId, String reason) {
        EdService.ActionOutcome outcome = ed.openStation(stationId, reason, AGENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("stationId", stationId);
        params.put("edRunId", outcome.runId());
        String explanation = reason == null ? "" : reason.strip();
        if (!outcome.executed()) {
            log(AgentTool.ED_OPEN_STATION, params, explanation, outcome.message(), false);
            return ToolResult.rejected(outcome.message() + ". Recorded for staff review instead.");
        }
        log(AgentTool.ED_OPEN_STATION, params, explanation, "OK: " + outcome.message(), true);
        return ToolResult.done(outcome.message(), Map.of("simClock", outcome.simTime().clock()));
    }

    @Transactional
    public ToolResult routeEdPatient(String patientId, String stage, String reason) {
        EdService.ActionOutcome outcome = ed.routePatient(patientId, stage, reason, AGENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("patientId", patientId);
        params.put("stage", stage);
        params.put("edRunId", outcome.runId());
        String explanation = reason == null ? "" : reason.strip();
        log(AgentTool.ED_ROUTE_PATIENT, params, explanation, outcome.executed() ? "OK: " + outcome.message() : outcome.message(),
                outcome.executed());
        return outcome.executed() ? ToolResult.done(outcome.message(), Map.of("simClock", outcome.simTime().clock()))
                : ToolResult.rejected(outcome.message());
    }

    @Transactional
    public ToolResult focusEdStaff(String staffId, String stage, Integer minutes, String reason) {
        EdService.ActionOutcome outcome = ed.focusStaff(staffId, stage, minutes, reason, AGENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("staffId", staffId);
        params.put("stage", stage);
        params.put("minutes", minutes);
        params.put("edRunId", outcome.runId());
        String explanation = reason == null ? "" : reason.strip();
        log(AgentTool.ED_FOCUS_STAFF, params, explanation, outcome.executed() ? "OK: " + outcome.message() : outcome.message(),
                outcome.executed());
        return outcome.executed() ? ToolResult.done(outcome.message(), Map.of("simClock", outcome.simTime().clock()))
                : ToolResult.rejected(outcome.message());
    }

    @Transactional
    public ToolResult pageEdOnCall(String reason) {
        EdService.ActionOutcome outcome = ed.pageOnCall(reason, AGENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("edRunId", outcome.runId());
        String explanation = reason == null ? "" : reason.strip();
        log(AgentTool.ED_PAGE_ON_CALL, params, explanation, outcome.executed() ? "OK: " + outcome.message() : outcome.message(),
                outcome.executed());
        return outcome.executed() ? ToolResult.done(outcome.message(), Map.of("simClock", outcome.simTime().clock()))
                : ToolResult.rejected(outcome.message());
    }

    @Transactional
    public ToolResult suggestEdAction(String suggestion) {
        EdService.ActionOutcome outcome = ed.suggest(suggestion, AGENT);
        Map<String, Object> params = new LinkedHashMap<>();
        params.put("edRunId", outcome.runId());
        String text = suggestion == null ? "" : suggestion.strip();
        log(AgentTool.ED_SUGGEST, params, text, outcome.executed() ? "OK: recorded" : outcome.message(), outcome.executed());
        return outcome.executed() ? ToolResult.done(outcome.message(), Map.of()) : ToolResult.rejected(outcome.message());
    }

    private void log(AgentTool tool, Map<String, Object> params, String explanation, String validation, boolean executed) {
        Map<String, Object> stored = new LinkedHashMap<>();
        params.forEach((k, v) -> stored.put(k, v == null ? null : v instanceof Number || v instanceof Boolean ? v : v.toString()));
        String v = validation.length() <= 255 ? validation : validation.substring(0, 254) + "…";
        actions.save(new AiAction(agentRuns.currentOrDirect(), tool, stored,
                explanation.isEmpty() ? "(no reason given)" : explanation, v, executed, ed.liveSimTime()));
    }
}
