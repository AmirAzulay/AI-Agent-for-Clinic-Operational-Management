package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdInputs.PatientInput;
import com.clinicagent.clinic.ed.EdRecords.AdvisorMode;
import com.clinicagent.clinic.ed.EdRecords.Diagnostics;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import org.junit.jupiter.api.Test;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** The ED core without Spring: hand-calculated fixtures and invariants over the demo config. */
class EdSimulatorTest {

    static final Policy SEQUENTIAL = new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.OFF);
    static final Policy PARALLEL = new Policy(Diagnostics.PARALLEL, AdvisorMode.OFF);

    static EdConfig fixture() {
        return EdConfig.load(resource("ed/ed-fixture.yml"));
    }

    static EdConfig demo() {
        return EdConfig.loadClasspath("ed/ed-workflow.yml");
    }

    static byte[] resource(String name) {
        try (InputStream in = EdSimulatorTest.class.getClassLoader().getResourceAsStream(name)) {
            return in.readAllBytes();
        } catch (IOException e) {
            throw new IllegalStateException(e);
        }
    }

    static PatientInput patient(String id, int arrival, int level, String pathway, Integer patience, Map<String, Integer> minutes) {
        Map<String, Integer> all = new HashMap<>(Map.of("REGISTRATION", 1, "TRIAGE", 1, "FIRST_ASSESSMENT", 1, "LAB_DRAW", 1,
                "LAB_RESULT", 1, "IMAGING", 1, "REASSESSMENT", 1, "DISCHARGE", 1));
        all.putAll(minutes);
        return new PatientInput(id, arrival, level, pathway, EdConfig.DISCHARGE, patience, Map.copyOf(all));
    }

    static EdInputs inputs(EdConfig config, PatientInput... patients) {
        return new EdInputs(0, 1.0, config.hash(), List.of(patients));
    }

    static StageRecord stage(RunRecords r, String patient, String stage) {
        return r.stages().stream().filter(s -> s.patientId().equals(patient) && s.stage().equals(stage)).findFirst().orElseThrow();
    }

    static PatientRecord patient(RunRecords r, String id) {
        return r.patients().stream().filter(p -> p.patientId().equals(id)).findFirst().orElseThrow();
    }

    @Test
    void theDemoConfigLoadsAndABrokenRouteIsRejected() {
        EdConfig config = demo();
        assertThat(config.pathways()).containsKeys(EdInputs.NO_DIAGNOSTICS, EdInputs.WITH_DIAGNOSTICS);
        assertThat(config.hash()).hasSize(16);

        String broken = new String(resource("ed/ed-fixture.yml"), StandardCharsets.UTF_8)
                .replace("{ stage: TRIAGE,           revealAt: ARRIVAL, after: [REGISTRATION] }",
                        "{ stage: TRIAGE,           revealAt: ARRIVAL, after: [FIRST_ASSESSMENT] }");
        assertThatThrownBy(() -> EdConfig.load(broken.getBytes(StandardCharsets.UTF_8)))
                .hasMessageContaining("prerequisite FIRST_ASSESSMENT must come earlier");
    }

    /**
     * Two patients, one person per role, worked out by hand:
     * <pre>
     * A arrives 0: registration 0–5, triage 5–10, first assessment 10–20, discharge 20–25. LOS 25.
     * B arrives 2: registration waits for the clerk, 5–10 (wait 3); triage 10–15; first assessment
     *   waits for the physician, 20–30 (wait 5); discharge 30–35. Arrival to triage 8, to first
     *   clinician 18, LOS 33.
     * </pre>
     */
    @Test
    void waitsAndCompletionTimesMatchAHandCalculation() {
        EdConfig config = fixture();
        Map<String, Integer> minutes = Map.of("REGISTRATION", 5, "TRIAGE", 5, "FIRST_ASSESSMENT", 10, "DISCHARGE", 5);
        RunRecords r = new EdSimulator(config, inputs(config,
                patient("A", 0, 3, EdInputs.NO_DIAGNOSTICS, null, minutes),
                patient("B", 2, 3, EdInputs.NO_DIAGNOSTICS, null, minutes)), SEQUENTIAL).runToEnd().records();

        PatientRecord a = patient(r, "A");
        assertThat(a.outcome()).isEqualTo(Outcome.DISCHARGED);
        assertThat(a.triageStartMinute()).isEqualTo(5);
        assertThat(a.firstClinicianMinute()).isEqualTo(10);
        assertThat(a.lengthOfStay()).isEqualTo(25);

        PatientRecord b = patient(r, "B");
        assertThat(stage(r, "B", "REGISTRATION").waitMinutes()).isEqualTo(3);
        assertThat(stage(r, "B", "REGISTRATION").delayReason()).contains("all 1 REGISTRATION-qualified staff busy: Clerk (CLK) with A on Registration");
        assertThat(b.triageStartMinute() - b.arrivalMinute()).isEqualTo(8);
        assertThat(stage(r, "B", "FIRST_ASSESSMENT").readyMinute()).isEqualTo(15);
        assertThat(stage(r, "B", "FIRST_ASSESSMENT").startedMinute()).isEqualTo(20);
        assertThat(stage(r, "B", "FIRST_ASSESSMENT").waitMinutes()).isEqualTo(5);
        assertThat(b.firstClinicianMinute() - b.arrivalMinute()).isEqualTo(18);
        assertThat(b.departedMinute()).isEqualTo(35);
        assertThat(b.lengthOfStay()).isEqualTo(33);

        EdMetrics.RunMetrics m = EdMetrics.of(config, r, 240);
        assertThat(m.counts().completed()).isEqualTo(2);
        assertThat(m.lengthOfStay().n()).isEqualTo(2);
        assertThat(m.lengthOfStay().median()).as("fewer than 5 values: no median").isNull();
        assertThat(m.lengthOfStay().mean()).isEqualTo(29.0);
        // Synthetic target of 6 min to triage: A took 5, B took 8.
        assertThat(m.targets().getFirst().violations()).isEqualTo(1);
        assertThat(m.targets().getFirst().denominator()).isEqualTo(2);

        EdViews.Journey journey = EdViews.journey(config, r, "B", 240, minute -> "m" + minute).orElseThrow();
        assertThat(journey.lengthOfStayMinutes()).isEqualTo(33);
        assertThat(journey.totalWaitMinutes()).as("3 for registration + 0 triage + 5 assessment + 0 discharge").isEqualTo(8);
        assertThat(journey.totalServiceMinutes()).isEqualTo(25);
        assertThat(journey.byArea()).extracting(EdViews.AreaTime::area).containsExactly("Reception", "Triage", "Exam area");

        // Run summary: A waited 0 and was served 25; B waited 8 (3 registration + 5 assessment), served 25.
        EdViews.Summary summary = EdViews.summary(config, r, 240, minute -> "m" + minute, Set.of(), Set.of());
        assertThat(summary.patients()).isEqualTo(2);
        assertThat(summary.completed()).isEqualTo(2);
        assertThat(summary.totalTimeInEdMinutes()).isEqualTo(25 + 33);
        assertThat(summary.totalWaitMinutes()).isEqualTo(8);
        assertThat(summary.totalServiceMinutes()).isEqualTo(50);
        assertThat(summary.averageTimeInEdMinutes()).isEqualTo(29.0);
        assertThat(summary.rows()).extracting(EdViews.PatientTotals::waitMinutes).containsExactly(0, 8);
        EdViews.StageTotals registration = summary.stages().getFirst();
        assertThat(registration.stage()).isEqualTo("REGISTRATION");
        assertThat(registration.patients()).isEqualTo(2);
        assertThat(registration.totalWaitMinutes()).isEqualTo(3);
        assertThat(registration.longestWaitMinutes()).isEqualTo(3);
        assertThat(registration.totalServiceMinutes()).isEqualTo(10);
        assertThat(summary.stages()).filteredOn(s -> s.stage().equals("FIRST_ASSESSMENT"))
                .extracting(EdViews.StageTotals::totalWaitMinutes).containsExactly(5);
        assertThat(summary.areas()).extracting(EdViews.AreaTotals::area).containsExactly("Reception", "Triage", "Exam area");
        assertThat(EdViews.summary(config, r, 240, minute -> "m" + minute, Set.of(1), Set.of()).patients())
                .as("level filter").isZero();
        assertThat(EdViews.summary(config, r, 240, minute -> "m" + minute, Set.of(), Set.of("DISCHARGED")).patients())
                .as("outcome filter").isEqualTo(2);
    }

    /**
     * One diagnostic patient, durations: registration 2, triage 2, assessment 5, lab sample 5, lab
     * result 30, X-ray 10, reassessment 5, discharge 3.
     * <pre>
     * SEQUENTIAL: lab sample 9–14, result 14–44, X-ray only after the lab branch: 44–54,
     *   reassessment 54–59, discharge 59–62. LOS 62.
     * PARALLEL:   lab sample 9–14 (X-ray ready at 9 but the patient is busy), result 14–44 while
     *   X-ray runs 14–24, reassessment 44–49, discharge 49–52. LOS 52.
     * </pre>
     */
    @Test
    void parallelDiagnosticsOverlapOnlyWhereTheGroupAllowsIt() {
        EdConfig config = fixture();
        PatientInput c = patient("C", 0, 2, EdInputs.WITH_DIAGNOSTICS, null, Map.of("REGISTRATION", 2, "TRIAGE", 2,
                "FIRST_ASSESSMENT", 5, "LAB_DRAW", 5, "LAB_RESULT", 30, "IMAGING", 10, "REASSESSMENT", 5, "DISCHARGE", 3));

        RunRecords sequential = new EdSimulator(config, inputs(config, c), SEQUENTIAL).runToEnd().records();
        assertThat(stage(sequential, "C", "IMAGING").prerequisites()).containsExactlyInAnyOrder("FIRST_ASSESSMENT", "LAB_DRAW", "LAB_RESULT");
        assertThat(stage(sequential, "C", "IMAGING").startedMinute()).isEqualTo(44);
        assertThat(patient(sequential, "C").lengthOfStay()).isEqualTo(62);

        RunRecords parallel = new EdSimulator(config, inputs(config, c), PARALLEL).runToEnd().records();
        assertThat(stage(parallel, "C", "IMAGING").readyMinute()).isEqualTo(9);
        assertThat(stage(parallel, "C", "IMAGING").startedMinute()).isEqualTo(14);
        assertThat(stage(parallel, "C", "IMAGING").delayReason()).isEqualTo("patient is busy with Lab sample");
        assertThat(stage(parallel, "C", "REASSESSMENT").startedMinute()).isEqualTo(44);
        assertThat(patient(parallel, "C").lengthOfStay()).isEqualTo(52);

        // A group that does not allow parallel work runs serially even under the PARALLEL policy.
        String serialOnly = new String(resource("ed/ed-fixture.yml"), StandardCharsets.UTF_8)
                .replace("parallelAllowed: true", "parallelAllowed: false");
        EdConfig strict = EdConfig.load(serialOnly.getBytes(StandardCharsets.UTF_8));
        EdSimulator sim = new EdSimulator(strict, inputs(strict, c), PARALLEL).runToEnd();
        assertThat(patient(sim.records(), "C").lengthOfStay()).isEqualTo(62);
        assertThat(sim.records().events()).anyMatch(e -> e.type().equals("POLICY_NOTE"));
    }

    /** E holds the clerk for 30 minutes; F (patience 10) walks out at 11 and is not a completed visit. */
    @Test
    void walkoutsAreKeptApartFromCompletedVisits() {
        EdConfig config = fixture();
        RunRecords r = new EdSimulator(config, inputs(config,
                patient("E", 0, 3, EdInputs.NO_DIAGNOSTICS, null, Map.of("REGISTRATION", 30)),
                patient("F", 1, 4, EdInputs.NO_DIAGNOSTICS, 10, Map.of())), SEQUENTIAL).runToEnd().records();

        PatientRecord f = patient(r, "F");
        assertThat(f.outcome()).isEqualTo(Outcome.WALKED_OUT);
        assertThat(f.departedMinute()).isEqualTo(11);
        assertThat(f.completed()).isFalse();
        assertThat(f.firstClinicianMinute()).isNull();
        assertThat(stage(r, "F", "REGISTRATION").status()).isEqualTo(EdRecords.StageStatus.CANCELLED);

        EdMetrics.RunMetrics m = EdMetrics.of(config, r, 240);
        assertThat(m.counts().completed()).isEqualTo(1);
        assertThat(m.counts().walkedOut()).isEqualTo(1);
        assertThat(m.lengthOfStay().n()).as("LOS counts completed visits only").isEqualTo(1);
        assertThat(m.walkoutRate()).isEqualTo("1 of 2 (50.0%)");
    }

    /** The only triage nurse goes off: the queue waits intact, an exception is raised, and it resumes when she is back. */
    @Test
    void withNoEligibleAlternativeTheQueueStaysIntactAndAnExceptionIsRaised() {
        EdConfig config = fixture();
        EdSimulator sim = new EdSimulator(config, inputs(config,
                patient("G", 5, 3, EdInputs.NO_DIAGNOSTICS, null, Map.of())), SEQUENTIAL);
        sim.advanceTo(0);
        assertThat(sim.setAvailability("RN", false, "MANAGER", "synthetic test: nurse called away").executed()).isTrue();
        sim.advanceTo(30);

        StageRecord triage = stage(sim.records(), "G", "TRIAGE");
        assertThat(triage.status()).isEqualTo(EdRecords.StageStatus.WAITING);
        assertThat(triage.delayReason()).contains("no TRIAGE-qualified staff on shift");
        assertThat(sim.openExceptions()).contains("STAFF:TRIAGE");
        assertThat(sim.records().events()).anyMatch(e -> e.type().equals("EXCEPTION") && e.detail().contains("Queue left intact"));

        sim.setAvailability("RN", true, "MANAGER", "synthetic test: nurse is back");
        sim.runToEnd();
        assertThat(stage(sim.records(), "G", "TRIAGE").startedMinute()).isEqualTo(30);
        assertThat(patient(sim.records(), "G").outcome()).isEqualTo(Outcome.DISCHARGED);
        assertThat(sim.records().events()).anyMatch(e -> e.type().equals("EXCEPTION_CLEARED"));
    }

    @Test
    void identicalInputsReplayIdentically() {
        EdConfig config = demo();
        EdInputs one = EdInputs.generate(config, 2026, 1.4);
        EdInputs two = EdInputs.generate(config, 2026, 1.4);
        assertThat(one).isEqualTo(two);
        Policy auto = new Policy(Diagnostics.PARALLEL, AdvisorMode.AUTO);
        assertThat(new EdSimulator(config, one, auto).runToEnd().records())
                .isEqualTo(new EdSimulator(config, two, auto).runToEnd().records());
        assertThat(EdInputs.generate(config, 2027, 1.4)).isNotEqualTo(one);
    }

    /**
     * Over many seeds, both policies and the advisor on, no gate, qualification or capacity is ever
     * bypassed: every stage starts after its prerequisites end, nobody and nothing is in two places
     * at once, a closed station is never used, and a patient is in one service at a time.
     */
    @Test
    void gatesQualificationsAndCapacityHoldInEveryRun() {
        EdConfig config = demo();
        for (long seed = 1; seed <= 15; seed++) {
            for (Policy policy : List.of(SEQUENTIAL, new Policy(Diagnostics.PARALLEL, AdvisorMode.AUTO))) {
                EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, seed, 1.6), policy).runToEnd();
                RunRecords r = sim.records();
                Map<String, List<int[]>> busy = new HashMap<>();
                for (StageRecord s : r.stages()) {
                    if (s.startedMinute() == null) continue;
                    for (String gate : s.prerequisites()) {
                        StageRecord g = stage(r, s.patientId(), gate);
                        assertThat(g.endedMinute()).as("%s %s after %s (seed %d)", s.patientId(), s.stage(), gate, seed)
                                .isNotNull().isLessThanOrEqualTo(s.startedMinute());
                    }
                    EdConfig.StageDef def = config.stage(s.stage());
                    if (def.kind() != EdConfig.Kind.SERVICE) continue;
                    String qualification = def.qualification();
                    assertThat(config.staff().stream().filter(x -> x.id().equals(s.staffId())).findFirst().orElseThrow()
                            .qualifications()).contains(qualification);
                    int end = s.endedMinute() == null ? sim.horizon() : s.endedMinute();
                    busy.computeIfAbsent(s.staffId(), k -> new ArrayList<>()).add(new int[] {s.startedMinute(), end});
                    busy.computeIfAbsent("patient:" + s.patientId(), k -> new ArrayList<>()).add(new int[] {s.startedMinute(), end});
                    if (s.stationId() != null) busy.computeIfAbsent(s.stationId(), k -> new ArrayList<>()).add(new int[] {s.startedMinute(), end});
                }
                busy.forEach((resource, intervals) -> {
                    intervals.sort((x, y) -> Integer.compare(x[0], y[0]));
                    for (int i = 1; i < intervals.size(); i++) {
                        assertThat(intervals.get(i)[0]).as("%s double-booked", resource).isGreaterThanOrEqualTo(intervals.get(i - 1)[1]);
                    }
                });
                // XR-2 is used only after an executed open action.
                Integer opened = r.events().stream().filter(e -> e.type().equals("ACTION_EXECUTED") && "XR-2".equals(e.resourceId()))
                        .map(EdRecords.EventRecord::minute).findFirst().orElse(null);
                r.stages().stream().filter(s -> "XR-2".equals(s.stationId()))
                        .forEach(s -> assertThat(opened).isNotNull().isLessThanOrEqualTo(s.startedMinute()));
            }
        }
    }

    @Test
    void openingTheStandbyStationIsCheckedAgainstPressureStaffAndCapacity() {
        EdConfig config = demo();
        EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, 7, 1.0), SEQUENTIAL);
        sim.advanceTo(10);
        assertThat(sim.openStation("XR-2", "AGENT", "imaging looks busy to me").message()).contains("no queue pressure");
        assertThat(sim.openStation("XR-1", "AGENT", "open the main x-ray room").message()).contains("not a standby station");
        assertThat(sim.openStation("EX-9", "AGENT", "open an exam bay that does not exist").message()).contains("unknown station");
        assertThat(sim.openStation("XR-2", "AGENT", "no").message()).contains("reason");
        assertThat(sim.records().events()).filteredOn(e -> e.type().equals("ACTION_REJECTED")).hasSize(4);
        assertThat(sim.records().events()).filteredOn(e -> e.type().equals("REVIEW_REQUESTED")).hasSize(4);

        // At 16:00 the second radiographer goes off: opening a second room would add no capacity.
        sim.advanceTo(config.minuteOf("16:30"));
        assertThat(sim.checkOpenStation("XR-2")).hasValueSatisfying(reason -> assertThat(reason).contains("adds no capacity"));
    }

    @Test
    void underPressureTheAdvisorOpensTheStandbyRoomThroughTheSameChecks() {
        EdConfig config = demo();
        EdInputs inputs = EdInputs.generate(config, 1, 1.4);
        RunRecords auto = new EdSimulator(config, inputs, new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.AUTO)).runToEnd().records();
        assertThat(auto.events()).anyMatch(e -> e.type().equals("ACTION_EXECUTED") && "XR-2".equals(e.resourceId())
                && "ADVISOR".equals(e.actor()) && e.detail().contains("synthetic trigger"));
        assertThat(auto.stages()).anyMatch(s -> "XR-2".equals(s.stationId()));

        RunRecords suggest = new EdSimulator(config, inputs, new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.SUGGEST)).runToEnd().records();
        assertThat(suggest.events()).anyMatch(e -> e.type().equals("SUGGESTION") && "XR-2".equals(e.resourceId()));
        assertThat(suggest.stages()).noneMatch(s -> "XR-2".equals(s.stationId()));
    }

    @Test
    void aPolicyNeverChangesTheInputs() {
        EdConfig config = demo();
        EdInputs inputs = EdInputs.generate(config, 3, 1.4);
        RunRecords a = new EdSimulator(config, inputs, SEQUENTIAL).runToEnd().records();
        RunRecords b = new EdSimulator(config, inputs, PARALLEL).runToEnd().records();
        assertThat(a.patients()).extracting(PatientRecord::patientId, PatientRecord::arrivalMinute, PatientRecord::level, PatientRecord::pathway)
                .isEqualTo(b.patients().stream().map(p -> org.assertj.core.groups.Tuple.tuple(p.patientId(), p.arrivalMinute(), p.level(), p.pathway())).toList());
        assertThat(inputs).isEqualTo(EdInputs.generate(config, 3, 1.4));
    }
}
