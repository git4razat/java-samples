package sample2026.walmart.graph2;

import java.util.List;
import java.util.Map;

public class WorkflowBluePrint {

    private List<String> tasks;
    private Map<String, List<String>> dependencies;
    private Map<String, Runnable> taskActions;

    public WorkflowBluePrint(List<String> tasks, Map<String, List<String>> dependencies, Map<String, Runnable> taskActions) {
        this.tasks = tasks;
        this.dependencies = dependencies;
        this.taskActions = taskActions;
    }

    public static void validate(WorkflowBluePrint workflowBluePrint) {
        WorkflowDagValidator.getTaskTraversalOrder(
                workflowBluePrint.getTasks(), workflowBluePrint.getDependencies()
        );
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
