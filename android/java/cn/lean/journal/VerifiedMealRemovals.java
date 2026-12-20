package cn.lean.journal;

import java.util.*;
import java.util.regex.Pattern;

/** R1 appends {entity:"meals", id:canonicalUuid} to the existing marker list. */
final class VerifiedMealRemovals {
    private static final Pattern UUID = Pattern.compile("[a-fA-F0-9]{8}(?:-[a-fA-F0-9]{4}){3}-[a-fA-F0-9]{12}");
    private static final Set<String> ENTITIES = new HashSet<>(Arrays.asList(
        "meals", "weights", "exercises", "customFoods", "customExercises", "feed", "favorites"));
    final List<Map<String,Object>> survivors = new ArrayList<>(), onDevice = new ArrayList<>();
    private VerifiedMealRemovals() {}

    static boolean uuid(Object value) {
        return value instanceof String && UUID.matcher((String)value).matches();
    }

    private static String key(Map<String,Object> row) {
        Object id = row.get("id");
        return uuid(id) ? ((String)id).toLowerCase(Locale.ROOT) : null;
    }

    private static List<?> marks(Map<String,Object> data) {
        Object raw = data.get("_tombstones");
        return raw == null ? Collections.emptyList() : (List<?>)raw;
    }

    // Call only inside the checked computeAt boundary. Reject malformed or
    // contradictory evidence; do not infer a delete from a shortened array.
    static VerifiedMealRemovals prove(Map<String,Object> base, Map<String,Object> local,
                                      Map<String,Object> remote, long delta) {
        List<?> before = (List<?>)base.get("meals"), here = (List<?>)local.get("meals"),
                after = (List<?>)remote.get("meals"), prior = marks(base), latest = marks(remote);
        if (before.size() != here.size() || !VerifiedBatch.same(prior, marks(local)) ||
            latest.size() < prior.size() || latest.size() - prior.size() > delta ||
            !VerifiedBatch.same(prior, latest.subList(0, prior.size()))) return null;

        Set<String> priorIds = new HashSet<>(), allIds = new HashSet<>(), added = new HashSet<>();
        Set<String> unique = new HashSet<>();
        for (int i = 0; i < latest.size(); ++i) {
            Map<String,Object> mark = R1Json.map(latest.get(i));
            String id = key(mark);
            Object entity = mark.get("entity");
            if (id == null || !ENTITIES.contains(entity) || !unique.add(entity + ":" + id)) return null;
            if (i >= prior.size()) {
                if (!"meals".equals(entity) || mark.size() != 2 || !id.equals(mark.get("id"))) return null;
                added.add(id);
            } else if ("meals".equals(entity)) priorIds.add(id);
            if ("meals".equals(entity)) allIds.add(id);
        }

        VerifiedMealRemovals result = new VerifiedMealRemovals();
        Set<String> known = new HashSet<>(), seen = new HashSet<>();
        for (int i = 0; i < before.size(); ++i) {
            Map<String,Object> row = R1Json.map(before.get(i)), current = R1Json.map(here.get(i));
            String id = key(row);
            if (id != null && (!known.add(id) || priorIds.contains(id))) return null;
            if (id != null && added.contains(id)) {
                if (!ForegroundMealPlan.matchesLocal(row, current, true)) return null;
            } else {
                result.survivors.add(row);
                result.onDevice.add(current);
            }
        }
        // A meal created and deleted while offline can leave only a tombstone.
        // Its creation requires at least one revision beyond the delete(s).
        if (!known.containsAll(added) && delta <= added.size()) return null;
        for (Object entry : after) {
            String id = key(R1Json.map(entry));
            if (id != null && (!seen.add(id) || allIds.contains(id))) return null;
        }
        return result;
    }
}
