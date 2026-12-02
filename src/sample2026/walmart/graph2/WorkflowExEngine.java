package sample2026.walmart.graph2;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

public class WorkflowExEngine {
    private ExecutorService executorService;

    public WorkflowExEngine(ExecutorService executorService) {
        this.executorService = executorService;
    }

    public CompletableFuture<Void> execute(WorkflowBluePrint workflowBluePrint) {

        WorkflowBluePrint.validate(workflowBluePrint);

        List<String> tasks = workflowBluePrint.getTasks();
        Map<String, List<String>> dependencies = workflowBluePrint.getDependencies();
        Map<String, Runnable> taskActions = workflowBluePrint.getTaskActions();

        WorkflowStateContext stateContext = new WorkflowStateContext(tasks);

        ConcurrentHashMap<String, CompletableFuture<Void>> taskFutures = new ConcurrentHashMap<>();
        for (String task: tasks) {
            taskFutures.put(task, new CompletableFuture<>());
        }

        for (String task: tasks) {
            CompletableFuture<Void> currentTaskFuture = taskFutures.get(task);
            Runnable action = taskActions.getOrDefault(task, ()-> System.out.print("Executing Task: " + task));
            List<String> preqs = dependencies.getOrDefault(task, new ArrayList<>());

            if (preqs.isEmpty()) {
                // root tasks with no dependencies
                runRootTask(task, action, stateContext, currentTaskFuture);
            } else {
                // collect all parentTask and wait for completion
                scheduleDependentTask(task, preqs, action,
                        currentTaskFuture, stateContext,taskFutures);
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

    public void runRootTask(String task, Runnable action, WorkflowStateContext stateContext,
                            CompletableFuture<Void> currentTaskFuture) {
        CompletableFuture.runAsync(
                () -> runTask(task, action, stateContext, currentTaskFuture)
                , executorService);

    }

    private void scheduleDependentTask(String task, List<String> prereqs, Runnable action,
                                       CompletableFuture<Void> currentFuture,
                                       WorkflowStateContext stateContext,
                                       ConcurrentHashMap<String, CompletableFuture<Void>> taskFutures) {

        // Gather parent futures into a standard array
        CompletableFuture<?>[] parentFutures = new CompletableFuture[prereqs.size()];
        for (int i = 0; i < prereqs.size(); i++) {
            parentFutures[i] = taskFutures.get(prereqs.get(i));
        }

        // When all parents finish (success or failure), evaluate prerequisites
        CompletableFuture.allOf(parentFutures).whenComplete((res, ex) -> {
            boolean parentsFailed = false;
            for (String parent : prereqs) {
                if (stateContext.getTaskState(parent) != WorkflowStateContext.TaskState.SUCCESS) {
                    parentsFailed = true;
                    break;
                }
            }

            if (parentsFailed || ex != null) {
                stateContext.setTaskState(task, WorkflowStateContext.TaskState.CANCELLED);
                currentFuture.completeExceptionally(new CancellationException("Skipped due to upstream failure"));
                return;
            }

            Runnable taskWrapper = () -> runTask(task, action, stateContext, currentFuture);
            CompletableFuture.runAsync(taskWrapper, executorService);
        });
    }

    public void runTask(String task, Runnable runnable, WorkflowStateContext stateContext,
                        CompletableFuture<Void> future) {
        stateContext.setTaskState(task, WorkflowStateContext.TaskState.RUNNING);
        try {
            runnable.run();
            stateContext.setTaskState(task, WorkflowStateContext.TaskState.SUCCESS);
            future.complete(null);
        } catch(Exception ex) {
            stateContext.setTaskState(task, WorkflowStateContext.TaskState.FAILED);
            future.completeExceptionally(ex);
        }
    }
}
