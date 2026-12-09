import java.util.*;
//a small planner test to see if the planner works as expected - johny code
public class PlannerTester {
    public static void main(String[] args) {

        List<Course> courses = List.of(
            new Course(
                "A", 3,
                List.of(),
                EnumSet.allOf(Term.class)
            ),
            new Course(
                "B", 3,
                List.of("A"),
                EnumSet.allOf(Term.class)
            ),
            new Course(
                "C", 3,
                List.of("B"),
                EnumSet.allOf(Term.class)
            )
        );

        List<Semester> result =
            SemesterPlanner.plan(
                courses,
                Set.of(),
                4,
                Term.SPRING
            );

        for (Semester semester : result) {
            System.out.println(semester);
        }
    }
}