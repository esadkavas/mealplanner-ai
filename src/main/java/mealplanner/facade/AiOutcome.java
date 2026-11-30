package mealplanner.facade;

/** How an AI request ended, so interfaces and tests can tell the cases apart. */
public enum AiOutcome {
    /** The agent answered and Java accepted the answer (a preview or recommendations were produced). */
    COMPLETED,
    /** The agent itself declined: NO_MATCH, NEEDS_CLARIFICATION or UNSUPPORTED. */
    DECLINED,
    /** The agent answered, but Java validation rejected the answer; nothing was produced. */
    REJECTED,
    /** The agent run did not finish: provider error, time limit, or no retrieval within the step budget. */
    FAILED
}
