import java.util.List;

public record Semester(
        int number,
        Term term,
        List<String> courseIds,
        int totalUnits
) { }
