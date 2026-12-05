package com.clinicagent.clinic.simulation;

import java.util.Map;

/**
 * Starting conditions and traffic pattern for a run. Each scenario resets the clinic to its
 * initial state first, then applies its own changes. How busy the day is overall is the run's
 * traffic multiplier (1×–6×), set at start and changeable while the run is going; a scenario only
 * shapes the traffic (per-department volume, urgency mix, mass-casualty events).
 *
 * <p>The War and COVID factors come from published Israeli emergency-department studies (sources
 * in README.md, "Simulation data"). Where no number was published, the value is an assumption and
 * says so.
 */
public enum SimulationScenario {

    /** A regular day at the Rambam-based arrival rates. */
    NORMAL(1.0, false, false, Map.of(), UrgencyMix.REGULAR, 1.0, false),

    /** One doctor per department is off for the whole run. */
    STAFF_SHORTAGE(1.0, true, false, Map.of(), UrgencyMix.REGULAR, 1.0, false),

    /** Every medication starts just above its threshold, so shortages come within hours. */
    MEDICATION_SHORTAGE(1.0, false, true, Map.of(), UrgencyMix.REGULAR, 1.0, false),

    /** Both shortages at once, starting at 4× traffic. The clinic collapses. */
    DISASTER(4.0, true, true, Map.of(), UrgencyMix.REGULAR, 1.0, false),

    /**
     * Wartime, as measured in Israel since October 2023: fewer visits overall (adults −13.5 %,
     * children −19.5 % at a Gaza-border hospital; Clalit −12 % general, −30 % pediatric in the
     * first month), a larger share of serious cases (levels 1–3 up, level 5 down), and
     * mass-casualty events that flood Emergency and Orthopedics for an hour or two.
     */
    WAR(1.0, false, false,
            Map.of("General Medicine", 0.865, "Orthopedics", 0.865, "Emergency", 0.865, "Pediatrics", 0.805),
            new UrgencyMix(0.40, 0.38), 1.0, true),

    /**
     * COVID-19 lockdown, as measured in Israel in 2020: Sheba ED visits −18.5 % (March–October),
     * Shaare Zedek pediatric ED −45 % (March–April), fewer injuries. Assumptions, not measured:
     * one doctor per department in isolation, treatments 30 % longer (protective equipment and
     * cleaning between patients), and a mix shifted to urgent cases because mild ones stay home.
     */
    COVID(1.0, true, false,
            Map.of("General Medicine", 0.815, "Emergency", 0.815, "Orthopedics", 0.70, "Pediatrics", 0.55),
            new UrgencyMix(0.40, 0.40), 1.3, false);

    private final double defaultTraffic;
    private final boolean oneDoctorOffPerDepartment;
    private final boolean lowMedicationStock;
    private final Map<String, Double> volumeByDepartment;
    private final UrgencyMix urgencyMix;
    private final double treatmentTimeFactor;
    private final boolean massCasualtyEvents;

    SimulationScenario(double defaultTraffic, boolean oneDoctorOffPerDepartment, boolean lowMedicationStock,
                       Map<String, Double> volumeByDepartment, UrgencyMix urgencyMix, double treatmentTimeFactor,
                       boolean massCasualtyEvents) {
        this.defaultTraffic = defaultTraffic;
        this.oneDoctorOffPerDepartment = oneDoctorOffPerDepartment;
        this.lowMedicationStock = lowMedicationStock;
        this.volumeByDepartment = volumeByDepartment;
        this.urgencyMix = urgencyMix;
        this.treatmentTimeFactor = treatmentTimeFactor;
        this.massCasualtyEvents = massCasualtyEvents;
    }

    /** Traffic multiplier a run of this scenario starts with when the request names none. */
    public double defaultTraffic() {
        return defaultTraffic;
    }

    public boolean oneDoctorOffPerDepartment() {
        return oneDoctorOffPerDepartment;
    }

    public boolean lowMedicationStock() {
        return lowMedicationStock;
    }

    /** This scenario's share of a regular day's arrivals for a department (1.0 = regular). */
    public double volume(String department) {
        return volumeByDepartment.getOrDefault(department, 1.0);
    }

    public UrgencyMix urgencyMix() {
        return urgencyMix;
    }

    public double treatmentTimeFactor() {
        return treatmentTimeFactor;
    }

    /** Whether mass-casualty events happen by themselves during the run. */
    public boolean massCasualtyEvents() {
        return massCasualtyEvents;
    }

    /** Share of LOW and MEDIUM arrivals; the rest are HIGH. */
    public record UrgencyMix(double low, double medium) {
        /** 50 % LOW, 35 % MEDIUM, 15 % HIGH. */
        public static final UrgencyMix REGULAR = new UrgencyMix(0.50, 0.35);
        /** Mass-casualty patients: 10 % LOW, 30 % MEDIUM, 60 % HIGH (assumption). */
        public static final UrgencyMix MASS_CASUALTY = new UrgencyMix(0.10, 0.30);

        public double high() {
            return 1.0 - low - medium;
        }
    }
}
