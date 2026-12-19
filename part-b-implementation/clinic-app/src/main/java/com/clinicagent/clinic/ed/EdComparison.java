package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.ed.EdRecords.PatientRecord;
import com.clinicagent.clinic.ed.EdRecords.Policy;
import com.clinicagent.clinic.ed.EdRecords.RunRecords;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.Function;
import java.util.function.Predicate;

/**
 * A paired comparison of two operational policies on the same ED model. For every traffic level
 * and seed the inputs are generated once and both policies run on that same object, so the
 * scenario, capacities, case mix, arrivals and service requirements are identical and only the
 * policy differs. Deterministic: no paid model, no network.
 */
public final class EdComparison {

    private EdComparison() {
    }

    public static final int MAX_SEEDS = 30;
    public static final int MAX_TRAFFIC_LEVELS = 3;

    public record Request(List<Long> seeds, List<Double> trafficLevels, Policy baseline, Policy candidate) {
    }

    /** One simulated day, kept so the caller can store it. */
    public record Run(double traffic, long seed, Policy policy, EdSimulator simulator) {
    }

    public record SliceResult(String slice, String metric, EdMetrics.Stat baseline, EdMetrics.Stat candidate,
                              Double medianDelta, String verdict) {
    }

    /** Same synthetic patients, completed under both policies: candidate minus baseline, per patient. */
    public record PairedResult(String slice, String metric, int pairedPatients, Double medianDifference,
                               int improved, int worsened, int unchanged) {
    }

    public record ArmSummary(int runs, EdMetrics.Counts counts, String walkoutRate, double completedPerRun,
                             List<EdMetrics.TargetCheck> targets, int actionsExecuted) {
    }

    public record Scenario(double traffic, String label, int arrivalsPerRunMin, int arrivalsPerRunMax,
                           boolean inputsIdentical, ArmSummary baseline, ArmSummary candidate,
                           List<SliceResult> slices, List<PairedResult> paired) {
    }

    public record Report(String configVersion, String configHash, List<Long> seeds, List<Double> trafficLevels,
                         Policy baseline, Policy candidate, List<Scenario> scenarios, List<String> worseSubgroups,
                         List<String> limitations) {
    }

    public record Result(Report report, List<Run> runs) {
    }

    private record Slice(String name, Predicate<PatientRecord> test) {
    }

    private static final List<Slice> SLICES = List.of(
            new Slice("All patients", p -> true),
            new Slice("Route: assessment only", p -> EdInputs.NO_DIAGNOSTICS.equals(p.pathway())),
            new Slice("Route: with diagnostics", p -> EdInputs.WITH_DIAGNOSTICS.equals(p.pathway())),
            new Slice("Route: X-ray only", p -> EdInputs.XRAY_ONLY.equals(p.pathway())),
            new Slice("Priority levels 1–2", p -> p.level() <= 2),
            new Slice("Priority level 3", p -> p.level() == 3),
            new Slice("Priority levels 4–5", p -> p.level() >= 4));

    private record Metric(String name, Function<PatientRecord, Integer> value) {
    }

    private static final List<Metric> METRICS = List.of(
            new Metric("ED length of stay (completed visits)", p -> p.completed() ? p.lengthOfStay() : null),
            new Metric("Arrival to first clinician", p -> p.firstClinicianMinute() == null ? null : p.firstClinicianMinute() - p.arrivalMinute()),
            new Metric("Arrival to triage", p -> p.triageStartMinute() == null ? null : p.triageStartMinute() - p.arrivalMinute()));

    public static List<String> problems(Request r) {
        List<String> p = new ArrayList<>();
        if (r.seeds() == null || r.seeds().isEmpty() || r.seeds().size() > MAX_SEEDS) p.add("give 1–" + MAX_SEEDS + " seeds");
        if (r.trafficLevels() == null || r.trafficLevels().isEmpty() || r.trafficLevels().size() > MAX_TRAFFIC_LEVELS) {
            p.add("give 1–" + MAX_TRAFFIC_LEVELS + " traffic levels");
        } else if (r.trafficLevels().stream().anyMatch(t -> t == null || t < 0.5 || t > 3.0)) {
            p.add("traffic levels must be between 0.5 and 3.0");
        }
        if (r.baseline() == null || r.candidate() == null) p.add("give a baseline and a candidate policy");
        else if (r.baseline().equals(r.candidate())) p.add("the baseline and candidate policies are the same");
        return p;
    }

