package com.clinicagent.clinic.simulation;

import com.clinicagent.clinic.model.DepartmentStatus;
import com.clinicagent.clinic.model.Urgency;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;
import java.util.random.RandomGenerator;

/**
 * The simulation's assumptions in one place, so they are easy to tune and to describe in the
 * book. Operational only: no medical logic. All randomness comes from the run's seeded generator.
 *
 * <p>Tuning: off-peak, arrivals stay below what each department can treat; around the late
 * morning peak they exceed it, so queues, overloads and walkouts appear on their own and recede
 * in the evening. Medication use depletes stock within the first simulated day.
 */
public final class ClinicModel {

    private ClinicModel() {
    }

    /** Time zone of the simulated clock: the clinic is in Israel. */
    public static final ZoneId ZONE = ZoneId.of("Asia/Jerusalem");

    /** Highest simulation speed: 60 simulated minutes per real minute. 1 is real time. */
    public static final double MAX_SPEED = 60.0;

    /**
     * Arrivals on a regular day (traffic 1×), by department name. Based on Rambam Health Care
     * Campus, Haifa, 2022: 106,641 adult emergency patients (≈292 a day) and 29,550 pediatric
     * emergency visits (≈81 a day). Pediatrics takes the pediatric figure; the adult figure is
     * split across General Medicine, Orthopedics and Emergency in the clinic's 3 : 2 : 3 mix.
     * Rambam's own per-department split is not published.
     */
    static final Map<String, Double> DAILY_ARRIVALS = Map.of(
            "General Medicine", 110.0,
            "Pediatrics", 81.0,
            "Orthopedics", 72.0,
            "Emergency", 110.0);
    static final double DEFAULT_DAILY_ARRIVALS = 80.0;

    /** Highest traffic multiplier the dashboard and API accept. */
    public static final double MAX_TRAFFIC = 6.0;

    /** Base arrivals per simulated minute for a department, averaged over the day. */
    public static double arrivalsPerMinute(String department) {
        return DAILY_ARRIVALS.getOrDefault(department, DEFAULT_DAILY_ARRIVALS) / 1440.0;
    }

    /** Arrival load by hour of day: 1.75× at the 11:00 peak, 0.25× at 23:00. */
    public static double hourlyLoad(double hourOfDay) {
        return 1.0 + 0.75 * Math.cos(2 * Math.PI * (hourOfDay - 11) / 24);
    }

    /** Hour of day, with fraction, of a simulated instant on the clinic's clock. */
    public static double hourOfDay(Instant simTime) {
        LocalTime t = simTime.atZone(ZONE).toLocalTime();
        return t.getHour() + t.getMinute() / 60.0;
    }

    private static final DateTimeFormatter CLOCK = DateTimeFormatter.ofPattern("HH:mm");

    /** A simulated instant as HH:mm on the clinic's clock. */
    public static String clock(Instant simTime) {
        return simTime.atZone(ZONE).format(CLOCK);
    }

    /**
     * Expected regular arrivals in one tick for a department.
     *
     * @param volume scenario volume for the department times the run's traffic multiplier
     */
    public static double expectedArrivals(String department, double volume, Instant tickStart, int minutesPerTick) {
        return arrivalsPerMinute(department) * volume * hourlyLoad(hourOfDay(tickStart)) * minutesPerTick;
    }

    /**
     * Arrival multiplier at the height of a mass-casualty event, by department: the injured go to
     * Emergency and Orthopedics. An assumption shaped by the October 2023 reports of emergency
     * departments overwhelmed for hours.
     */
    static final Map<String, Double> MASS_CASUALTY_PEAK = Map.of(
            "Emergency", 6.0,
            "Orthopedics", 4.0,
            "General Medicine", 2.0,
            "Pediatrics", 1.5);

    /**
     * Extra arrivals in one tick from a mass-casualty event, on top of regular traffic. They do not
     * follow the time of day and the traffic bar does not scale them.
     *
     * @param intensity 0 outside an event, 1 at its height
     */
    public static double expectedMassCasualtyArrivals(String department, double intensity, int minutesPerTick) {
        if (intensity <= 0) return 0;
        double peak = MASS_CASUALTY_PEAK.getOrDefault(department, 1.0);
        return arrivalsPerMinute(department) * (peak - 1.0) * intensity * minutesPerTick;
    }

