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
 * moves a patient: those are workflow gates and synthetic inputs, never operational choices.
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

    /** A suggestion changes nothing; it only needs to be a real one. */
    public static Optional<String> suggestion(String text) {
        if (text == null || text.strip().length() < 10 || text.length() > 1000) {
            return Optional.of("a suggestion must be 10–1000 characters");
        }
        return Optional.empty();
    }
}