    public static Result run(EdConfig config, Request request) {
        return run(config, request, EdRules.defaults(config), EdRules.defaults(config));
    }

    /** As {@link #run(EdConfig, Request)}, with the AI engine's rules for each side (a rule change is tested this way). */
    public static Result run(EdConfig config, Request request, EdRules baselineRules, EdRules candidateRules) {
        List<Run> runs = new ArrayList<>();
        List<Scenario> scenarios = new ArrayList<>();
        List<String> worse = new ArrayList<>();
        for (double traffic : request.trafficLevels()) {
            List<RunRecords> base = new ArrayList<>();
            List<RunRecords> cand = new ArrayList<>();
            List<EdSimulator> baseSims = new ArrayList<>();
            List<EdSimulator> candSims = new ArrayList<>();
            boolean identical = true;
            int minArrivals = Integer.MAX_VALUE, maxArrivals = 0;
            for (long seed : request.seeds()) {
                EdInputs inputs = EdInputs.generate(config, seed, traffic);
                EdSimulator a = new EdSimulator(config, inputs, request.baseline(), baselineRules).runToEnd();
                EdSimulator b = new EdSimulator(config, inputs, request.candidate(), candidateRules).runToEnd();
                identical &= a.inputs() == b.inputs() && sameArrivals(a.records(), b.records());
                minArrivals = Math.min(minArrivals, inputs.patients().size());
                maxArrivals = Math.max(maxArrivals, inputs.patients().size());
                runs.add(new Run(traffic, seed, request.baseline(), a));
                runs.add(new Run(traffic, seed, request.candidate(), b));
                base.add(a.records());
                cand.add(b.records());
                baseSims.add(a);
                candSims.add(b);
            }
            List<SliceResult> slices = new ArrayList<>();
            List<PairedResult> paired = new ArrayList<>();
            String label = label(traffic);
            for (Metric metric : METRICS) {
                for (Slice slice : SLICES) {
                    EdMetrics.Stat a = EdMetrics.Stat.of(values(base, slice, metric));
                    EdMetrics.Stat b = EdMetrics.Stat.of(values(cand, slice, metric));
                    Double delta = a.median() == null || b.median() == null ? null : b.median() - a.median();
                    String verdict = delta == null ? "insufficient data" : delta < 0 ? "better" : delta > 0 ? "worse" : "no change";
                    slices.add(new SliceResult(slice.name(), metric.name(), a, b, delta, verdict));
                    if ("worse".equals(verdict)) {
                        worse.add("%s traffic %.1f× · %s · %s: median %+.1f min (n %d → %d)".formatted(label, traffic,
                                slice.name(), metric.name(), delta, a.n(), b.n()));
                    }
                }
                for (Slice slice : SLICES) paired.add(paired(base, cand, slice, metric));
            }
            ArmSummary baseArm = arm(config, base, baseSims);
            ArmSummary candArm = arm(config, cand, candSims);
            // Medians can improve while more patients leave or miss a target: report those too.
            if (candArm.counts().walkedOut() > baseArm.counts().walkedOut()) {
                worse.add("%s traffic %.1f× · walkouts: %s → %s".formatted(label, traffic, baseArm.walkoutRate(), candArm.walkoutRate()));
            }
            for (int i = 0; i < baseArm.targets().size(); i++) {
                EdMetrics.TargetCheck x = baseArm.targets().get(i), y = candArm.targets().get(i);
                if (y.denominator() > 0 && x.denominator() > 0
                        && (double) y.violations() / y.denominator() > (double) x.violations() / x.denominator()) {
                    worse.add("%s traffic %.1f× · synthetic target %s > %d min: %d of %d → %d of %d".formatted(label, traffic,
                            x.name(), x.syntheticMinutes(), x.violations(), x.denominator(), y.violations(), y.denominator()));
                }
            }
            scenarios.add(new Scenario(traffic, label, minArrivals, maxArrivals, identical, baseArm, candArm, slices, paired));
        }
        return new Result(new Report(config.version(), config.hash(), request.seeds(), request.trafficLevels(),
                request.baseline(), request.candidate(), scenarios, worse, limitations()), runs);
    }

    static String label(double traffic) {
        return traffic <= 1.1 ? "Normal" : traffic < 1.3 ? "Busy" : traffic < 1.6 ? "Congested" : "Heavy";
    }