    /** Poisson-distributed count with the given mean (Knuth's method; means here are small). */
    public static int poisson(double mean, RandomGenerator random) {
        double limit = Math.exp(-mean);
        double product = random.nextDouble();
        int count = 0;
        while (product > limit) {
            count++;
            product *= random.nextDouble();
        }
        return count;
    }

    /** Urgency drawn from a mix (for a regular day: 50 % LOW, 35 % MEDIUM, 15 % HIGH). */
    public static Urgency urgency(RandomGenerator random, SimulationScenario.UrgencyMix mix) {
        double r = random.nextDouble();
        return r < mix.low() ? Urgency.LOW : r < mix.low() + mix.medium() ? Urgency.MEDIUM : Urgency.HIGH;
    }

    /** Treatment length: LOW 10–20 min, MEDIUM 15–30 min, HIGH 25–50 min. */
    public static Duration treatmentDuration(Urgency urgency, RandomGenerator random) {
        int minutes = switch (urgency) {
            case LOW -> random.nextInt(10, 21);
            case MEDIUM -> random.nextInt(15, 31);
            case HIGH -> random.nextInt(25, 51);
        };
        return Duration.ofMinutes(minutes);
    }

    /** Treatment length scaled by a scenario factor (1.0 leaves it unchanged). */
    public static Duration treatmentDuration(Urgency urgency, double factor, RandomGenerator random) {
        Duration base = treatmentDuration(urgency, random);
        return factor == 1.0 ? base : Duration.ofSeconds(Math.round(base.toSeconds() * factor));
    }

    /** Relative use of each medication by name; heavier for common drugs. */
    static final Map<String, Double> MEDICATION_WEIGHTS = Map.of(
            "Paracetamol 500mg", 0.30,
            "Ibuprofen 400mg", 0.22,
            "Amoxicillin 500mg", 0.12,
            "Saline 0.9% 500ml", 0.12,
            "Adrenaline 1mg", 0.04,
            "Insulin (rapid)", 0.06,
            "Salbutamol inhaler", 0.07,
            "Ondansetron 4mg", 0.07);
    static final double DEFAULT_MEDICATION_WEIGHT = 0.05;

    /** 85 % of treatments use medication: 1–2 different drugs, 1–3 units each. */
    public static int medicationsUsed(RandomGenerator random) {
        return random.nextDouble() < 0.85 ? random.nextInt(1, 3) : 0;
    }

    public static int unitsUsed(RandomGenerator random) {
        return random.nextInt(1, 4);
    }

    public static double medicationWeight(String name) {
        return MEDICATION_WEIGHTS.getOrDefault(name, DEFAULT_MEDICATION_WEIGHT);
    }

    /** Longest wait (minutes) that makes a department CRITICAL whatever its queue. */
    public static final double CRITICAL_WAIT_MIN = 45;
    /** With every room taken, longest wait that makes a department OVERLOADED. */
    public static final double OVERLOADED_WAIT_MIN = 25;
    /** With every room taken, longest wait that makes a department WARNING. */
    public static final double WARNING_WAIT_MIN = 15;

    /**
     * Department status from its queue and from room pressure. Patients give up after 15–30
     * minutes, so a short queue can still be a crisis: the pressure rules catch full rooms with
     * long waits even when the queue never reaches its thresholds.
     * <ul>
     *   <li>CRITICAL: queue at max, or someone has waited {@value #CRITICAL_WAIT_MIN} min;</li>
     *   <li>OVERLOADED: queue at the overload threshold, or no free room and the longest wait
     *       is {@value #OVERLOADED_WAIT_MIN} min;</li>
     *   <li>WARNING: queue at the warning threshold, or no free room and the longest wait is
     *       {@value #WARNING_WAIT_MIN} min;</li>
     *   <li>otherwise NORMAL.</li>
     * </ul>
     */
    public static DepartmentStatus statusFor(int waiting, double maxWaitMinutes, boolean freeRoom,
                                             int warningThreshold, int overloadThreshold, int maxQueue) {
        if (waiting >= maxQueue || maxWaitMinutes >= CRITICAL_WAIT_MIN) return DepartmentStatus.CRITICAL;
        if (waiting >= overloadThreshold || (!freeRoom && maxWaitMinutes >= OVERLOADED_WAIT_MIN)) {
            return DepartmentStatus.OVERLOADED;
        }
        if (waiting >= warningThreshold || (!freeRoom && maxWaitMinutes >= WARNING_WAIT_MIN)) {
            return DepartmentStatus.WARNING;
        }
        return DepartmentStatus.NORMAL;
    }
}
