package sample2026.walmart.graph;

import java.util.*;
import java.util.concurrent.*;

public class WorkflowExecutionEngine {

    private final ExecutorService executorService;

    public WorkflowExecutionEngine(ExecutorService executorService) {
        this.executorService = executorService;
    }

    public CompletableFuture<Void> execute(WorkflowBlueprint blueprint) {
        // Step 2: Validate graph upfront
        blueprint.validate();

        List<String> tasks = blueprint.getTasks();
        Map<String, List<String>> dependencies = blueprint.getDependencies();
        Map<String, Runnable> taskActions = blueprint.getTaskActions();

        WorkflowStateContext stateContext = new WorkflowStateContext(tasks);

        ConcurrentHashMap<String, CompletableFuture<Void>> taskFutures = new ConcurrentHashMap<>();
        for (String task : tasks) {
            taskFutures.put(task, new CompletableFuture<>());
        }

        // Step 3 & 4: Wire up tasks using clean helper methods (no inline lambda nesting)
        for (String task : tasks) {
            List<String> prereqs = dependencies.getOrDefault(task, Collections.emptyList());
            Runnable action = taskActions.getOrDefault(task, () -> System.out.println("Executing " + task));
            CompletableFuture<Void> currentFuture = taskFutures.get(task);

            if (prereqs.isEmpty()) {
                scheduleRootTask(task, action, currentFuture, stateContext);
            } else {
                scheduleDependentTask(task, prereqs, action, currentFuture, stateContext, taskFutures);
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

    private void scheduleRootTask(String task, Runnable action, CompletableFuture<Void> future,
                                  WorkflowStateContext stateContext) {
        Runnable taskWrapper = () -> runTask(task, action, future, stateContext);
        CompletableFuture.runAsync(taskWrapper, executorService);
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
                if (stateContext.getState(parent) != WorkflowStateContext.TaskState.SUCCESS) {
                    parentsFailed = true;
                    break;
                }
            }

            if (parentsFailed || ex != null) {
                stateContext.setState(task, WorkflowStateContext.TaskState.CANCELLED);
                currentFuture.completeExceptionally(new CancellationException("Skipped due to upstream failure"));
                return;
            }

            Runnable taskWrapper = () -> runTask(task, action, currentFuture, stateContext);
            CompletableFuture.runAsync(taskWrapper, executorService);
        });
    }

    private void runTask(String task, Runnable action, CompletableFuture<Void> future,
                         WorkflowStateContext stateContext) {
        stateContext.setState(task, WorkflowStateContext.TaskState.RUNNING);
        try {
            action.run();
            stateContext.setState(task, WorkflowStateContext.TaskState.SUCCESS);
            future.complete(null);
        } catch (Exception e) {
            stateContext.setState(task, WorkflowStateContext.TaskState.FAILED);
            future.completeExceptionally(e);
        }
    }
}