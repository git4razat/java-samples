package sample2026.walmart.graph2;


import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

public class Demo {

    public static void main(String[] args) {
        ExecutorService pool = Executors.newFixedThreadPool(4);
        WorkflowExEngine exEngine = new WorkflowExEngine(pool);

        System.out.println("===================================");
        System.out.println("========Successful Workflow===========");
        runSuccessfulWorkflow(exEngine);

        System.out.println("===================================");
        System.out.println("========Cyclic Workflow===========");
        runCyclicWorkflow(exEngine);

        pool.shutdown();
    }

    private static void runSuccessfulWorkflow(WorkflowExEngine engine) {

//        List<String> tasks = Arrays.asList("TaskA", "TaskB", "TaskC","TaskD");
//        Map<String, List<String>> dependencies = new Hashtable<>();
//        dependencies.put("TaskC", Arrays.asList("TaskB", "TaskA"));
//        dependencies.put("TaskD", Collections.singletonList("TaskC"));
//
//        Map<String, Runnable> taskActions = new Hashtable<>();
//        for(String task: tasks) {
//            taskActions.put(task, () -> {
//                System.out.println("Executing Task : " + task);
//                try {
//                    Thread.sleep(100);// simulate db or nw call
//                } catch (InterruptedException e) {
//                    throw new RuntimeException(e);
//                }
//            });
//        }

        List<String> tasks = Arrays.asList("FetchCatalog", "FetchInventory", "CalculatePricing", "Checkout");

        // Dependencies:
        // CalculatePricing depends on FetchCatalog & FetchInventory (runs in parallel first)
        // Checkout depends on CalculatePricing
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("CalculatePricing", Arrays.asList("FetchCatalog", "FetchInventory"));
        dependencies.put("Checkout", Collections.singletonList("CalculatePricing"));

        Map<String, Runnable> taskActions = new HashMap<>();
        for (String task : tasks) {
            taskActions.put(task, () -> {
                System.out.println(Thread.currentThread().getName() + " -> Running [" + task + "]");
                try {
                    Thread.sleep(300); // Simulate network or DB processing
                } catch (InterruptedException ignored) {}
            });
        }

        try {
            CompletableFuture<Void> future = engine.execute(new WorkflowBluePrint(tasks, dependencies, taskActions));
            future.get();
            System.out.println("Workflow Execution Status: SUCCESS ✅");
        } catch (InterruptedException e) {
            throw new RuntimeException(e);
        } catch (ExecutionException e) {
            throw new RuntimeException(e);
        }

    }
    private static void runCyclicWorkflow(WorkflowExEngine engine) {
        // Create a circular dependency: TaskX depends on TaskY, and TaskY depends on TaskX
        List<String> tasks = Arrays.asList("TaskX", "TaskY");

        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("TaskX", Collections.singletonList("TaskY"));
        dependencies.put("TaskY", Collections.singletonList("TaskX"));

        Map<String, Runnable> actions = new HashMap<>();
        actions.put("TaskX", () -> System.out.println("Running TaskX"));
        actions.put("TaskY", () -> System.out.println("Running TaskY"));

        WorkflowBluePrint blueprint = new WorkflowBluePrint(tasks, dependencies, actions);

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
