package sample2026.walmart.graph;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Step 3 & 4 - Task State Machine & Thread-Safe Tracking
 */
public class WorkflowStateContext {

    public enum TaskState { PENDING, RUNNING, SUCCESS, FAILED, CANCELLED};

    private ConcurrentHashMap<String, TaskState> taskStates;

    public WorkflowStateContext(List<String> tasks) {
        taskStates = new ConcurrentHashMap<>();
        for (String task: tasks) {
            taskStates.put(task, TaskState.PENDING);
        }
    }

    public void setState(String task, TaskState state) {
        taskStates.put(task, state);
    }

    public TaskState getState(String task) {
        return taskStates.get(task);
    }

}
