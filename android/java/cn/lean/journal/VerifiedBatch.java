package cn.lean.journal;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Instant;
import java.util.*;

/** Multi-lane replay over a single authenticated snapshot. No persistence or network calls. */
final class VerifiedBatch {
    private VerifiedBatch() {}
    private static final List<String> TABLES = Arrays.asList(
        "exercises", "weights", "customFoods", "customExercises", "feed", "favorites");
    private static final List<String> SETTINGS = Arrays.asList("profile", "goalHistory");
    private static final String MARKERS = "_tombstones";
    private static final BigDecimal MAX_NUMBER = BigDecimal.valueOf(RebuiltSync.SAFE_REV);

    private static BigDecimal decimal(Object value) {
        if (value instanceof BigDecimal) return (BigDecimal)value;
        if (value instanceof BigInteger) return new BigDecimal((BigInteger)value);
        if (value instanceof Byte || value instanceof Short || value instanceof Integer || value instanceof Long)
            return BigDecimal.valueOf(((Number)value).longValue());
        if (value instanceof Double || value instanceof Float) {
            if (Double.isFinite(((Number)value).doubleValue())) return new BigDecimal(value.toString());
        }
        return null;
    }

    static boolean bounded(Object value) {
        BigDecimal d = decimal(value);
        return d != null && d.signum() >= 0 && d.compareTo(MAX_NUMBER) <= 0;
    }

    /** Compare JSON without double conversion. In particular false != 0 and missing != null. */
    static boolean same(Object a, Object b) {
        if (a == null || b == null) return a == b;
        if (a instanceof Number || b instanceof Number) {
            BigDecimal x = decimal(a), y = decimal(b);
            return x != null && y != null && x.compareTo(y) == 0;
        }
        if (a instanceof Map && b instanceof Map) {
            Map<?,?> x = (Map<?,?>)a, y = (Map<?,?>)b;
            if (x.size() != y.size()) return false;
            for (Map.Entry<?,?> e : x.entrySet()) {
                if (!(e.getKey() instanceof String) || !y.containsKey(e.getKey()) ||
                    !same(e.getValue(), y.get(e.getKey()))) return false;
            }
            return true;
        }
        if (a instanceof List && b instanceof List) {
            List<?> x = (List<?>)a, y = (List<?>)b;
            if (x.size() != y.size()) return false;
            for (int i = 0; i < x.size(); i++) if (!same(x.get(i), y.get(i))) return false;
            return true;
        }
        return (a instanceof Boolean || a instanceof String) && a.equals(b);
    }
    private static boolean slot(Map<String,Object> a, Map<String,Object> b, String key) {
        return a.containsKey(key) == b.containsKey(key) && same(a.get(key), b.get(key));
    }

    static int merge(Map<String,Object> base, Map<String,Object> local, Map<String,Object> remote,
                     Map<String,Object> output, Instant started, Instant now) {
        for (Map<String,Object> doc : Arrays.asList(base, local, remote)) {
            if (!Arrays.asList(3L, 3).contains(doc.get("version"))) return -1;
            for (String key : TABLES) {
                if ((doc.containsKey(key) || "exercises".equals(key) || "weights".equals(key) ||
                    "customFoods".equals(key)) && !(doc.get(key) instanceof List)) return -1;
            }
        }
        Set<String> union = new LinkedHashSet<>(base.keySet());
        union.addAll(remote.keySet());
        for (String key : union) {
            if ("meals".equals(key) || MARKERS.equals(key) || SETTINGS.contains(key) || TABLES.contains(key)) continue;
            // No remote extension changes. Keep opaque per-device fields as-is.
            if (!slot(base, remote, key)) return -1;
        }
        if (!settings(base, local, remote, output, started, now)) return -1;
        int added = 0;
        for (String key : TABLES) {
            if (slot(base, remote, key)) continue;
            if (!slot(base, local, key)) return -1;
            int count = replayTable(key, base, remote, output);
            if (count < 0) return -1;
            added += count;
        }
        return added;
    }

