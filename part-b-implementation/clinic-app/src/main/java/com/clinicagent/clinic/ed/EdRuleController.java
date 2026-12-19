package com.clinicagent.clinic.ed;

import com.clinicagent.clinic.agent.EdAgentLoop;
import io.swagger.v3.oas.annotations.tags.Tag;
import jakarta.validation.Valid;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import org.springframework.http.HttpStatus;
import org.springframework.security.access.prepost.PreAuthorize;
import org.springframework.security.core.Authentication;
import org.springframework.validation.annotation.Validated;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;

/**
 * The AI engine's rules: what they are now, and changes to them. A change is proposed by the AI agent (the rule
 * designer, reading a finished day) or by a manager, tested at once on many days with no model calls, and applies
 * only once a manager approves it.
 */
@RestController
@RequestMapping("/api/ed/rules")
@Validated
@Tag(name = "ED rules", description = "The AI engine's rules and tested changes to them")
public class EdRuleController {

    private final EdRuleService rules;
    private final EdAgentLoop agent;
    private final EdService ed;

    public EdRuleController(EdRuleService rules, EdAgentLoop agent, EdService ed) {
        this.rules = rules;
        this.agent = agent;
        this.ed = ed;
    }

    public record RulesView(List<EdRuleService.RuleView> rules, List<EdRuleService.Proposal> proposals, int testDays,
                            List<Double> testTraffic, boolean designerAvailable, String designerUnavailableReason,
                            String model, Long lastAiDay) {
    }

    @GetMapping
    public RulesView rules() {
        var why = agent.unavailableReason();
        return new RulesView(rules.rules(), rules.list(30), EdRuleService.DAYS, EdRuleService.TRAFFIC, why.isEmpty(),
                why.orElse(null), agent.model(), ed.lastFinishedAiDay().orElse(null));
    }

    public record ProposeRequest(@NotBlank String setting, @NotNull Double value, @NotBlank String why) {
    }

    /** A manager proposes a change by hand: tested the same way as the agent's. */
    @PostMapping("/proposals")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdRuleService.Proposal propose(@Valid @RequestBody ProposeRequest body, Authentication auth) {
        return rules.propose(body.setting(), body.value(), body.why(), auth.getName(), null);
    }

    public record DesignRequest(Long runId) {
    }

    /** The AI agent reads a finished AI-improved day and proposes one change; the app tests it. One model call or two. */
    @PostMapping("/design")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdAgentLoop.DesignResult design(@RequestBody(required = false) DesignRequest body, Authentication auth) {
        Long runId = body != null && body.runId() != null ? body.runId() : ed.lastFinishedAiDay().orElseThrow(() ->
                new ResponseStatusException(HttpStatus.CONFLICT, "No finished AI-improved day yet: play a day to the end first"));
        return agent.designRule(runId, auth.getName());
    }

    @PostMapping("/proposals/{id}/approve")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdRuleService.Proposal approve(@PathVariable long id, Authentication auth) {
        return rules.approve(id, auth.getName());
    }

    @PostMapping("/proposals/{id}/reject")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdRuleService.Proposal reject(@PathVariable long id, Authentication auth) {
        return rules.reject(id, auth.getName());
    }

    @PostMapping("/proposals/{id}/undo")
    @PreAuthorize("hasRole('CLINIC_MANAGER')")
    public EdRuleService.Proposal undo(@PathVariable long id, Authentication auth) {
        return rules.revert(id, auth.getName());
    }
}
