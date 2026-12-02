package sample2026.walmart.graph;

import java.util.List;
import java.util.Map;

/**
 * Step 1 & 2 - Data Model and Upfront Validation Gatekeeper
 */
public class WorkflowBlueprint {

    private List<String> tasks;
    private Map<String, List<String>> dependencies;
    private Map<String, Runnable> taskActions;

    public WorkflowBlueprint(List<String> tasks, Map<String, List<String>> dependencies, Map<String, Runnable> taskActions) {
        this.tasks = tasks;
        this.dependencies = dependencies;
        this.taskActions = taskActions;
    }

    /**
     * Step 2: Upfront Validation using Kahn's Algorithm.
     * Throws IllegalStateException if a cycle exists or prerequisites are invalid.
     */
    public void validate() {
        // throws exception if cycle exists or prereq are invalid...
        WorkFlowDAGValidator.getExecutionOrder(tasks, dependencies);
    }

    public List<String> getTasks() {
        return tasks;
    }

    public Map<String, List<String>> getDependencies() {
        return dependencies;
    }

    public Map<String, Runnable> getTaskActions() {
        return taskActions;
    }
}
