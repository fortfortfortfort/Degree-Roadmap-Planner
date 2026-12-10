import java.util.*;
// Masarrat Rahman 
public final class GraphAlgorithms {

    private GraphAlgorithms() { }

    public static List<String> findCycle(List<Course> courses) {
	// returns a list that takes strings (courses), takes input from the course classes.        


	Map<String, List<String>> deps = buildGraph(courses);
        
	// Creates a graph from the list of courses, can be easily used by DFS and Topological order, shows what course comes after the next

	Map<String, Integer> st = new HashMap<>();
	// Shows the current state of the DFS, either unvisited, finished or on the current path.   

	Map<String, String> par = new HashMap<>();
	//Creates a hashmap stores the parent course of a child course in the DFS        

	 for (String nodes : deps.keySet()) {
            st.put(nodes, 0);
        }
        for (String nodes : deps.keySet()) {
            if (st.get(nodes) == 0) {
                List<String> cyc = dfsCycle(nodes, deps, st, par);
                if (!cyc.isEmpty()) {
                    return cyc;
                
		// checks if the cycle is empty, if there is any value that is not empty return asap


		}
            }
       

	// The code above allows every course to be visited in the previously established hashmap

	 }
        return List.of();
   
	//Returns the list
 }

    private static List<String> dfsCycle(String nodes, Map<String, List<String>> deps,
            Map<String, Integer> st, Map<String, String> par) {
        st.put(nodes, 1);
        for (String nb : deps.getOrDefault(nodes, List.of())) {
	// Go down any course or path that depends on this current course.        


	if (st.get(nb) == 0) {

	// If the neighbor is untouched continue down this branch
                par.put(nb, nodes);
                List<String> cyc = dfsCycle(nb, deps, st, par);
                if (!cyc.isEmpty()) {
                    return cyc;
                }
            }
            else if (st.get(nb) == 1) {
                

	// Checks the cycle and sees if there is an existent cycle.
		List<String> cyc = new ArrayList<>();
                cyc.add(nb);
                String cur = nodes;
                while (!cur.equals(nb)) {
                    
	// while the current node is not the same from its neighbor go down this branch
		

       		cyc.add(cur);
                cur = par.get(cur);
                }
                cyc.add(nb);
                Collections.reverse(cyc);
                return cyc;
            }
        }
        st.put(nodes, 2);
        return List.of();
    
	// If the Dfs is fully explored return the list

	}

    public static List<String> topologicalOrder(List<Course> courses) {
        if (!findCycle(courses).isEmpty()) {
            throw new IllegalArgumentException("A Cycle is Present");
        }
	        

	// This code here rejects any cycles

	Map<String, List<String>> deps = buildGraph(courses);
        Set<String> vis = new HashSet<>();

// Store already visited paths


        List<String> order = new ArrayList<>();
        for (String nodes : deps.keySet()) {
            topoDfs(nodes, deps, vis, order);
        }
        Collections.reverse(order);
        return order;
    }

    private static void topoDfs(String nodes, Map<String, List<String>> deps,
            Set<String> vis, List<String> order) {
        if (!vis.add(nodes)) {

	// If this path has been visited, then lets stop so then we return the value.
            return;
        }
        for (String nb : deps.get(nodes)) {


	//Returns the list of courses that are dependent on the previous nodes
            topoDfs(nb, deps, vis, order); 


	// Do a topological search and go down stream.
        }
        order.add(nodes);
    }

// Add after all nodes in its path have been added, then reverses the list
    public static int prerequisiteLowerBound(List<Course> courses, Set<String> completedIds) {
        if (!findCycle(courses).isEmpty()) {
            throw new IllegalArgumentException("Graph contains a cycle");
        }
        Map<String, List<String>> deps = buildGraph(courses);
        Map<String, Integer> mem = new HashMap<>();
        int answer = 0;
        for (String nodes : deps.keySet()) {
            if (!completedIds.contains(nodes)) {
                answer = Math.max(answer, longestPath(nodes, deps, completedIds, mem));
            }
        }
        return answer;
    }
	// If the longest chain or path is a lower bound, ignore the values tied to the related courses
    private static int longestPath(String nodes, Map<String, List<String>> deps, Set<String> done, Map<String, Integer> mem) {
        

	if (done.contains(nodes)) {
            return 0;
	// The path has been completed, so add nothing to the path or chain       

	 }
        if (mem.containsKey(nodes)) {


	// Checks the cache (memo) to see if it can start a path
            return mem.get(nodes);
        }
        int best = 1;
        for (String nb : deps.get(nodes)) {
            if (!done.contains(nb)) {
                best = Math.max(best, 1 + longestPath(nb, deps, done, mem));
            }
        }
        mem.put(nodes, best);

// If it has not been interacted with, go ahead and store this path so it does not get recomputed.	
	return best;

    }

    private static Map<String, List<String>> buildGraph(List<Course> courses) {
        Map<String, List<String>> deps = new HashMap<>();
        for (Course course : courses) {
            deps.putIfAbsent(course.id(), new ArrayList<>());
        }
        for (Course course : courses) {
            for (String pre : course.prerequisites()) {
                deps.putIfAbsent(pre, new ArrayList<>());
                deps.get(pre).add(course.id());
            }
        }
        return deps;
    }
}

// The code above fills the adjaceny list with data from "Courses"
