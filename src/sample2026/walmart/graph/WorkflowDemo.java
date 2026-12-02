package sample2026.walmart.graph;

import java.util.*;
import java.util.concurrent.*;

public class WorkflowDemo {

    public static void main(String[] args) {
        // Create a dedicated thread pool with 4 worker threads
        ExecutorService pool = Executors.newFixedThreadPool(4);
        WorkflowExecutionEngine engine = new WorkflowExecutionEngine(pool);

        System.out.println("=== SCENARIO 1: Successful Parallel Workflow Execution ===");
        runSuccessfulWorkflow(engine);

        System.out.println("\n=== SCENARIO 2: Failure Propagation & Cascading Cancellation ==;");
        runFailingWorkflow(engine);

        System.out.println("\n=== SCENARIO 3: Cycle Detection ==;");
        runCyclicWorkflow(engine);

        pool.shutdown();
    }

    private static void runSuccessfulWorkflow(WorkflowExecutionEngine engine) {
        List<String> tasks = Arrays.asList("FetchCatalog", "FetchInventory", "CalculatePricing", "Checkout");

        // Dependencies:
        // CalculatePricing depends on FetchCatalog & FetchInventory (runs in parallel first)
        // Checkout depends on CalculatePricing
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("CalculatePricing", Arrays.asList("FetchCatalog", "FetchInventory"));
        dependencies.put("Checkout", Collections.singletonList("CalculatePricing"));

        Map<String, Runnable> actions = new HashMap<>();
        for (String task : tasks) {
            actions.put(task, () -> {
                System.out.println(Thread.currentThread().getName() + " -> Running [" + task + "]");
                try {
                    Thread.sleep(300); // Simulate network or DB processing
                } catch (InterruptedException ignored) {}
            });
        }

        WorkflowBlueprint blueprint = new WorkflowBlueprint(tasks, dependencies, actions);

        try {
            CompletableFuture<Void> future = engine.execute(blueprint);
            future.get(); // Block main thread to observe completion
            System.out.println("Workflow Execution Status: SUCCESS ✅");
        } catch (Exception e) {
            System.out.println("Workflow Failed: " + e.getMessage());
        }
    }

    private static void runFailingWorkflow(WorkflowExecutionEngine engine) {
        List<String> tasks = Arrays.asList("TaskA", "TaskB", "TaskC");

        // TaskC depends on TaskB, TaskB depends on TaskA
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("TaskB", Collections.singletonList("TaskA"));
        dependencies.put("TaskC", Collections.singletonList("TaskB"));

        Map<String, Runnable> actions = new HashMap<>();
        actions.put("TaskA", () -> {
            System.out.println(Thread.currentThread().getName() + " -> Running [TaskA]");
        });
        // TaskB fails intentionally
        actions.put("TaskB", () -> {
            System.out.println(Thread.currentThread().getName() + " -> Running [TaskB] (Simulating failure...)");
            throw new RuntimeException("Database timeout in TaskB");
        });
        // TaskC should be cancelled due to upstream failure
        actions.put("TaskC", () -> {
            System.out.println(Thread.currentThread().getName() + " -> Running [TaskC]");
        });

        WorkflowBlueprint blueprint = new WorkflowBlueprint(tasks, dependencies, actions);

        try {
            CompletableFuture<Void> future = engine.execute(blueprint);
            future.get();
        } catch (ExecutionException e) {
            System.out.println("Workflow caught exception: " + e.getCause().getMessage());
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private static void runCyclicWorkflow(WorkflowExecutionEngine engine) {
        // Create a circular dependency: TaskX depends on TaskY, and TaskY depends on TaskX
        List<String> tasks = Arrays.asList("TaskX", "TaskY");

        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("TaskX", Collections.singletonList("TaskY"));
        dependencies.put("TaskY", Collections.singletonList("TaskX"));

        Map<String, Runnable> actions = new HashMap<>();
        actions.put("TaskX", () -> System.out.println("Running TaskX"));
        actions.put("TaskY", () -> System.out.println("Running TaskY"));

        WorkflowBlueprint blueprint = new WorkflowBlueprint(tasks, dependencies, actions);

        try {
            // This should trigger blueprint.validate() -> Kahn's Algorithm -> Cycle Detected!
            engine.execute(blueprint);
            System.out.println("Workflow Execution Status: UNEXPECTED SUCCESS ❌ (Cycle was not caught)");
        } catch (IllegalStateException | IllegalArgumentException e) {
            System.out.println("Validation Caught Cycle Successfully: " + e.getMessage() + " ✅");
        } catch (Exception e) {
            System.out.println("Caught unexpected exception type: " + e.getClass().getName() + " - " + e.getMessage());
        }
    }
}
