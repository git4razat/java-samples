package sample2026.walmart1.graph;

import java.util.*;

public class WorkflowDAGValidator {

    public static List<String> getTaskListOrder(
            List<String> tasks, Map<String, List<String>> dependencies
    ) {
        Map<String, List<String>> graph = new HashMap<>();
        Map<String, Integer> inDegreeMap = new HashMap<>();

        for (String task: tasks) {
            graph.put(task, new ArrayList<>());
            inDegreeMap.put(task, 0);
        }

        for (String task: tasks) {
            List<String> preqs = dependencies.getOrDefault(task, new ArrayList<>());
            for (String preq: preqs) {
                if (!tasks.contains(preq)) {
                    throw new IllegalArgumentException("Invalid Dependencies - " + preq + " not in task list");
                }
                graph.get(preq).add(task);
                inDegreeMap.put(task, inDegreeMap.get(task) + 1);
            }
        }

        Queue<String> queue = new LinkedList<>();
        for (String key: inDegreeMap.keySet()) {
            int inDegree = inDegreeMap.get(key);
            if (inDegree == 0) queue.add(key);
        }

        List<String> orderedList = new ArrayList<>();
        while(!queue.isEmpty()) {
            String task = queue.poll();
            orderedList.add(task);
            for (String nextTask : graph.get(task)) {
                inDegreeMap.put(nextTask, inDegreeMap.get(nextTask) - 1);
                if (inDegreeMap.get(nextTask) == 0) {
                    queue.add(nextTask);
                }
            }
        }
        if (tasks.size() != orderedList.size())
                throw new IllegalArgumentException("Cycle Detected in the graph");
        return orderedList;
    }
    // 3 state dfs approach for directed graph, for undirected graph 2 state visit array approach works
    // but for directed graph like tasks , we need 3 state visited array approach..
    public boolean hasCycleDFS(List<String> tasks, Map<String, List<String>> dependencies) {

        if (tasks == null) {
            throw new IllegalArgumentException("Tasks list cannot be null");
        }

        Map<String, Integer> visitedMap = new HashMap<>();
        for (String task: tasks) {
            visitedMap.put(task, 0);
        }

        for (String task: tasks) {
            if (visitedMap.get(task) == 0) {
                List<String> currentPath = new ArrayList<>();
                if (detectDFSCycle(task, dependencies, visitedMap, currentPath)) {
                    throw new IllegalArgumentException("Invalid Input - Cycle Detected : " + currentPath);
                }
            }
        }
        return false;
    }

    public boolean detectDFSCycle(String task, Map<String, List<String>> dependencies, Map<String, Integer> visitedMap, List<String> currentPath) {
        visitedMap.put(task, 1);
        currentPath.add(task);

        for (String preq: dependencies.getOrDefault(task, Collections.emptyList())) {
            if (!visitedMap.containsKey(preq)) {
                throw new IllegalArgumentException("Invalid Dependencies - " + preq + " not in task list");
            }
            if (visitedMap.get(preq) == 1) {
                currentPath.add(preq);
                return true;
            } else if (visitedMap.get(preq) == 0) {
                if (detectDFSCycle(preq, dependencies, visitedMap, currentPath)) {
                    return true;
                }
            }
        }

        visitedMap.put(task, 2);
        currentPath.remove(currentPath.size() - 1);
        return false;
    }

    public static void main(String[] args) {
        List<String> tasks = Arrays.asList("Task1", "Task2", "Task3", "Task4");
        Map<String, List<String>> dependencies = new HashMap<>();
        dependencies.put("Task3", Arrays.asList("Task1", "Task2"));
        dependencies.put("Task4", Collections.singletonList("Task3"));
        WorkflowDAGValidator app = new WorkflowDAGValidator();

//        List<String> tasks = Arrays.asList("TaskA", "TaskB", "TaskC", "TaskD");
//        Map<String, List<String>> dependencies = new HashMap<>();
//        dependencies.put("TaskC", Arrays.asList("TaskA", "TaskB"));
//        dependencies.put("TaskD", Collections.singletonList("TaskC"));
        System.out.println("Ordered List::" + app.getTaskListOrder(tasks, dependencies));

        try {
            dependencies.put("Task1", Collections.singletonList("Task4"));
//            app.getTaskListOrder(tasks, dependencies);

            app.hasCycleDFS(tasks, dependencies);
        } catch(Exception ex) {
            ex.printStackTrace();
            System.out.println("Cycle caught successfully: " + ex.getMessage());
        }
    }
}
