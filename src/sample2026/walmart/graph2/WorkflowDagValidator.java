package sample2026.walmart.graph2;

import java.util.*;

public class WorkflowDagValidator {

    public static List<String> getTaskTraversalOrder(List<String> tasks, Map<String, List<String>> dependencies) {
        Map<String, List<String>> graph = new HashMap<>();
        Map<String, Integer> inDegreeMap = new HashMap<>();
        for(String task: tasks) {
            graph.put(task, new ArrayList<>());
            inDegreeMap.put(task, 0);
        }

        for (String task: dependencies.keySet()) {
            List<String> preqs = dependencies.getOrDefault(task, new ArrayList<>());
            for (String preq: preqs) {
                if (!tasks.contains(preq)) throw new IllegalArgumentException("Unknown Dependency - " + preq);
                graph.get(preq).add(task);
                inDegreeMap.put(task, inDegreeMap.get(task) + 1);
            }
        }

        Queue<String> queue = new LinkedList<>();
        for (String task: inDegreeMap.keySet()) {
            if(inDegreeMap.get(task) == 0) {
                queue.add(task);
            }
        }

        List<String> topologicalOrderedList = new ArrayList<>();
        while(!queue.isEmpty()) {
            String currenttask = queue.poll();
            topologicalOrderedList.add(currenttask);

            List<String> nextTasks = graph.get(currenttask);
            for(String nextTask: nextTasks) {
                inDegreeMap.put(nextTask, inDegreeMap.get(nextTask) - 1);
               if (inDegreeMap.get(nextTask) == 0) {
                   queue.add(nextTask);
               }
            }
        }

        if (topologicalOrderedList.size() != tasks.size()) throw new IllegalArgumentException("Cycle Detected");

        return topologicalOrderedList;
    }

    public static void validateNoCycles(List<String> tasks, Map<String, List<String>> dependencies) {
        // 0 = unvisited, 1 = visiting (in recursion stack), 2 = visited (fully processed)
        Map<String, Integer> visitedState = new HashMap<>();
        for (String task : tasks) {
            visitedState.put(task, 0);
        }

        for (String task : tasks) {
            if (visitedState.get(task) == 0) {
                List<String> currentPath = new ArrayList<>();
                if (detectCycleDFS(task, dependencies, visitedState, currentPath)) {
                    throw new IllegalStateException(
                            "Circular dependency detected! Exact cycle path: " + currentPath
                    );
                }
            }
        }
    }

    private static boolean detectCycleDFS(String current,
                                          Map<String, List<String>> dependencies,
                                          Map<String, Integer> visitedState,
                                          List<String> path) {

        visitedState.put(current, 1); // Mark as active in recursion stack
        path.add(current);

        List<String> prereqs = dependencies.getOrDefault(current, Collections.emptyList());
        for (String prereq : prereqs) {
            int state = visitedState.getOrDefault(prereq, 0);

            if (state == 1) {
                // Back-edge found! Prereq is an active ancestor in the current call stack.
                path.add(prereq);
                return true;
            } else if (state == 0) {
                if (detectCycleDFS(prereq, dependencies, visitedState, path)) {
                    return true;
                }
            }
            // Note: if state == 2, it's a safe cross-edge or forward-edge. We do nothing.
        }

        // Backtrack: remove current node from path before returning up the stack
        path.remove(path.size() - 1);
        visitedState.put(current, 2); // Mark as fully processed and clean
        return false;
    }

    public static void main(String[] args) {
        List<String> tasks = Arrays.asList("TaskA", "TaskB", "TaskC", "TaskD");
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("TaskC", Arrays.asList("TaskB", "TaskA"));
        dependencies.put("TaskD", Collections.singletonList("TaskC"));

        List<String> orderedList = getTaskTraversalOrder(tasks, dependencies);
        orderedList.stream().forEach((t) -> System.out.print(t + " "));

        dependencies.put("TaskA", Collections.singletonList("TaskD"));
//        orderedList = getTaskTraversalOrder(tasks, dependencies);
//        orderedList.stream().forEach((t) -> System.out.print(t + " "));
        System.out.println();
        System.out.print("Checking DFS 3 State Valid - For Cycle - ");
        validateNoCycles(tasks, dependencies);
        System.out.print("Its a valid DFS 3 State Valid - ");
    }

}
