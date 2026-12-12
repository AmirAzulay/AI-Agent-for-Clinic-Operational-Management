package com.clinicagent.clinic.simulation;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Optional;
import java.util.Random;

/**
 * Mass-casualty events of one run, in simulated minutes since the run started. In a scenario with
 * {@link SimulationScenario#massCasualtyEvents()} the first event starts 10–30 minutes after the
 * run becomes visible (a war run opens with the sirens), then one or two more happen each
 * simulated day, at times drawn from the run's seed (a generator of its own, so the plan never shifts the run's
 * other random draws). The clinic manager can also trigger one at any time.
 *
 * <p>An event ramps up over {@value #RAMP_MIN} minutes, holds its height for 60–120 minutes and
 * eases off over {@value #EASE_MIN} minutes. Not thread-safe: the engine calls it under its lock.
 */
public final class MassCasualtyPlan {

    static final int RAMP_MIN = 15;
    static final int EASE_MIN = 45;
    static final int MANUAL_HOLD_MIN = 90;

    private final boolean automatic;
    private final long visibleStart;
    private final Random schedule;
    private final List<Event> events = new ArrayList<>();
    private long plannedThroughDay = -1;

    private MassCasualtyPlan(boolean automatic, long seed, long visibleStart) {
        this.automatic = automatic;
        this.visibleStart = visibleStart;
        this.schedule = new Random(seed ^ 0x5DEECE66DL);
    }

    /** @param visibleStart minute the run becomes visible, after its warm-up (0 without one) */
    public static MassCasualtyPlan forRun(SimulationScenario scenario, long seed, long visibleStart) {
        return new MassCasualtyPlan(scenario.massCasualtyEvents(), seed, visibleStart);
    }

    public static MassCasualtyPlan forRun(SimulationScenario scenario, long seed) {
        return forRun(scenario, seed, 0);
    }

    /** One event: arrivals rise from {@code start}, hold from start + ramp to {@code holdUntil}, end at holdUntil + ease. */
    public record Event(long start, long holdUntil, boolean manual) {
        public long end() {
            return holdUntil + EASE_MIN;
        }

        double intensity(long minute) {
            if (minute < start || minute >= end()) return 0;
            if (minute < start + RAMP_MIN) return (minute - start + 1) / (double) RAMP_MIN;
            if (minute < holdUntil) return 1;
            return (end() - minute) / (double) EASE_MIN;
        }
    }

    /** 0 outside any event, up to 1 at an event's height. Overlapping events do not add up. */
    public double intensity(long minute) {
        planThrough(minute);
        return events.stream().mapToDouble(e -> e.intensity(minute)).max().orElse(0);
    }

    /** The event going on at {@code minute}, if any (the one that ends last). */
    public Optional<Event> activeAt(long minute) {
        planThrough(minute);
        return events.stream().filter(e -> e.intensity(minute) > 0).max(Comparator.comparingLong(Event::end));
    }

    private void add(long start) {
        long hold = 60 + schedule.nextInt(0, 61);
        events.add(new Event(start, start + RAMP_MIN + hold, false));
    }

    /** Starts an event now, whatever the scenario. */
    public Event trigger(long minute) {
        Event event = new Event(minute, minute + RAMP_MIN + MANUAL_HOLD_MIN, true);
        events.add(event);
        return event;
    }

    /** Draws the automatic events of every simulated day up to the one containing {@code minute}. */
    private void planThrough(long minute) {
        if (!automatic) return;
        long day = Math.max(0, minute - visibleStart) / 1440;
        while (plannedThroughDay < day) {
            plannedThroughDay++;
            long dayStart = visibleStart + plannedThroughDay * 1440;
            if (plannedThroughDay == 0) {
                add(dayStart + 10 + schedule.nextInt(0, 21));
            }
            int count = schedule.nextDouble() < 0.5 ? 1 : 2;
            for (int i = 0; i < count; i++) {
                // Four hours or more into the day, so the clinic can recover from the opening event first.
                add(dayStart + 240 + schedule.nextInt(0, 1440 - 240));
            }
        }
    }
}
