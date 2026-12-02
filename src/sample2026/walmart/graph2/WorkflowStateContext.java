package sample2026.walmart.graph2;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class WorkflowStateContext {

    public enum TaskState { PENDING, RUNNING, SUCCESS, FAILED, CANCELLED};

    private ConcurrentHashMap<String, TaskState> stateMap;

    public WorkflowStateContext(List<String> tasks) {
        stateMap = new ConcurrentHashMap<>();
        for (String task: tasks) {
            stateMap.put(task, TaskState.PENDING);
        }
    }

    public void setTaskState(String task, TaskState taskState) {
        stateMap.put(task, taskState);
    }

    public TaskState getTaskState(String task) {
        return stateMap.get(task);
    }
}
