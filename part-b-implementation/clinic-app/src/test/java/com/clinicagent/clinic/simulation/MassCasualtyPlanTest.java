package com.clinicagent.clinic.simulation;

import org.junit.jupiter.api.Test;

import java.util.stream.LongStream;

import static org.assertj.core.api.Assertions.assertThat;

class MassCasualtyPlanTest {

    @Test
    void anEventRampsUpHoldsAndEasesOff() {
        MassCasualtyPlan plan = MassCasualtyPlan.forRun(SimulationScenario.NORMAL, 1);
        MassCasualtyPlan.Event event = plan.trigger(100);

        assertThat(plan.intensity(99)).isZero();
        assertThat(plan.intensity(100)).isBetween(0.0, 0.1);
        assertThat(plan.intensity(115)).isEqualTo(1.0);
        assertThat(plan.intensity(event.holdUntil() - 1)).isEqualTo(1.0);
        assertThat(plan.intensity(event.holdUntil() + 20)).isBetween(0.4, 0.6);
        assertThat(plan.intensity(event.end())).isZero();
        assertThat(event.end()).isEqualTo(100 + 15 + 90 + 45);
    }

    @Test
    void warPlansOneOrTwoEventsADayFromTheSeedAndOtherScenariosNone() {
        assertThat(daysWithEvents(MassCasualtyPlan.forRun(SimulationScenario.NORMAL, 7), 7)).isZero();

        MassCasualtyPlan war = MassCasualtyPlan.forRun(SimulationScenario.WAR, 7);
        assertThat(daysWithEvents(war, 7)).isEqualTo(7);
        assertThat(war.intensity(0)).as("the event comes a few minutes after the start").isZero();
        MassCasualtyPlan afterWarmUp = MassCasualtyPlan.forRun(SimulationScenario.WAR, 7, 120);
        assertThat(LongStream.range(0, 120).allMatch(m -> afterWarmUp.intensity(m) == 0)).as("none during the warm-up").isTrue();
        assertThat(afterWarmUp.activeAt(120 + 45)).as("a war run opens with a mass-casualty event").isPresent();

        MassCasualtyPlan again = MassCasualtyPlan.forRun(SimulationScenario.WAR, 7);
        assertThat(LongStream.range(0, 7 * 1440).allMatch(m -> war.intensity(m) == again.intensity(m)))
                .as("same seed, same events").isTrue();
    }

    private static long daysWithEvents(MassCasualtyPlan plan, int days) {
        return LongStream.range(0, days)
                .filter(day -> LongStream.range(day * 1440, (day + 1) * 1440).anyMatch(m -> plan.intensity(m) > 0))
                .count();
    }
}
