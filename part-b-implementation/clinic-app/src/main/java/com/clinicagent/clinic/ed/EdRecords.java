package com.clinicagent.clinic.ed;

import java.util.List;

/**
 * What an ED run records, one record per row of {@code ed_patients}, {@code ed_stage_records} and
 * {@code ed_events}. Times are whole simulated minutes since the start of the simulated day. The
 * live simulator and the database both produce these, so journeys and metrics are computed by the
 * same code whether a run is still going or long finished.
 */
public final class EdRecords {

    private EdRecords() {
    }

    public enum Outcome { IN_PROGRESS, DISCHARGED, ADMITTED, WALKED_OUT }

    public enum StageStatus { PENDING, WAITING, IN_SERVICE, DONE, CANCELLED }

    /**
     * How a parallel group's branches run. SEQUENTIAL: branch n waits for branch n-1. PARALLEL: the
     * patient waits in every ready branch and goes to whichever frees first. SMART: like PARALLEL,
     * but when several are free at once the patient goes to the one estimated to finish the whole
     * group earliest. None of them adds, skips or reorders anything outside an any-order group.
     */
    public enum Diagnostics { SEQUENTIAL, PARALLEL, SMART }

    public enum AdvisorMode { OFF, SUGGEST, AUTO }

    /** The operational policy under test. It changes decisions, never inputs. */
    public record Policy(Diagnostics diagnostics, AdvisorMode advisor) {
        public static final Policy BASELINE = new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.OFF);
    }

    /**
     * @param pathway        the synthetic route from the inputs (for analysis slices)
     * @param routeRevealed  whether the route is known operationally yet (it is decided at the
     *                       first clinician assessment); the journey view hides it until then
     */
    public record PatientRecord(String patientId, int level, String pathway, boolean routeRevealed, int arrivalMinute,
                                Integer triageStartMinute, Integer firstClinicianMinute, Integer departedMinute,
                                Outcome outcome, String reason) {

        public boolean completed() {
            return outcome == Outcome.DISCHARGED || outcome == Outcome.ADMITTED;
        }

        public Integer lengthOfStay() {
            return departedMinute == null ? null : departedMinute - arrivalMinute;
        }
    }

    /**
     * @param readyMinute  when every gate was met and the stage joined its queue
     * @param delayReason  the last reason the stage could not start when it was ready, if any
     */
    public record StageRecord(String patientId, String stage, int order, StageStatus status, List<String> prerequisites,
                              Integer readyMinute, Integer startedMinute, Integer endedMinute, String staffId,
                              String stationId, String delayReason) {

        public Integer waitMinutes() {
            return readyMinute == null || startedMinute == null ? null : startedMinute - readyMinute;
        }

        public Integer serviceMinutes() {
            return startedMinute == null || endedMinute == null ? null : endedMinute - startedMinute;
        }
    }

    public record EventRecord(int minute, String type, String patientId, String stage, String resourceId, String actor,
                              String detail) {
    }

    public record RunRecords(List<PatientRecord> patients, List<StageRecord> stages, List<EventRecord> events) {
    }
}
