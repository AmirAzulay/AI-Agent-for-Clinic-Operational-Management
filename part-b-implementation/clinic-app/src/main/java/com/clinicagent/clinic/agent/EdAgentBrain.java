package com.clinicagent.clinic.agent;

import java.util.List;
import java.util.Map;

/**
 * The model behind the ED agent loop, behind an interface so the loop is tested with a scripted fake
 * and never calls (or pays for) the Claude API in tests.
 */
public interface EdAgentBrain {

    /** One conversation (one wake). */
    Session open(String system, List<ToolSpec> tools);

    interface Session {
        Turn send(String userText);

        Turn sendResults(List<ToolOutcome> results);
    }

    record ToolSpec(String name, String description, Map<String, Object> properties, List<String> required) {
    }

    record ToolCall(String id, String name, Map<String, Object> input) {
    }

    record ToolOutcome(String id, String content, boolean isError) {
    }

    /** What the model said, the tools it asked for (none = done), and the tokens it used. */
    record Turn(String text, List<ToolCall> calls, long inputTokens, long outputTokens) {
    }
}
