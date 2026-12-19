package com.clinicagent.clinic.agent;

import com.clinicagent.clinic.model.AlertSeverity;
import com.clinicagent.clinic.model.DepartmentStatus;
import org.springaicommunity.mcp.annotation.McpTool;
import org.springaicommunity.mcp.annotation.McpToolParam;
import org.springframework.stereotype.Component;

/**
 * The clinic tools as an MCP server (served at /mcp, behind the agent service token). Descriptions
 * are written for the model: when to use each tool, and what the backend will refuse. Every call
 * goes through {@link ClinicToolService}, which validates, executes and logs it.
 */
@Component
public class McpClinicTools {

    private final ClinicToolService tools;
    private final EdToolService edTools;

    public McpClinicTools(ClinicToolService tools, EdToolService edTools) {
        this.tools = tools;
        this.edTools = edTools;
    }

    @McpTool(name = "get_clinic_state", description = """
            Current state of the simulated clinic: per department its status, queue, waits, rooms \
            (available/occupied/inactive), doctors and walkouts in the last 15 simulated minutes; \
            medication stock with thresholds and restocks already on their way; active alerts. \
            Call this first, and again after acting to see the effect.""")
    public ClinicToolService.ClinicView getClinicState() {
        return tools.getClinicState();
    }

    @McpTool(name = "open_room", description = """
            Open one INACTIVE treatment room in a department so more patients can be treated at once. \
            Only allowed when the department is WARNING or worse and has an inactive room. Opening a \
            room helps only if the department also has a free doctor (doctorsAvailable and capacity).""")
    public ToolResult openRoom(
            @McpToolParam(description = "Department id from get_clinic_state") long departmentId,
            @McpToolParam(description = "Why, citing the numbers you saw (at least 10 characters)") String reason) {
        return tools.openRoom(departmentId, reason);
    }

    @McpTool(name = "create_alert", description = """
            Raise an alert for staff. Use for problems you cannot fix with another tool (for example a \
            department overloaded with no room left to open, or a doctor shortage). Refused if the same \
            type is already open for that department. Department alerts close by themselves when the \
            department is back to NORMAL.""")
    public ToolResult createAlert(
            @McpToolParam(description = "OVERLOAD, ROOM_SHORTAGE, STAFF_SHORTAGE, MEDICATION_SHORTAGE or OTHER") String type,
            @McpToolParam(description = "INFO, WARNING or CRITICAL") String severity,
            @McpToolParam(description = "Department id, or omit for a clinic-wide alert", required = false) Long departmentId,
            @McpToolParam(description = "What staff should know, 10–500 characters") String message,
            @McpToolParam(description = "Why you are raising it (at least 10 characters)") String reason) {
        AlertSeverity parsed = parse(AlertSeverity.class, severity);
        if (parsed == null) return ToolResult.rejected("severity must be INFO, WARNING or CRITICAL");
        return tools.createAlert(type == null ? null : type.strip().toUpperCase(), parsed, departmentId, message, reason);
    }

    @McpTool(name = "escalate_department_status", description = """
            Raise a department's status for a while, as an early warning before the queue shows it. \
            Only upward and one level at a time (NORMAL→WARNING→OVERLOADED→CRITICAL). The department \
            then shows the higher of this and its own status until the minutes run out.""")
    public ToolResult escalateDepartmentStatus(
            @McpToolParam(description = "Department id") long departmentId,
            @McpToolParam(description = "WARNING, OVERLOADED or CRITICAL") String status,
            @McpToolParam(description = "How long, 1–120 simulated minutes") int minutes,
            @McpToolParam(description = "Why, citing the trend you saw (at least 10 characters)") String reason) {
        DepartmentStatus parsed = parse(DepartmentStatus.class, status);
        if (parsed == null) return ToolResult.rejected("status must be WARNING, OVERLOADED or CRITICAL");
        return tools.escalateDepartmentStatus(departmentId, parsed, minutes, reason);
    }

    @McpTool(name = "request_medication_restock", description = """
            Order more of a medication. Only allowed when its stock is below its threshold and no \
            restock is already on its way. The delivery arrives 30 simulated minutes later.""")
    public ToolResult requestMedicationRestock(
            @McpToolParam(description = "Medication id from get_clinic_state") long medicationId,
            @McpToolParam(description = "Units to order, at least 1 and at most twice the medication's normal stock") int quantity,
            @McpToolParam(description = "Why (at least 10 characters)") String reason) {
        return tools.requestMedicationRestock(medicationId, quantity, reason);
    }

    @McpTool(name = "write_summary", description = """
            Save your operational summary for this run: what you saw, what you did and why, and what \
            staff should watch next. Call it once, at the end. 20–4000 characters.""")
    public ToolResult writeSummary(@McpToolParam(description = "The summary") String text) {
        return tools.writeSummary(text);
    }

    // ---------------------------------------------------------------- ED workflow (synthetic)

    @McpTool(name = "get_ed_state", description = """
            The live synthetic emergency-department (ED) run: patients waiting and in progress per \
            stage with their waits, every person and station (free, busy, off shift, closed), the \
            current bottleneck with its reason, open exceptions, and recent decisions. Priority levels \
            and routes are synthetic inputs: you never set them.""")
    public EdToolService.EdStateView getEdState() {
        return edTools.getEdState();
    }

