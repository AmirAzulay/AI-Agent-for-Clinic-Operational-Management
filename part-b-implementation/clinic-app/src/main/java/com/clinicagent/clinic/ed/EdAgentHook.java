package com.clinicagent.clinic.ed;

import java.util.Optional;

/**
 * The AI agent that may act during a live ED run (run B of a mirrored day). EdService decides when
 * it wakes and how much it may spend; the hook reads the state and acts only through the checked
 * tools. It is never called by comparisons, replays or tests that do not install a fake.
 */
public interface EdAgentHook {

    /** Empty when the agent can run on this server; otherwise why not (flag off, no API key). */
    Optional<String> unavailableReason();

    /** Which model, for the status line and the cost note. */
    String model();

    /**
     * One wake: read the run, maybe act, stop. Must not spend more than {@code budgetUsd}.
     * Called without EdService's lock held, or with it held by the calling thread (stepped runs).
     */
    WakeResult wake(long runId, String trigger, double budgetUsd);

    /**
     * True when the agent acts (on its own copy of the day, run C); false when it only advises (suggestions on the
     * AI-improved day, never an action), so no copy of the day is needed.
     */
    default boolean actsOnItsOwnDay() {
        return true;
    }

    record WakeResult(double costUsd, long inputTokens, long outputTokens, int toolCalls, String note, boolean stopAgent) {
        public WakeResult(double costUsd, long inputTokens, long outputTokens, int toolCalls, String note) {
            this(costUsd, inputTokens, outputTokens, toolCalls, note, false);
        }
    }
}
