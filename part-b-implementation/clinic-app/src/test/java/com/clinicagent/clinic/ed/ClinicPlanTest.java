package com.clinicagent.clinic.ed;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import java.util.Map;
import java.util.Set;
import static org.assertj.core.api.Assertions.*;

class ClinicPlanTest {
    private final EdConfig base = EdConfig.loadClasspath("ed/ed-workflow.yml");

    @Test void pairedDaysShareInputsAndClonedSchedulesWithoutChangingDefaults() {
        var plan = new ClinicPlan(Map.of("MD-1",2,"EX-2",0,"RN-1",2,"XR-1",2),Set.of());
        var c = plan.apply(base);
        assertThat(ClinicPlan.parse(plan.json()).apply(base).hash()).isEqualTo(c.hash()).isNotEqualTo(base.hash());
        assertThat(c.staff()).hasSize(base.staff().size()+2);
        assertThat(c.stations()).extracting(EdConfig.Station::id).contains("XR-1-2").doesNotContain("EX-2");
        assertThat(c.availabilityChanges()).filteredOn(x->x.resource().equals("RN-1-2")).hasSize(2);
        var inputs = EdInputs.generate(c,42L,1.4);
        var a = new EdSimulator(c, inputs, EdSimulatorTest.SMART).runToEnd();
        var b = new EdSimulator(c, inputs, EdSimulatorTest.SMART).runToEnd();
        assertThat(a.inputs()).isEqualTo(b.inputs());
        assertThat(ClinicPlan.DEFAULT.apply(base)).isSameAs(base);
    }

    @Test void rejectedActionsStayBlockedEvenWhenInvokedDirectly() {
        var tools = Set.of("open_ed_station","page_on_call_doctor","route_ed_patient","keep_staff_on_stage");
        var sim = new EdSimulator(base, EdInputs.generate(base,42L,1), EdSimulatorTest.SMART);
        sim.restrictTools(tools);
        assertThat(sim.blockedAgentTools().keySet()).containsAll(tools);
        assertThat(sim.openStation("XR-2","AGENT","Test room opening").message()).contains("Disabled");
        assertThat(sim.pageOnCall("AGENT","Test paging doctor").message()).contains("Disabled");
        assertThat(sim.focusStaff("RN-1","TRIAGE",15,"AGENT","Test assignment").message()).contains("Disabled");
        assertThat(sim.routePatient("P1","LAB_DRAW","AGENT","Test routing").message()).contains("Disabled");
    }

    @Test void rejectInvalidTemplatesAndMissingCapacity() {
        for (var counts : java.util.List.of(Map.of("unknown",1),Map.of("MD-1",6),Map.of("XR-1",0),Map.of("CLK-1",0)))
            assertThatThrownBy(()->new ClinicPlan(counts,Set.of()).apply(base)).isInstanceOf(ResponseStatusException.class);
        assertThatThrownBy(()->new ClinicPlan(Map.of(),Set.of("unknown")).apply(base)).isInstanceOf(ResponseStatusException.class);
    }
}
