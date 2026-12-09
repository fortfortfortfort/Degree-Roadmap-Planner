import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class SemesterPlanner {

    private SemesterPlanner() { } //constructor

    public static List<Semester> plan(
            List<Course> courses,
            Set<String> completedIds,
            int maxUnitsPerSemester,
            Term firstTerm
    ) {
        //validate inputs
        if (courses == null || completedIds == null || firstTerm == null) {
            throw new IllegalArgumentException("Input cannot be null");
        }
        if (maxUnitsPerSemester <= 0) {
            throw new IllegalArgumentException("Unit limit must be positive");
        }

        //Store courses by their IDs
         Map<String, Course> courseMap = new HashMap<>();
         for (Course course : courses) {
            if (course == null || course.id() == null
                    || course.id().isBlank()
                    || course.units() <= 0
                    || course.prerequisites() == null
                    || course.offeredIn() == null
                    || course.offeredIn().isEmpty()) {
                throw new IllegalArgumentException("Invalid course data");
            }
            if (courseMap.putIfAbsent(course.id(), course) != null) {
                throw new IllegalArgumentException(
                        "Duplicate course: " + course.id());
            }
         }
        //Validate completed courses
        for (String id : completedIds) {
            if (!courseMap.containsKey(id)) {
                throw new IllegalArgumentException(
                        "Unknown completed course: " + id);
            }
        }
        //Validate prerequisites and unit limits
        for (Course course : courses) {
            for (String prerequisite : course.prerequisites()) {
                if (!courseMap.containsKey(prerequisite)) {
                    throw new IllegalArgumentException(
                            "Unknown prerequisite: " + prerequisite);
                }
            }

            if (!completedIds.contains(course.id())
                    && course.units() > maxUnitsPerSemester) {
                throw new IllegalArgumentException(
                        course.id() + " exceeds the unit limit");
            }
        }

        //Track completed and remaining courses
        Set<String> completed = new HashSet<>(completedIds);

        List<Course> remaining = new ArrayList<>();

        for (Course course : courses) {
            if (!completed.contains(course.id())) {
                remaining.add(course);
            }
        }

        // Sort alphabetically
        remaining.sort(Comparator.comparing(Course::id));

        //Prepare the roadmap
        List<Semester> semesters = new ArrayList<>();

        Term currentTerm = firstTerm;
        int semesterNumber = 1;
        int consecutiveEmptyTerms = 0;

        //Schedule until all courses are completed
        while (!remaining.isEmpty()) {

            List<String> semesterCourses = new ArrayList<>();
            int totalUnits = 0;

            // Completed courses are NOT updated during this loop.
            // This ensures prerequisites come from previous semesters.
            for (Course course : remaining) {

                boolean prerequisitesMet =
                        completed.containsAll(course.prerequisites());

                boolean offered =
                        course.offeredIn().contains(currentTerm);

                boolean fits =
                        totalUnits + course.units() <= maxUnitsPerSemester;

                if (prerequisitesMet && offered && fits) {
                    semesterCourses.add(course.id());
                    totalUnits += course.units();
                }
            }

            //Save the semester
            Semester semester = new Semester(
                    semesterNumber,
                    currentTerm,
                    semesterCourses,
                    totalUnits
            );

            semesters.add(semester);

            //Update completed courses AFTER semester ends
            completed.addAll(semesterCourses);

            remaining.removeIf(
                    course -> completed.contains(course.id())
            );

            //Detect impossible schedules
            if (semesterCourses.isEmpty()) {
                consecutiveEmptyTerms++;
            } else {
                consecutiveEmptyTerms = 0;
            }

            if (consecutiveEmptyTerms >= 2) {
                throw new IllegalArgumentException(
                        "Cannot schedule remaining courses. "
                        + "Check for prerequisite cycles or invalid data.");
            }

            //Switch Fall and Spring
            currentTerm = (currentTerm == Term.FALL)
                    ? Term.SPRING
                    : Term.FALL;

            semesterNumber++;
        }

        //Return the roadmap
        return semesters;
    }
}