    // The profile/goal validator must see precisely those two groups, not be
    // blocked by unrelated meals. Never use a fabricated wall time or copy an
    // entire remote profile on top of a user's private preferences.
    private static boolean settings(Map<String,Object> base, Map<String,Object> local,
                                    Map<String,Object> remote, Map<String,Object> output,
                                    Instant started, Instant now) {
        Map<String,Object> left = new LinkedHashMap<>(), right = new LinkedHashMap<>();
        for (String key : SETTINGS) {
            if (slot(base, remote, key)) continue;
            if (base.containsKey(key)) left.put(key, base.get(key));
            if (!remote.containsKey(key) || !(remote.get(key) instanceof Map)) return false;
            Map<String,Object> prior = base.containsKey(key) ? R1Json.map(base.get(key)) : Collections.emptyMap();
            Map<String,Object> proposed = new LinkedHashMap<>(R1Json.map(remote.get(key)));
            for (String name : prior.keySet()) {
                if (slot(prior, proposed, name)) proposed.put(name, prior.get(name));
            }
            right.put(key, proposed);
        }
        if (right.isEmpty()) return true;
        if (ForegroundSettingsPlan.compute(left, left, right, started, now) == null) return false;
        for (String key : right.keySet()) {
            Map<String,Object> prior = left.containsKey(key) ? R1Json.map(left.get(key)) : Collections.emptyMap();
            Map<String,Object> proposed = R1Json.map(right.get(key));
            Map<String,Object> here = local.containsKey(key) ? R1Json.map(local.get(key)) : Collections.emptyMap();
            Map<String,Object> merged = new LinkedHashMap<>(here);
            for (String name : proposed.keySet()) {
                if (slot(prior, proposed, name)) continue;
                if (!slot(prior, here, name)) return false;
                merged.put(name, proposed.get(name));
            }
            output.put(key, merged);
        }
        return true;
    }

    /**
     * Replay the original six typed projections. No deletion for these tables.
     * Allow one or more appends (feed can prepend), or exact in-place edits.
     * Limit work in long gaps: the original validators scan the table per edit.
     */
    private static int replayTable(String key, Map<String,Object> base,
                                   Map<String,Object> remote, Map<String,Object> output) {
        if (!(remote.get(key) instanceof List)) return -1;
        List<?> previous = base.containsKey(key) ? (List<?>)base.get(key) : Collections.emptyList();
        List<?> fresh = (List<?>)remote.get(key);
        int added = fresh.size() - previous.size();
        if (added < 0 || fresh.isEmpty() || !stable(fresh) || !stable(previous)) return -1;
        Map<String,Object> working = new LinkedHashMap<>(base);
        if (!base.containsKey(key)) working.put(key, previous);
        // New favorites must not silently change how a food template is linked.
        if ("customFoods".equals(key) && !slot(base, remote, "favorites")) {
            Set<Object> linked = new HashSet<>((List<?>)remote.get("favorites"));
            for (Object name : (List<?>)base.getOrDefault("favorites", Collections.emptyList())) linked.remove(name);
            for (Object row : fresh) if (linked.contains(R1Json.map(row).get("n"))) return -1;
        }
        boolean prepend = "feed".equals(key) && added > 0 &&
            same(previous, fresh.subList(added, fresh.size()));
        int offset = prepend ? added : 0;
        long work = 0;
        for (int i = 0; i < previous.size(); ++i) {
            Object oldRow = previous.get(i), newRow = fresh.get(offset + i);
            if (same(oldRow, newRow)) continue;
            if ("favorites".equals(key) || !(oldRow instanceof Map) || !(newRow instanceof Map)) return -1;
            if ((work += fresh.size()) > 2000000L) return -1;
            Map<String,Object> oldFields = SevenRecordProjection.businessRow(key, R1Json.map(oldRow));
            Map<String,Object> fields = SevenRecordProjection.businessRow(key, R1Json.map(newRow));
            working = SevenRecordProjection.overlay(working, key, oldFields, fields, false);
            if (working == null) return -1;
        }
        for (int j = 0; j < added; j++) {
            if ((work += fresh.size()) > 2000000L) return -1;
            Object newRow = fresh.get(prepend ? added - j - 1 : previous.size() + j);
            Object fields = "favorites".equals(key) ? newRow : SevenRecordProjection.businessRow(key, R1Json.map(newRow));
            working = SevenRecordProjection.overlay(working, key, null, fields, prepend);
            if (working == null) return -1;
        }
        if (!same(working.get(key), fresh)) return -1;
        output.put(key, working.get(key));
        return added;
    }

    private static boolean stable(List<?> rows) {
        Set<String> ids = new HashSet<>();
        for (Object value : rows) {
            if (value instanceof String) continue;
            if (!(value instanceof Map)) return false;
            Object id = R1Json.map(value).get("id");
            if (VerifiedMealRemovals.uuid(id) && !ids.add(((String)id).toLowerCase(Locale.ROOT))) return false;
        }
        return true;
    }
}
