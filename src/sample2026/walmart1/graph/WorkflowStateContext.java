package sample2026.walmart1.graph;

import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

public class WorkflowStateContext {

    public enum TaskState {PENDING, RUNNING, SUCCESS, FAILED, CANCELLED};
    ConcurrentHashMap<String, TaskState> taskStateMap;

    public WorkflowStateContext(List<String> tasks) {
        taskStateMap = new ConcurrentHashMap<>();
        for (String task: tasks) {
            taskStateMap.put(task, TaskState.PENDING);
        }
    }

    public void setTaskState(String task, TaskState taskState) {
        taskStateMap.put(task, taskState);
    }

    public TaskState getTaskState(String task) {
        return taskStateMap.get(task);
    }
}
