package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdInputs.PatientInput;
import com.clinicagent.clinic.ed.EdRecords.AdvisorMode;
import com.clinicagent.clinic.ed.EdRecords.Diagnostics;
import com.clinicagent.clinic.ed.EdRecords.Outcome;
import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;
import com.clinicagent.clinic.ed.EdRecords.StageRecord;
import com.clinicagent.clinic.ed.EdRecords.StageStatus;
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
    static final Policy SMART = new Policy(Diagnostics.SMART, AdvisorMode.OFF);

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
    void onlyTheAutoAdvisorPagesOnCallDoctorsWhoHelpOnlyAfterArriving() {
        EdConfig config = demo();
        EdInputs busy = EdInputs.generate(config, 1000, 1.8);
        RunRecords auto = new EdSimulator(config, busy, new Policy(Diagnostics.SMART, AdvisorMode.AUTO)).runToEnd().records();
        RunRecords off = new EdSimulator(config, busy, new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.OFF)).runToEnd().records();

        assertThat(off.events()).noneMatch(e -> e.type().startsWith("PAGE_"));
        assertThat(off.stages()).noneMatch(st -> st.staffId() != null && st.staffId().startsWith("OC-"));

        EdRecords.EventRecord sent = auto.events().stream().filter(e -> e.type().equals("PAGE_SENT")).findFirst().orElseThrow();
        assertThat(sent.detail()).contains("go to Exam bay 4");
        EdRecords.EventRecord arrived = auto.events().stream()
                .filter(e -> e.type().equals("PAGE_ARRIVED") && e.resourceId().equals(sent.resourceId())).findFirst().orElseThrow();
        assertThat(arrived.minute() - sent.minute()).isEqualTo(config.onCall().travelMinutes());
        assertThat(auto.events()).anyMatch(e -> e.type().equals("PAGE_ACKED") && e.minute() == sent.minute() + config.onCall().ackMinutes());
        // The paged doctor sees patients, and never before arriving.
        List<StageRecord> byOnCall = auto.stages().stream().filter(st -> sent.resourceId().equals(st.staffId())).toList();
        assertThat(byOnCall).isNotEmpty().allMatch(st -> st.startedMinute() >= arrived.minute());
        // An overflow room is used only by the on-call doctor paged to it.
        assertThat(auto.stages().stream().filter(st -> "EX-4".equals(st.stationId()) || "EX-5".equals(st.stationId())).toList())
                .isNotEmpty().allMatch(st -> st.staffId() != null && st.staffId().startsWith("OC-"));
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
    /**
     * The per-patient summary, by hand: registration takes 20 min and there is one clerk. A arrives at 0
     * and registers 0–20; B arrives at 1 and waits 19 min for the clerk, registers 20–40, triage 40–45,
     * first assessment 45–55 (44 min after arrival), discharge 55–60: 59 min in the ED.
     */
    @Test
    void eachPatientGetsAPlainWordsSummaryOfTheirCaseAndWhatHappened() {
        EdConfig config = fixture();
        Map<String, Integer> minutes = Map.of("REGISTRATION", 20, "TRIAGE", 5, "FIRST_ASSESSMENT", 10, "DISCHARGE", 5);
        RunRecords r = new EdSimulator(config, inputs(config,
                patient("A", 0, 3, EdInputs.NO_DIAGNOSTICS, null, minutes),
                patient("B", 1, 2, EdInputs.NO_DIAGNOSTICS, null, minutes)), SEQUENTIAL).runToEnd().records();

        String story = EdViews.journey(config, r, "B", 240, m -> "t" + m).orElseThrow().story();
        assertThat(story).isEqualTo("Priority 2 (most urgent), needed a doctor's assessment only. Arrived t1 and saw a doctor "
                + "after 44 min. Longest wait: 19 min for registration (the only clerk was busy). Went home after 59 min in the ED.");
        assertThat(EdViews.journey(config, r, "A", 240, m -> "t" + m).orElseThrow().story())
                .startsWith("Priority 3 (urgent), needed a doctor's assessment only. Arrived t0 and saw a doctor after 25 min. Little waiting.");
        assertThat(EdViews.plainCause("all 2 PHYSICIAN-qualified staff busy: Dr. A with ED-1 on Triage; Dr. B with ED-2 on X"))
                .isEqualTo("both doctors were busy");
        assertThat(EdViews.plainCause("all 1 open XRAY_ROOM busy: X-ray room 1; standby X-ray room 2 closed"))
                .isEqualTo("the only open X-ray room was busy");
        assertThat(EdViews.plainCause("no RADIOGRAPHY-qualified staff on shift (unavailable: Lina); no eligible alternative"))
                .isEqualTo("no radiographer on shift");
    }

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
        assertThat(stage(r, "B", "REGISTRATION").delayReason()).contains("all 1 REGISTRATION-qualified staff busy: Clerk (CLK) with patient A on Registration");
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
    /**
     * The fixture with a second clerk, triage nurse, physician and exam bay (so two patients reach
     * diagnostics together), lab sample 5, lab result 3, X-ray 30, and two extra routes: lab only and
     * X-ray only. The configured durations equal the patients' durations, so the estimates are exact.
     */
    static EdConfig smartFixture() {
        String yml = new String(resource("ed/ed-fixture.yml"), StandardCharsets.UTF_8).replace("\r\n", "\n");
        String[][] swaps = {
                {"  - { id: RAD, name: Radiographer, qualifications: [RADIOGRAPHY] }",
                        "  - { id: RAD, name: Radiographer, qualifications: [RADIOGRAPHY] }\n"
                                + "  - { id: CLK2, name: Clerk two, qualifications: [REGISTRATION] }\n"
                                + "  - { id: RN2, name: Triage nurse, qualifications: [TRIAGE] }\n"
                                + "  - { id: MD2, name: Physician two, qualifications: [PHYSICIAN] }"},
                {"  - { id: XR,  name: X-ray room, type: XRAY_ROOM }",
                        "  - { id: XR,  name: X-ray room, type: XRAY_ROOM }\n  - { id: BAY2, name: Exam bay two, type: EXAM_BAY }"},
                {"kind: SERVICE, qualification: NURSING, minutes: { min: 1, max: 1 } }\n  LAB_RESULT",
                        "kind: SERVICE, qualification: NURSING, minutes: { min: 5, max: 5 } }\n  LAB_RESULT"},
                {"kind: DELAY, minutes: { min: 1, max: 1 } }", "kind: DELAY, minutes: { min: 3, max: 3 } }"},
                {"stationType: XRAY_ROOM, minutes: { min: 1, max: 1 } }", "stationType: XRAY_ROOM, minutes: { min: 30, max: 30 } }"},
                {"parallelGroups:", """
                          LAB_ONLY:
                            label: Lab only
                            steps:
                              - { stage: REGISTRATION,     revealAt: ARRIVAL }
                              - { stage: TRIAGE,           revealAt: ARRIVAL, after: [REGISTRATION] }
                              - { stage: FIRST_ASSESSMENT, revealAt: ARRIVAL, after: [TRIAGE] }
                              - { stage: LAB_DRAW,         revealAt: FIRST_ASSESSMENT, after: [FIRST_ASSESSMENT] }
                              - { stage: LAB_RESULT,       revealAt: FIRST_ASSESSMENT, after: [LAB_DRAW] }
                              - { stage: REASSESSMENT,     revealAt: FIRST_ASSESSMENT, after: [LAB_RESULT] }
                              - { stage: DISCHARGE,        revealAt: REASSESSMENT, after: [REASSESSMENT], when: DISCHARGE }
                        parallelGroups:"""},
        };
        for (String[] swap : swaps) {
            assertThat(yml).as("fixture text to replace").contains(swap[0]);
            yml = yml.replace(swap[0], swap[1]);
        }
        return EdConfig.load(yml.getBytes(StandardCharsets.UTF_8));
    }

    static final Map<String, Integer> SMART_MINUTES = Map.of("LAB_DRAW", 5, "LAB_RESULT", 3, "IMAGING", 30);

    /**
     * C (level 2) needs lab and X-ray; E (level 3) needs only the lab sample. Both finish their first
     * assessment at 3, when the nurse and the X-ray room are both free.
     * <pre>
     * PARALLEL (fixed order, lab first): C lab 3–8, X-ray 8–38, reassessment 38–39, discharge 39–40:
     *   LOS 40. E waits for the nurse: lab 8–13, result 13–16, reassessment 16–17, discharge 17–18:
     *   LOS 18. Together 58.
     * SMART at 3, for C: lab first → C done ≈ 38, but E, waiting for the same nurse, is pushed back
     *   5 min: score 35 + 5 = 40. X-ray first → X-ray 3–33, lab 33–38, result 38–41: done ≈ 41,
     *   nobody waiting for the X-ray: score 38. X-ray first.
     *   C: X-ray 3–33, lab 33–38, result 38–41, reassessment 41–42, discharge 42–43: LOS 43.
     *   E: lab 3–8, result 8–11, reassessment 11–12, discharge 12–13: LOS 13. Together 56.
     * </pre>
     */
    @Test
    void smartOrderPicksTheFreeStationThatFinishesEarliestCountingWhoElseIsWaiting() {
        EdConfig config = smartFixture();
        PatientInput c = patient("C", 0, 2, EdInputs.WITH_DIAGNOSTICS, null, SMART_MINUTES);
        PatientInput e = patient("E", 0, 3, "LAB_ONLY", null, SMART_MINUTES);

        RunRecords parallel = new EdSimulator(config, inputs(config, c, e), PARALLEL).runToEnd().records();
        assertThat(stage(parallel, "C", "LAB_DRAW").startedMinute()).isEqualTo(3);
        assertThat(stage(parallel, "C", "IMAGING").startedMinute()).isEqualTo(8);
        assertThat(stage(parallel, "E", "LAB_DRAW").startedMinute()).isEqualTo(8);
        assertThat(patient(parallel, "C").lengthOfStay()).isEqualTo(40);
        assertThat(patient(parallel, "E").lengthOfStay()).isEqualTo(18);

        RunRecords smart = new EdSimulator(config, inputs(config, c, e), SMART).runToEnd().records();
        assertThat(stage(smart, "C", "IMAGING").startedMinute()).isEqualTo(3);
        assertThat(stage(smart, "C", "LAB_DRAW").startedMinute()).isEqualTo(33);
        assertThat(stage(smart, "E", "LAB_DRAW").startedMinute()).isEqualTo(3);
        assertThat(patient(smart, "C").lengthOfStay()).isEqualTo(43);
        assertThat(patient(smart, "E").lengthOfStay()).isEqualTo(13);
        assertThat(smart.events()).filteredOn(ev -> ev.type().equals("ROUTED")).singleElement().satisfies(ev -> {
            assertThat(ev.patientId()).isEqualTo("C");
            assertThat(ev.actor()).isEqualTo("SMART_ORDER");
            assertThat(ev.detail()).startsWith("X-ray first (Lab sample first: done ≈ 08:38, and someone waiting for it is pushed back ≈ 5 min");
        });
        // Every required stage still happens, and reassessment still waits for both branches.
        assertThat(smart.stages()).filteredOn(st -> st.patientId().equals("C")).allMatch(st -> st.status() == StageStatus.DONE);
        assertThat(stage(smart, "C", "REASSESSMENT").startedMinute()).isEqualTo(41);
    }

    @Test
    void smartOrderMatchesTheHandCalculatedSinglePatientDay() {
        EdConfig config = fixture();
        PatientInput c = patient("C", 0, 2, EdInputs.WITH_DIAGNOSTICS, null, Map.of("REGISTRATION", 2, "TRIAGE", 2,
                "FIRST_ASSESSMENT", 5, "LAB_DRAW", 5, "LAB_RESULT", 30, "IMAGING", 10, "REASSESSMENT", 5, "DISCHARGE", 3));
        // Alone, with everything free, SMART takes the lab sample first (its result runs during the
        // X-ray), exactly as PARALLEL does: LOS 52.
        RunRecords smart = new EdSimulator(config, inputs(config, c), SMART).runToEnd().records();
        assertThat(stage(smart, "C", "LAB_DRAW").startedMinute()).isEqualTo(9);
        assertThat(patient(smart, "C").lengthOfStay()).isEqualTo(52);
    }

    /** C waits for both the lab and the X-ray (nurse and radiographer away) when it is routed. */
    private static EdSimulator blockedAtThree(EdConfig config, Policy policy) {
        EdSimulator sim = new EdSimulator(config, inputs(config,
                patient("C", 0, 2, EdInputs.WITH_DIAGNOSTICS, null, SMART_MINUTES)), policy);
        assertThat(sim.setAvailability("RN", false, "MANAGER", "nurse called away for the test").executed()).isTrue();
        assertThat(sim.setAvailability("RAD", false, "MANAGER", "radiographer away for the test").executed()).isTrue();
        sim.advanceTo(3);
        return sim;
    }

    @Test
    void routingOnlyReordersReadyStationsOfAnAnyOrderGroupAndLapses() {
        EdConfig config = smartFixture();
        EdSimulator sim = blockedAtThree(config, PARALLEL);
        assertThat(sim.routePatient("C", "REASSESSMENT", "MANAGER", "reassess before the tests").message())
                .contains("not in an any-order group");
        assertThat(sim.routePatient("C", "CT_SCAN", "MANAGER", "add a CT scan for this patient").message())
                .contains("not on C's route").contains("clinical decision");
        assertThat(sim.routePatient("NOBODY", "IMAGING", "MANAGER", "route an unknown patient").message()).contains("unknown patient");
        assertThat(sim.routePatient("C", "IMAGING", "MANAGER", "short").executed()).isFalse();

        EdSimulator.ActionResult routed = sim.routePatient("C", "IMAGING", "MANAGER", "the X-ray room is about to reopen");
        assertThat(routed.executed()).isTrue();
        assertThat(routed.message()).isEqualTo("Patient C goes to X-ray next (request lasts until 08:33)");

        // The nurse comes back at 4, but C keeps waiting for the X-ray as asked; it reopens at 6.
        sim.advanceTo(4);
        sim.setAvailability("RN", true, "MANAGER", "nurse back on the floor");
        sim.advanceTo(6);
        sim.setAvailability("RAD", true, "MANAGER", "radiographer back on the floor");
        RunRecords r = sim.runToEnd().records();
        assertThat(stage(r, "C", "IMAGING").startedMinute()).isEqualTo(6);
        assertThat(stage(r, "C", "LAB_DRAW").startedMinute()).isEqualTo(36);
        assertThat(r.events()).anyMatch(ev -> ev.type().equals("ROUTED") && ev.actor().equals("MANAGER"));

        // If the X-ray never reopens, the request lapses after 30 minutes and C takes the lab sample.
        EdSimulator lapse = blockedAtThree(config, PARALLEL);
        lapse.routePatient("C", "IMAGING", "MANAGER", "the X-ray room is about to reopen");
        lapse.advanceTo(4);
        lapse.setAvailability("RN", true, "MANAGER", "nurse back on the floor");
        RunRecords lapsed = lapse.runToEnd().records();
        assertThat(stage(lapsed, "C", "LAB_DRAW").startedMinute()).isEqualTo(33);
        assertThat(stage(lapsed, "C", "IMAGING").status()).isEqualTo(StageStatus.WAITING);

        // Under the sequential policy the group's order is fixed, so there is nothing to reorder.
        EdSimulator sequential = blockedAtThree(config, SEQUENTIAL);
        assertThat(sequential.routePatient("C", "IMAGING", "MANAGER", "the X-ray room is about to reopen").message())
                .contains("fixed order");
    }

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

    @Test
    void theAgentCannotKeepAwayEveryoneWhoDoesAStage() {
        EdConfig config = demo();
        EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, 1000, 1.8), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        sim.advanceTo(300);
        assertThat(sim.focusStaff("RN-1", "DISCHARGE", 60, "AGENT", "discharges are queueing").executed()).isTrue();
        // RN-2 is now the only triage nurse left: keeping them on discharges too would stop triage.
        assertThat(sim.focusStaff("RN-2", "DISCHARGE", 60, "AGENT", "discharges are queueing").message())
                .contains("nobody else on shift could do").contains("triage");
    }

    @Test
    void aNurseIsNotKeptOnDischargesWhileTriageHasTheLongerQueue() {
        EdConfig config = demo();
        EdInputs inputs = EdInputs.generate(config, 1000, 1.8);
        String refused = null;
        for (int minute = 60; minute <= 900 && refused == null; minute += 15) {
            EdSimulator sim = new EdSimulator(config, inputs, new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
            sim.advanceTo(minute);
            EdSimulator.ActionResult r = sim.focusStaff("RN-1", "DISCHARGE", 60, "AGENT", "discharges are queueing");
            if (!r.executed() && r.message().contains("longer queue")) refused = r.message();
        }
        // On this very busy day triage jams at some point, and then a triage nurse stays on triage.
        assertThat(refused).isNotNull().contains("triage has a longer queue").contains("than discharge");
    }

    @Test
    void theAgentIsOfferedOnlyTheToolsThatCanWorkNow() {
        EdConfig config = demo();
        EdSimulator quiet = new EdSimulator(config, EdInputs.generate(config, 1000, 0.5), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        quiet.advanceTo(5);
        assertThat(quiet.blockedAgentTools()).containsKeys("open_ed_station", "page_on_call_doctor")
                .doesNotContainKeys("keep_staff_on_stage", "suggest_ed_action");
        assertThat(quiet.blockedAgentTools().get("page_on_call_doctor")).contains("nobody is waiting");

        // On a very busy day the rules open X-ray room 2: from then on the agent is not offered "open a room".
        EdSimulator busy = new EdSimulator(config, EdInputs.generate(config, 1000, 1.8), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        String openBlocked = null;
        for (int minute = 30; minute <= 900 && openBlocked == null; minute += 15) {
            busy.advanceTo(minute);
            String why = busy.blockedAgentTools().get("open_ed_station");
            if (why != null && why.contains("XR-2 is already open")) openBlocked = why;
        }
        assertThat(openBlocked).isNotNull();
        // What is blocked is exactly what the server would refuse.
        assertThat(busy.openStation("XR-2", "AGENT", "the X-ray queue is long").message()).contains("already open");
    }

    @Test
    void theAgentCannotPageOnADayWithoutTheAiEngine() {
        EdConfig config = demo();
        EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, 1000, 1.8), SEQUENTIAL);
        sim.advanceTo(600);
        assertThat(sim.pageOnCall("AGENT", "many patients are waiting for a doctor").message()).contains("released only by the AI engine");
    }

    @Test
    void aNurseKeptOnDischargesTakesThemFirstUntilTheFocusEnds() {
        EdConfig config = demo();
        EdSimulator sim = new EdSimulator(config, EdInputs.generate(config, 1000, 1.8), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        sim.advanceTo(300);
        assertThat(sim.focusStaff("RN-3", "IMAGING", 60, "AGENT", "a nurse cannot take X-rays").message()).contains("not qualified");
        assertThat(sim.focusStaff("RN-3", "DISCHARGE", 5, "AGENT", "too short to be useful").message()).contains("between");
        assertThat(sim.focusStaff("OC-1", "DISCHARGE", 60, "AGENT", "the on-call doctor is at home").executed()).isFalse();
        assertThat(sim.focusStaff("RN-3", "DISCHARGE", 60, "AGENT", "discharges are queueing").executed()).isTrue();
        sim.advanceTo(360);
        List<StageRecord> rn3 = sim.records().stages().stream()
                .filter(s -> "RN-3".equals(s.staffId()) && s.startedMinute() != null && s.startedMinute() > 300 && s.startedMinute() < 360).toList();
        assertThat(rn3).anySatisfy(s -> assertThat(s.stage()).isEqualTo("DISCHARGE"));
        // "First", not "only": RN-3 took other work only at a moment when no discharge was waiting.
        List<StageRecord> all = sim.records().stages();
        assertThat(rn3).filteredOn(s -> !s.stage().equals("DISCHARGE")).allSatisfy(other -> assertThat(all).noneSatisfy(d -> {
            assertThat(d.stage()).isEqualTo("DISCHARGE");
            assertThat(d.readyMinute()).isNotNull().isLessThan(other.startedMinute());
            assertThat(d.startedMinute()).isNotNull().isGreaterThan(other.startedMinute());
        }));
        assertThat(sim.records().events()).anySatisfy(e -> assertThat(e.type()).isEqualTo("FOCUS_ENDED"));
        sim.advanceTo(480);
        assertThat(sim.records().stages().stream().filter(s -> "RN-3".equals(s.staffId()) && s.startedMinute() != null
                && s.startedMinute() > 360).map(StageRecord::stage).distinct().toList()).as("back on all their work").hasSizeGreaterThan(1);
    }

    @Test
    void theAgentCanPageAnOnCallDoctorOnlyWhenSomeoneIsWaitingForOne() {
        EdConfig config = demo();
        EdSimulator quiet = new EdSimulator(config, EdInputs.generate(config, 1000, 0.5), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        quiet.advanceTo(5);
        assertThat(quiet.pageOnCall("AGENT", "trying to page with nobody waiting").message()).contains("nobody is waiting");
        EdSimulator busy = new EdSimulator(config, EdInputs.generate(config, 1000, 1.8), new Policy(Diagnostics.SMART, AdvisorMode.AUTO));
        int minute = 0;
        EdSimulator.ActionResult paged = null;
        while (minute < 600 && (paged == null || !paged.executed())) {
            busy.advanceTo(minute += 10);
            paged = busy.pageOnCall("AGENT", "the doctor queue keeps growing");
        }
        assertThat(paged.executed()).as(paged.message()).isTrue();
        assertThat(busy.records().events()).anySatisfy(e -> {
            assertThat(e.type()).isEqualTo("PAGE_SENT");
            assertThat(e.actor()).isEqualTo("AGENT");
        });
    }

    @Test
    void everyPatientComesInWithAReasonThatFitsTheirPriorityAndRoute() {
        EdConfig config = demo();
        EdInputs inputs = EdInputs.generate(config, 1000, 1.4);
        assertThat(inputs.patients()).isNotEmpty().allSatisfy(p -> {
            assertThat(p.reason()).isNotBlank();
            assertThat(config.reasons()).anySatisfy(r -> {
                assertThat(r.text()).isEqualTo(p.reason());
                assertThat(r.level()).isEqualTo(p.level());
                assertThat(r.route()).isEqualTo(p.pathway());
            });
        });
        // Same day, same reasons. And the reason is drawn apart, so the rest of each patient is unchanged.
        assertThat(EdInputs.generate(config, 1000, 1.4).patients()).isEqualTo(inputs.patients());
        assertThat(EdInputs.generate(fixture(), 1000, 1.4).patients()).allSatisfy(p -> assertThat(p.reason()).isNull());
        // The stored record and the journey story carry it.
        RunRecords records = new EdSimulator(config, inputs, new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.OFF)).runToEnd().records();
        PatientRecord first = records.patients().getFirst();
        assertThat(first.reason()).isEqualTo(inputs.patients().getFirst().reason());
        assertThat(EdViews.journey(config, records, first.patientId(), config.clock().horizonMinutes(), m -> "t" + m).orElseThrow().story())
                .startsWith("Came in with: " + first.reason() + ". ");
        // Injuries on the X-ray-only route: an X-ray, never a blood test.
        Set<String> xrayOnly = new java.util.HashSet<>(inputs.patients().stream()
                .filter(p -> EdInputs.XRAY_ONLY.equals(p.pathway())).map(PatientInput::id).toList());
        assertThat(xrayOnly).isNotEmpty();
        assertThat(records.stages()).filteredOn(st -> xrayOnly.contains(st.patientId()))
                .extracting(StageRecord::stage).contains("IMAGING").doesNotContain("LAB_DRAW", "LAB_RESULT");
    }

    @Test
    void theDefaultRulesAreTheConfiguredOnesAndEachSettingChangesOnlyTheAiImprovedDay() {
        EdConfig config = demo();
        EdRules defaults = EdRules.defaults(config);
        assertThat(defaults.xrayQueueTrigger()).isEqualTo(config.advisor().queueTrigger());
        assertThat(defaults.pageQueueTrigger()).isEqualTo(config.onCall().queueTrigger());
        assertThat(defaults.nearWalkoutShare()).isEqualTo(EdSimulator.NEAR_WALKOUT_SHARE);
        assertThat(defaults.dischargeFirst()).isFalse();
        assertThat(EdRules.check("pageQueueTrigger", 1.0)).get().asString().contains("between 2 and 8");
        assertThat(EdRules.check("nearWalkoutShare", 0.5)).isEmpty();

        EdInputs in = EdInputs.generate(config, 11, 1.8);
        Policy ai = new Policy(Diagnostics.SMART, AdvisorMode.AUTO);
        Policy today = new Policy(Diagnostics.SEQUENTIAL, AdvisorMode.OFF);
        var withDefaults = new EdSimulator(config, in, ai).runToEnd().records();
        assertThat(new EdSimulator(config, in, ai, defaults).runToEnd().records()).isEqualTo(withDefaults);
        // Paging much earlier changes the AI-improved day...
        EdRules early = defaults.with("pageQueueTrigger", 2).with("pageWaitMinutes", 15);
        assertThat(new EdSimulator(config, in, ai, early).runToEnd().records()).isNotEqualTo(withDefaults);
        // ...and never today's process, which has no AI engine.
        assertThat(new EdSimulator(config, in, today, early.with("dischargeFirst", 1)).runToEnd().records())
                .isEqualTo(new EdSimulator(config, in, today).runToEnd().records());
    }

    @Test
    void dischargesFirstMakesDischargesStartSoonerWhenTheyAreTheLongestNursingQueue() {
        EdConfig config = demo();
        Policy ai = new Policy(Diagnostics.SMART, AdvisorMode.AUTO);
        double off = 0, on = 0;
        for (long seed = 1; seed <= 10; seed++) {
            EdInputs in = EdInputs.generate(config, seed, 1.8);
            off += averageWait(new EdSimulator(config, in, ai).runToEnd().records(), "DISCHARGE");
            on += averageWait(new EdSimulator(config, in, ai, EdRules.defaults(config).with("dischargeFirst", 1)).runToEnd().records(), "DISCHARGE");
        }
        assertThat(on).isLessThan(off);
    }

    private static double averageWait(EdRecords.RunRecords r, String stage) {
        return r.stages().stream().filter(s -> s.stage().equals(stage) && s.readyMinute() != null && s.startedMinute() != null)
                .mapToInt(s -> s.startedMinute() - s.readyMinute()).average().orElse(0);
    }
}
