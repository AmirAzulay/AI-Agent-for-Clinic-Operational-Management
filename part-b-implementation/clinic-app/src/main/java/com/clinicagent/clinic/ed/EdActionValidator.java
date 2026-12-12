package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.agent.ToolValidator;

import java.util.Optional;

/**
 * The rules an operational action in the ED must pass before it changes anything, as plain
 * functions of the current state (the {@link ToolValidator} pattern). Empty means allowed;
 * otherwise the reason it is rejected. Whoever asks (the deterministic advisor, a manager or the AI
 * agent) goes through the same checks.
 *
 * <p>There is deliberately no action that starts a stage, changes a priority level, orders a test or
 * moves a patient past a gate: those are workflow gates and synthetic inputs, never operational
 * choices. The one routing action only picks which of the stations a patient must visit anyway, in a
 * group the workflow marks as any-order, comes first.
 */
public final class EdActionValidator {

    private EdActionValidator() {
    }

    /** Every action must say why, like the clinic tools. */
    public static Optional<String> reason(String reason) {
        return ToolValidator.reason(reason);
    }

    /**
     * What the open-station check needs to know about the current state.
     *
     * @param eligibleStaffOnShift people on shift who hold the qualification the station's stages need
     * @param openStationsOfType   stations of the same type already open
     * @param waitingForType       patients whose next stage, ready now, needs this station type
     */
    public record OpenStationCheck(boolean runInProgress, String stationId, boolean exists, boolean standby, boolean open,
                                   String stationType, boolean usedByWorkflow, String qualification,
                                   int eligibleStaffOnShift, int openStationsOfType, int waitingForType,
                                   int syntheticTrigger) {
    }

    /** Open a standby station: only under queue pressure, and only when an eligible person can work it. */
    public static Optional<String> openStation(OpenStationCheck c) {
        if (!c.runInProgress()) return Optional.of("no ED run is in progress");
        if (!c.exists()) return Optional.of("unknown station " + c.stationId());
        if (!c.standby()) {
            return Optional.of(c.stationId() + " is not a standby station; only standby stations may be opened by this action");
        }
        if (c.open()) return Optional.of(c.stationId() + " is already open");
        if (!c.usedByWorkflow() || c.qualification() == null) {
            return Optional.of("no workflow stage uses " + c.stationType() + ", so opening " + c.stationId() + " would do nothing");
        }
        if (c.eligibleStaffOnShift() <= c.openStationsOfType()) {
            return Optional.of("opening %s adds no capacity: %d %s-qualified staff on shift for %d open %s station(s)"
                    .formatted(c.stationId(), c.eligibleStaffOnShift(), c.qualification(), c.openStationsOfType(), c.stationType()));
        }
        if (c.waitingForType() < c.syntheticTrigger()) {
            return Optional.of("no queue pressure: %d waiting for %s, below the synthetic trigger of %d"
                    .formatted(c.waitingForType(), c.stationType(), c.syntheticTrigger()));
        }
        return Optional.empty();
    }

    /** Mark a person or station available or unavailable (a manager's operational update). */
    public static Optional<String> setAvailability(boolean runInProgress, boolean exists, String resourceId) {
        if (!runInProgress) return Optional.of("no ED run is in progress");
        if (!exists) return Optional.of("unknown resource " + resourceId);
        return Optional.empty();
    }

    /** What the routing check needs to know about one patient and one stage right now. */
    public record RouteCheck(boolean runInProgress, String patientId, boolean patientExists, boolean stillInEd,
                             String stage, boolean onRoute, String status, boolean service, String groupLabel,
                             boolean anyOrderNow, int otherReadyInGroup) {
    }

    /**
     * Route a patient to one ready station of an any-order group first. Only the order changes: the
     * station must already be on the patient's route with its gates met, and at least one other
     * station of the same group must be ready, so there is a real choice.
     */
    public static Optional<String> route(RouteCheck c) {
        if (!c.runInProgress()) return Optional.of("no ED run is in progress");
        if (!c.patientExists()) return Optional.of("unknown patient " + c.patientId());
        if (!c.stillInEd()) return Optional.of(c.patientId() + " has already left the ED");
        if (!c.onRoute()) {
            return Optional.of(c.stage() + " is not on " + c.patientId() + "'s route; adding a station or test is a clinical "
                    + "decision, and routing only orders stations already on the route");
        }
        if (!c.service()) return Optional.of(c.stage() + " is a waiting period (results or bed), not a station");
        if (c.groupLabel() == null) {
            return Optional.of(c.stage() + " is not in an any-order group; its place in the route is a required gate");
        }
        if (!c.anyOrderNow()) {
            return Optional.of("the current diagnostics policy runs " + c.groupLabel().toLowerCase()
                    + " in a fixed order, so its stations cannot be reordered");
        }
        if ("DONE".equals(c.status()) || "IN_SERVICE".equals(c.status())) {
            return Optional.of(c.stage() + " is already " + ("DONE".equals(c.status()) ? "done" : "in progress"));
        }
        if (!"WAITING".equals(c.status())) {
            return Optional.of(c.stage() + " is not ready: its prerequisites are not done, and a required gate cannot be bypassed");
        }
        if (c.otherReadyInGroup() == 0) {
            return Optional.of("no other " + c.groupLabel().toLowerCase() + " station is ready for " + c.patientId()
                    + ", so there is no order to choose");
        }
        return Optional.empty();
    }

    /** A suggestion changes nothing; it only needs to be a real one. */
    public static Optional<String> suggestion(String text) {
        if (text == null || text.strip().length() < 10 || text.length() > 1000) {
            return Optional.of("a suggestion must be 10–1000 characters");
        }
        return Optional.empty();
    }
}
