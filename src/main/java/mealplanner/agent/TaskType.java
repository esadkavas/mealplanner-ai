package mealplanner.agent;

/** The four AI tasks (F05-F08), plus provider diagnostics and evaluation routing. */
public enum TaskType {
    RECOMMEND,
    PLAN,
    REVISE,
    SUBSTITUTE,
    EVAL_ROUTE,
    CONNECTION_CHECK
}
