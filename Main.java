import java.util.*;
  import java.util.List;
  import java.util.Set;
  import java.io.*;
  import java.nio.file.Path;


public final class Main {
    public static final int DEFAULT_MAX_UNITS = 18;
    public static final String DEFAULT_DATA_FILE = "courses.csv";
    
    int MAX_UNITS = DEFAULT_MAX_UNITS;
    
    public static Term firstTerm = Term.FALL;
   
   
public static Scanner input = new Scanner(System.in);

    private Main() { }

    public static void main(String[] args) throws Exception {
        //throw new UnsupportedOperationException("Not implemented");
              List<Course> courses = CourseData.load(Path.of(DEFAULT_DATA_FILE));
      
      Set<String> completedIds = Set.of("CS101");
              
      System.out.println("Enter unit cap:");
      if (!input.hasNextInt() || input.nextInt() <= 0) {
         System.out.println("Invalid input.");
         System.exit(0);
      }
      int MAX_UNITS = input.nextInt();
      input.nextLine();
      
      System.out.println("Enter starting semester:");
      if (input.next() != "fall" || input.next() != "spring") {
         System.out.println("Invalid input.");
         System.exit(0);
      }
      if (input.next() == "spring") {
         Term firstTerm = Term.SPRING;
      }

      input.nextLine();
      
      List<String> cycle = GraphAlgorithms.findCycle(courses);
      if (!cycle.isEmpty()) {
         System.out.println("Cycle detected: " + cycle);
         return;
      }
      
      List<String> order = GraphAlgorithms.topologicalOrder(courses);
      
      int lowerBound = GraphAlgorithms.prerequisiteLowerBound(courses, completedIds);
      
      List<Semester> roadmap = SemesterPlanner.plan(courses, completedIds, MAX_UNITS, firstTerm);
      
      System.out.println("Course order: " + order);
      System.out.println("lower bound: " + lowerBound);
      System.out.println("Planned semesters: " + roadmap.size());
      
      for (Semester semester : roadmap) {
         System.out.println("\nSemester " + semester.number() + " - " + semester.term());
         System.out.println("Courses: "+ semester.courseIds());
         System.out.println("Total units: " + semester.totalUnits());
      }
          
   }
    }
}
