package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.domain.AiAction;
import com.clinicagent.clinic.domain.AiActionRepository;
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
 * explanation and outcome. The agent can read, open a standby station, or leave a suggestion; it
 * cannot assign urgency, order tests, start stages or move patients, because no such tool exists.
 */
@Service
public class EdToolService {

    private static final EdService.Actor AGENT = new EdService.Actor("AGENT", null);

    private final EdService ed;
    private final AiActionRepository actions;
    private final AgentRunService agentRuns;

    public EdToolService(EdService ed, AiActionRepository actions, AgentRunService agentRuns) {
        this.ed = ed;
        this.actions = actions;
        this.agentRuns = agentRuns;
    }

    /** What the agent sees: the flow, the bottleneck, resources, open exceptions and recent decisions. */
    public record EdStateView(boolean running, Long runId, String simClock, String notice, EdViews.Flow flow,
                              List<String> allowedActions) {
    }

    @Transactional
    public EdStateView getEdState() {
        Optional<Long> runId = ed.currentRunId();
        EdService.RunStatus status = ed.status();
        EdViews.Flow flow = runId.flatMap(ed::view)
                .map(v -> EdViews.flow(ed.config(), v.records(), v.resources(), v.openExceptions(), v.nowMinute(), v.finished(), v.clock()))
                .orElse(null);
        log(AgentTool.ED_READ_STATE, Map.of(), "read the ED state", "OK", true);
        return new EdStateView(status.running(), status.runId(), status.now() == null ? null : status.now().clock(),
                ed.config().notice(), flow, List.of(
                "open_ed_station: open a STANDBY station (XR-2) when its queue is at the synthetic trigger and an eligible person is free",
                "suggest_ed_action: anything else, for staff review; changes nothing"));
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