    @McpTool(name = "open_ed_station", description = """
            Open a STANDBY station in the ED (the standby X-ray room, XR-2) to add diagnostic capacity. \
            The backend allows it only while the run is going, the station is standby and closed, the \
            waiting queue for its stage is at the synthetic trigger, and more qualified staff are on \
            shift than stations open. A refused request changes nothing and is recorded for staff review.""")
    public ToolResult openEdStation(
            @McpToolParam(description = "Station id from get_ed_state, e.g. XR-2") String stationId,
            @McpToolParam(description = "Why, citing the queue and staff you saw (at least 10 characters)") String reason) {
        return edTools.openEdStation(stationId, reason);
    }

    @McpTool(name = "route_ed_patient", description = """
            Choose which READY station of an any-order group (the lab and imaging branches of the \
            diagnostics group) a patient takes first, e.g. X-ray before the lab sample when the X-ray \
            room is about to free up. Only the order changes: the station must already be on the \
            patient's route with its gates met, another station of the group must be ready too, and the \
            request lapses after 30 simulated minutes. It never adds, skips or reorders a required gate.""")
    public ToolResult routeEdPatient(
            @McpToolParam(description = "Synthetic patient id, a number such as 26") String patientId,
            @McpToolParam(description = "Stage code from the patient's journey, e.g. IMAGING or LAB_DRAW") String stage,
            @McpToolParam(description = "Why, citing the queues you saw (at least 10 characters)") String reason) {
        return edTools.routeEdPatient(patientId, stage, reason);
    }

    @McpTool(name = "suggest_ed_action", description = """
            Record an operational suggestion for ED staff when no tool can do it (for example calling in \
            more staff). It changes nothing. Never suggest clinical decisions: urgency, tests, treatment \
            or skipping a workflow step. 10–1000 characters.""")
    public ToolResult suggestEdAction(@McpToolParam(description = "The suggestion and why") String suggestion) {
        return edTools.suggestEdAction(suggestion);
    }

    @McpTool(name = "list_ed_runs", description = """
            Stored synthetic ED runs, newest first, with seed, traffic, policy and status, plus the latest \
            comparisons. Use it to find run and comparison ids for the other ED history tools. Read-only.""")
    public ToolResult listEdRuns(@McpToolParam(description = "How many runs, 1–100 (default 20)", required = false) Integer limit) {
        return edTools.listEdRuns(limit);
    }

    @McpTool(name = "get_ed_run_metrics", description = """
            Metrics of one ED run in simulated minutes: counts with denominators (arrived, completed, walked \
            out, still in the ED), arrival→triage, arrival→first clinician, length of stay, wait and service \
            per stage (median and p90 only where the sample allows), synthetic target violations, the same \
            per route and priority slice, and findings already written. Read-only.""")
    public ToolResult getEdRunMetrics(@McpToolParam(description = "ED run id from list_ed_runs") Long runId) {
        return edTools.getEdRunMetrics(runId);
    }

    @McpTool(name = "get_ed_patient_journey", description = """
            One synthetic patient's journey in an ED run: every stage with queued/start/end times, wait, \
            duration, staff, station and why it waited, time per area and total time in the ED. Read-only.""")
    public ToolResult getEdPatientJourney(
            @McpToolParam(description = "ED run id") Long runId,
            @McpToolParam(description = "Synthetic patient id, a number such as 26") String patientId) {
        return edTools.getEdPatientJourney(runId, patientId);
    }

    @McpTool(name = "get_ed_comparison", description = """
            A stored paired comparison of two ED policies on identical synthetic inputs: per-arm counts, \
            walkouts, throughput, medians and p90 by route and priority, per-patient paired changes, the \
            subgroups that got worse, limitations, and findings already written. Read-only.""")
    public ToolResult getEdComparison(@McpToolParam(description = "Comparison id from list_ed_runs") Long comparisonId) {
        return edTools.getEdComparison(comparisonId);
    }

    @McpTool(name = "write_ed_finding", description = """
            Write a conclusion about exactly one ED run or one comparison, for staff to read next to it. \
            Cite the numbers you used (with their n) and say what got worse as well as what got better. \
            It changes no simulation. Synthetic data only: never claim real-world effects or give clinical \
            advice. 20–4000 characters.""")
    public ToolResult writeEdFinding(
            @McpToolParam(description = "ED run id, or leave empty when writing about a comparison", required = false) Long runId,
            @McpToolParam(description = "Comparison id, or leave empty when writing about a run", required = false) Long comparisonId,
            @McpToolParam(description = "The finding, with the evidence it rests on") String finding) {
        return edTools.writeEdFinding(runId, comparisonId, finding);
    }

    private static <E extends Enum<E>> E parse(Class<E> type, String value) {
        if (value == null) return null;
        try {
            return Enum.valueOf(type, value.strip().toUpperCase());
        } catch (IllegalArgumentException e) {
            return null;
        }
    }
}