    private static boolean sameArrivals(RunRecords a, RunRecords b) {
        if (a.patients().size() != b.patients().size()) return false;
        for (int i = 0; i < a.patients().size(); i++) {
            PatientRecord x = a.patients().get(i), y = b.patients().get(i);
            if (!x.patientId().equals(y.patientId()) || x.arrivalMinute() != y.arrivalMinute() || x.level() != y.level()
                    || !x.pathway().equals(y.pathway())) return false;
        }
        return true;
    }

    private static List<Integer> values(List<RunRecords> runs, Slice slice, Metric metric) {
        List<Integer> values = new ArrayList<>();
        for (RunRecords r : runs) {
            for (PatientRecord p : r.patients()) {
                if (!slice.test().test(p)) continue;
                Integer v = metric.value().apply(p);
                if (v != null) values.add(v);
            }
        }
        return values;
    }

    private static PairedResult paired(List<RunRecords> base, List<RunRecords> cand, Slice slice, Metric metric) {
        List<Integer> diffs = new ArrayList<>();
        int improved = 0, worsened = 0, unchanged = 0;
        for (int i = 0; i < base.size(); i++) {
            Map<String, PatientRecord> candidate = new HashMap<>();
            cand.get(i).patients().forEach(p -> candidate.put(p.patientId(), p));
            for (PatientRecord a : base.get(i).patients()) {
                if (!slice.test().test(a)) continue;
                PatientRecord b = candidate.get(a.patientId());
                Integer va = metric.value().apply(a);
                Integer vb = b == null ? null : metric.value().apply(b);
                if (va == null || vb == null) continue;
                int d = vb - va;
                diffs.add(d);
                if (d < 0) improved++;
                else if (d > 0) worsened++;
                else unchanged++;
            }
        }
        EdMetrics.Stat s = EdMetrics.Stat.of(diffs);
        return new PairedResult(slice.name(), metric.name(), diffs.size(), s.median(), improved, worsened, unchanged);
    }

    private static ArmSummary arm(EdConfig config, List<RunRecords> runs, List<EdSimulator> sims) {
        int arrived = 0, completed = 0, discharged = 0, admitted = 0, walked = 0, inProgress = 0, actions = 0;
        Map<String, int[]> targets = new java.util.LinkedHashMap<>();
        for (int i = 0; i < runs.size(); i++) {
            EdMetrics.RunMetrics m = EdMetrics.of(config, runs.get(i), sims.get(i).now());
            arrived += m.counts().arrived();
            completed += m.counts().completed();
            discharged += m.counts().discharged();
            admitted += m.counts().admitted();
            walked += m.counts().walkedOut();
            inProgress += m.counts().inProgress();
            actions += (int) runs.get(i).events().stream().filter(e -> e.type().equals("ACTION_EXECUTED")).count();
            for (EdMetrics.TargetCheck t : m.targets()) {
                int[] acc = targets.computeIfAbsent(t.name() + "\u0000" + t.syntheticMinutes() + "\u0000" + t.basis(), k -> new int[2]);
                acc[0] += t.violations();
                acc[1] += t.denominator();
            }
        }
        List<EdMetrics.TargetCheck> targetChecks = targets.entrySet().stream().map(e -> {
            String[] k = e.getKey().split("\u0000");
            return new EdMetrics.TargetCheck(k[0], Integer.parseInt(k[1]), e.getValue()[0], e.getValue()[1], k[2]);
        }).toList();
        String rate = arrived == 0 ? "0 of 0" : "%d of %d (%.1f%%)".formatted(walked, arrived, 100.0 * walked / arrived);
        return new ArmSummary(runs.size(), new EdMetrics.Counts(arrived, completed, discharged, admitted, walked, inProgress),
                rate, runs.isEmpty() ? 0 : Math.round(10.0 * completed / runs.size()) / 10.0, targetChecks, actions);
    }

    private static List<String> limitations() {
        return List.of(
                "Synthetic model: every arrival rate, duration, capacity and target is a demonstration value, not data from a hospital. Results say nothing about a real ED.",
                "Policies can change who walks out, so the completed-visit populations of the two arms can differ, the paired rows compare only patients who completed under both.",
                "Medians and p90s are descriptive. No significance test is applied, with few seeds a difference can be noise.",
                "Priority is strict by synthetic level, there is no ageing, so low levels can wait long under congestion.",
                "Exam bays are held only during assessments, not for the whole stay, the return trip from imaging is inside the X-ray time.",
                "One configuration only, results depend on it and on the seeds listed.");
    }
}
