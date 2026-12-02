package sample2026.walmart1.graph;

import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.*;

public class WorkflowExecutionEngine {
    private ExecutorService executorService;

    public WorkflowExecutionEngine(ExecutorService executorService) {
        this.executorService = executorService;
    }

    public CompletableFuture<Void> executeTasks(WorkflowBluePrint workflowBluePrint) {
        workflowBluePrint.validateTasks();

        List<String> tasks = workflowBluePrint.getTasks();
        Map<String, List<String>> dependencies = workflowBluePrint.getDependencies();
        Map<String, Runnable> taskActions = workflowBluePrint.getTaskActions();

        WorkflowStateContext stateContext = new WorkflowStateContext(tasks);

        ConcurrentHashMap<String, CompletableFuture<Void>> taskFutures =
                new ConcurrentHashMap<>();
        for (String task: tasks) {
            taskFutures.put(task, new CompletableFuture<>());
        }

        for (String task: tasks) {
            List<String> prereqs = dependencies.getOrDefault(task, Collections.emptyList());
            Runnable action = taskActions.getOrDefault(task, () -> System.out.println("Executing " + task));
            CompletableFuture<Void> currentFuture = taskFutures.get(task);
            if (prereqs == null || prereqs.isEmpty()) {
                // run root task
                runRootTask(task, action, stateContext, currentFuture);
            } else {
                // run all parent task followed by task
                runParentAndCurrentTasks(task, action, prereqs,
                        currentFuture, stateContext, taskFutures);
            }
        }

        // Master completion handle for the caller
        CompletableFuture<?>[] allFutures = new CompletableFuture[taskFutures.size()];
        int index = 0;
        for (CompletableFuture<Void> future : taskFutures.values()) {
            allFutures[index++] = future;
        }
        return CompletableFuture.allOf(allFutures);
    }

    public void runRootTask(String task, Runnable taskAction, WorkflowStateContext stateContext,
                            CompletableFuture<Void> taskFuture) {
        CompletableFuture.runAsync(() -> {
            runTask(task, taskAction, stateContext, taskFuture);
        }, executorService);
    }
    public void runParentAndCurrentTasks(String task, Runnable taskAction,
                               List<String> prereqs,
                               CompletableFuture<Void> currentFuture,
                               WorkflowStateContext stateContext,
                               ConcurrentHashMap<String, CompletableFuture<Void>> taskFutures
                               ) {
        CompletableFuture<Void>[] parentFutures = new CompletableFuture[prereqs.size()];
        for (int i = 0; i < prereqs.size(); i++) {
            parentFutures[i] = taskFutures.get(prereqs.get(i));
        }

        CompletableFuture.allOf(parentFutures).whenComplete((res, ex) -> {
            boolean isParentTaskFailed = false;
            for (String prereq: prereqs) {
                if (stateContext.getTaskState(prereq) != WorkflowStateContext.TaskState.SUCCESS) {
                    isParentTaskFailed = true;
                    break;
                }

                if (isParentTaskFailed) {
                    stateContext.setTaskState(task, WorkflowStateContext.TaskState.FAILED);
                    currentFuture.completeExceptionally(new CancellationException(
                            "Some dependent task is failed..."));
                    return;
                }

                CompletableFuture.runAsync(() -> {
                    runTask(task, taskAction, stateContext, currentFuture);
                }, executorService);
            }
        });
    }

    public void runTask(String task, Runnable taskAction, WorkflowStateContext stateContext,
                        CompletableFuture<Void> taskFuture) {
        stateContext.setTaskState(task, WorkflowStateContext.TaskState.RUNNING);
        try {
            taskAction.run();
            stateContext.setTaskState(task, WorkflowStateContext.TaskState.SUCCESS);
            taskFuture.complete(null);
        } catch(Exception ex) {
            stateContext.setTaskState(task, WorkflowStateContext.TaskState.FAILED);
            taskFuture.completeExceptionally(ex);
        }
    }
}
