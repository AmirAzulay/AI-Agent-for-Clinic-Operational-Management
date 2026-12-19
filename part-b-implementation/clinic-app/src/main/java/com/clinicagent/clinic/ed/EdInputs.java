package com.clinicagent.clinic.ed;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.SplittableRandom;

/**
 * The exogenous inputs of an ED run: who arrives when, with which synthetic priority level, route,
 * disposition, patience and stage durations. Generated once, from the seed and the traffic level
 * alone, before the simulation starts. The policy under test never draws from this stream, so two
 * policies run on the same {@code EdInputs} see exactly the same patients (a paired comparison).
 *
 * <p>Every patient draws the same number of values in the same order whatever their route, so a
 * change in one patient's route never shifts the values of the patients after them.
 */
public record EdInputs(long seed, double traffic, String configHash, List<PatientInput> patients) {

    /**
     * @param minutes the duration of every stage in the catalogue for this patient (most are unused
     *                on a given route; drawing them all keeps the stream aligned)
     * @param patienceMinutes null = never walks out
     */
    public record PatientInput(String id, int arrivalMinute, int level, String pathway, String disposition,
                               Integer patienceMinutes, Map<String, Integer> minutes, String reason) {

        public PatientInput(String id, int arrivalMinute, int level, String pathway, String disposition,
                            Integer patienceMinutes, Map<String, Integer> minutes) {
            this(id, arrivalMinute, level, pathway, disposition, patienceMinutes, minutes, null);
        }
    }

    public static final String NO_DIAGNOSTICS = "NO_DIAGNOSTICS";
    public static final String WITH_DIAGNOSTICS = "WITH_DIAGNOSTICS";
    /** Injuries that need an X-ray but no blood test. */
    public static final String XRAY_ONLY = "XRAY_ONLY";

    public static EdInputs generate(EdConfig config, long seed, double traffic) {
        if (traffic <= 0) throw new IllegalArgumentException("traffic must be positive");
        SplittableRandom arrivalsStream = new SplittableRandom(seed);
        // A separate stream for patient attributes: the number of arrivals (which depends on traffic)
        // does not change the attributes each successive patient draws.
        SplittableRandom attributeStream = new SplittableRandom(seed ^ 0x5DEECE66DL);
        // And one for the reason for coming in, so adding reasons changes nothing else about a patient.
        SplittableRandom reasonStream = new SplittableRandom(seed ^ 0x2545F4914F6CDD1DL);
        List<PatientInput> patients = new ArrayList<>();
        for (int minute = 0; minute < config.clock().arrivalMinutes(); minute++) {
            double perMinute = config.arrivals().basePerHour() / 60.0
                    * config.arrivals().hourlyProfile().get(minute / 60) * traffic;
            int count = poisson(perMinute, arrivalsStream);
            for (int i = 0; i < count; i++) {
                PatientInput p = patient(config, String.valueOf(patients.size() + 1), minute, attributeStream);
                patients.add(withReason(config, p, reasonStream.nextDouble()));
            }
        }
        return new EdInputs(seed, traffic, config.hash(), List.copyOf(patients));
    }

    private static PatientInput patient(EdConfig config, String id, int arrivalMinute, SplittableRandom r) {
        double levelDraw = r.nextDouble();
        double routeDraw = r.nextDouble();
        double admitDraw = r.nextDouble();
        double patienceDraw = r.nextDouble();
        EdConfig.Level level = config.levels().getLast();
        double cumulative = 0;
        for (EdConfig.Level l : config.levels()) {
            cumulative += l.share();
            if (levelDraw < cumulative) {
                level = l;
                break;
            }
        }
        boolean diagnostics = routeDraw < level.diagnosticsShare();
        boolean xrayOnly = !diagnostics && routeDraw < level.diagnosticsShare() + level.xrayOnly();
        String disposition = diagnostics && admitDraw < level.admitShare() ? EdConfig.ADMIT : EdConfig.DISCHARGE;
        Integer patience = level.patienceMinutes() == null ? null
                : level.patienceMinutes().min()
                + (int) Math.floor(patienceDraw * (level.patienceMinutes().max() - level.patienceMinutes().min() + 1));
        Map<String, Integer> minutes = new LinkedHashMap<>();
        config.stages().forEach((code, def) ->
                minutes.put(code, def.minutes().min() + r.nextInt(def.minutes().max() - def.minutes().min() + 1)));
        return new PatientInput(id, arrivalMinute, level.level(),
                diagnostics ? WITH_DIAGNOSTICS : xrayOnly ? XRAY_ONLY : NO_DIAGNOSTICS,
                disposition, patience, Map.copyOf(minutes));
    }

    /** Picks one of the reasons listed for the patient's level and route (none if the config lists none). */
    private static PatientInput withReason(EdConfig config, PatientInput p, double draw) {
        List<EdConfig.Reason> fits = config.reasons().stream()
                .filter(r -> r.level() == p.level() && r.route().equals(p.pathway())).toList();
        if (fits.isEmpty()) return p;
        String reason = fits.get((int) Math.floor(draw * fits.size())).text();
        return new PatientInput(p.id(), p.arrivalMinute(), p.level(), p.pathway(), p.disposition(), p.patienceMinutes(),
                p.minutes(), reason);
    }

    /** Poisson-distributed count (Knuth); means here are well below 1 per minute. */
    static int poisson(double mean, SplittableRandom random) {
        double limit = Math.exp(-mean);
        double product = random.nextDouble();
        int count = 0;
        while (product > limit) {
            count++;
            product *= random.nextDouble();
        }
        return count;
    }
}
