package com.clinicagent.clinic.ed;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * The AI engine's rules as settings (the AI-improved day's fixed rules). Defaults come from the ED config; the
 * AI agent, as rule designer, may propose changing one setting at a time, the app tests the change on many days
 * with no model calls, and a manager approves it before it applies. Each setting has a safe range.
 */
public record EdRules(int xrayQueueTrigger, double nearWalkoutShare, int pageQueueTrigger, int pageWaitMinutes,
                      int escalateAfterMinutes, boolean dischargeFirst) {

    /** One adjustable rule setting: its key, plain label, what it does, and its allowed range. */
    public record Knob(String key, String label, String rule, String description, double min, double max, double step) {
    }

    public static final List<Knob> KNOBS = List.of(
            new Knob("xrayQueueTrigger", "X-ray room 2 opens at this X-ray queue", "Open X-ray room 2",
                    "The standby X-ray room opens when this many patients wait for an X-ray.", 2, 6, 1),
            new Knob("nearWalkoutShare", "Seen sooner after this share of their patience", "See near-walk-outs sooner",
                    "A level 3-5 patient who has waited this share of their shortest patience is seen before less urgent "
                            + "waits (never before levels 1-2).", 0.4, 0.9, 0.05),
            new Knob("pageQueueTrigger", "Page an on-call doctor at this doctor queue", "Page on-call doctors",
                    "An on-call doctor is paged when this many patients wait for a first doctor.", 2, 8, 1),
            new Knob("pageWaitMinutes", "Or when someone waited this long for a doctor (min)", "Page on-call doctors",
                    "An on-call doctor is also paged when anyone has waited this long for a first doctor.", 15, 90, 5),
            new Knob("escalateAfterMinutes", "Page the second doctor this long after the first arrived (min)",
                    "Page on-call doctors", "If the doctor queue is still long this long after the first on-call doctor "
                    + "arrived, the second is paged.", 20, 120, 10),
            new Knob("dischargeFirst", "Discharges first when they are the longest nursing queue (0 = off, 1 = on)",
                    "Discharges first", "When more patients wait for discharge than for any other nursing work, a free "
                    + "nurse discharges first (still never before levels 1-2).", 0, 1, 1));

    public static EdRules defaults(EdConfig config) {
        EdConfig.OnCall oc = config.onCall();
        return new EdRules(config.advisor() == null ? 3 : config.advisor().queueTrigger(), 0.7,
                oc == null ? 4 : oc.queueTrigger(), oc == null ? 45 : oc.waitTriggerMinutes(),
                oc == null ? 60 : oc.escalateAfterMinutes(), false);
    }

    public static Optional<Knob> knob(String key) {
        return KNOBS.stream().filter(k -> k.key().equals(key)).findFirst();
    }

    /** Why this value is not allowed for this setting, or empty if it is. */
    public static Optional<String> check(String key, Double value) {
        Optional<Knob> k = knob(key);
        if (k.isEmpty()) return Optional.of("no rule setting " + key + " (allowed: " + KNOBS.stream().map(Knob::key).toList() + ")");
        if (value == null || value.isNaN()) return Optional.of("a value is needed for " + key);
        if (value < k.get().min() || value > k.get().max())
            return Optional.of("%s must be between %s and %s".formatted(key, fmt(k.get().min()), fmt(k.get().max())));
        return Optional.empty();
    }

    public double get(String key) {
        return switch (key) {
            case "xrayQueueTrigger" -> xrayQueueTrigger;
            case "nearWalkoutShare" -> nearWalkoutShare;
            case "pageQueueTrigger" -> pageQueueTrigger;
            case "pageWaitMinutes" -> pageWaitMinutes;
            case "escalateAfterMinutes" -> escalateAfterMinutes;
            case "dischargeFirst" -> dischargeFirst ? 1 : 0;
            default -> throw new IllegalArgumentException("no rule setting " + key);
        };
    }

    /** These rules with one setting changed (the value is assumed checked). */
    public EdRules with(String key, double v) {
        int i = (int) Math.round(v);
        return switch (key) {
            case "xrayQueueTrigger" -> new EdRules(i, nearWalkoutShare, pageQueueTrigger, pageWaitMinutes, escalateAfterMinutes, dischargeFirst);
            case "nearWalkoutShare" -> new EdRules(xrayQueueTrigger, Math.round(v * 100) / 100.0, pageQueueTrigger, pageWaitMinutes,
                    escalateAfterMinutes, dischargeFirst);
            case "pageQueueTrigger" -> new EdRules(xrayQueueTrigger, nearWalkoutShare, i, pageWaitMinutes, escalateAfterMinutes, dischargeFirst);
            case "pageWaitMinutes" -> new EdRules(xrayQueueTrigger, nearWalkoutShare, pageQueueTrigger, i, escalateAfterMinutes, dischargeFirst);
            case "escalateAfterMinutes" -> new EdRules(xrayQueueTrigger, nearWalkoutShare, pageQueueTrigger, pageWaitMinutes, i, dischargeFirst);
            case "dischargeFirst" -> new EdRules(xrayQueueTrigger, nearWalkoutShare, pageQueueTrigger, pageWaitMinutes, escalateAfterMinutes, i == 1);
            default -> throw new IllegalArgumentException("no rule setting " + key);
        };
    }

    /** Every setting with its current value, in the order of {@link #KNOBS}. */
    public Map<String, Double> values() {
        Map<String, Double> m = new LinkedHashMap<>();
        for (Knob k : KNOBS) m.put(k.key(), get(k.key()));
        return m;
    }

    static String fmt(double v) {
        return v == Math.rint(v) ? String.valueOf((long) v) : String.valueOf(v);
    }
}
