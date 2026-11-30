import java.util.List;
import java.util.Set;

public record Course(
        String id,
        int units,
        List<String> prerequisites,
        Set<Term> offeredIn
) { }
