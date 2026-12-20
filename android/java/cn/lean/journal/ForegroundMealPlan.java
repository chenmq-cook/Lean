package cn.lean.journal;

import java.time.Instant;
import java.util.*;
import static cn.lean.journal.AndroidR1Foreground.Notice.Code;

/**
 * Pure receive-side proof. Called only for a native authenticated GET and a
 * pinned, clean journal. It does not authorize a GET, a local CAS or a send.
 */
final class ForegroundMealPlan {
    private static final Set<String> AMOUNTS = new HashSet<>(Arrays.asList(
        "servings", "grams", "kcal", "carbs", "fat", "protein"));
    private static final Set<String> FIELDS = new HashSet<>(Arrays.asList(
        "id", "name", "meal", "date", "unit", "ts", "servings", "grams", "kcal", "carbs", "fat", "protein"));

    static final class Plan {
        final Code kind;
        final int added;
        final Map<String,Object> candidate;
        Plan(Code kind, int added, Map<String,Object> candidate) {
            this.kind = kind; this.added = added; this.candidate = candidate;
        }
    }

    static Plan compute(AndroidR1Foreground.Binding binding, AndroidR1Foreground.Binding baseScope,
                        long baseRevision, Map<String,Object> base, Map<String,Object> local,
                        long remoteRevision, Map<String,Object> remote, boolean localPending, boolean localClean) {
        return computeAt(binding, baseScope, baseRevision, base, local, remoteRevision,
                         remote, localPending, localClean, null, null);
    }

    static Plan computeAt(AndroidR1Foreground.Binding binding, AndroidR1Foreground.Binding baseScope,
                          long baseRevision, Map<String,Object> base, Map<String,Object> local,
                          long remoteRevision, Map<String,Object> remote, boolean localPending, boolean localClean,
                          Instant readStarted, Instant now) {
        try {
            if (binding == null || !binding.equals(baseScope) || baseRevision < 0 ||
                remoteRevision < baseRevision || remoteRevision > RebuiltSync.SAFE_REV ||
                base == null || local == null || remote == null ||
                (now == null) != (readStarted == null) || (now != null && now.isBefore(readStarted))) return review();
            if (localPending) return new Plan(Code.LOCAL_PENDING, 0, null);
            if (!localClean || (remoteRevision == baseRevision && !VerifiedBatch.same(base, remote))) return review();

            // Prove all lanes before returning even one changed row. Nothing here mutates an input.
            VerifiedMealRemovals proof = VerifiedMealRemovals.prove(base, local, remote,
                                                                    remoteRevision - baseRevision);
            if (proof == null) return review();
            List<?> after = (List<?>) remote.get("meals");
            int retained = proof.survivors.size();
            if (after.size() < retained) return review();
            List<Object> rows = new ArrayList<>(after.size());
            for (int i = 0; i < retained; i++) {
                Map<String,Object> previous = proof.survivors.get(i);
                Map<String,Object> here = proof.onDevice.get(i);
                Map<String,Object> incoming = R1Json.map(after.get(i));
                if (!matchesLocal(previous, here, false)) return review();
                Map<String,Object> next = overlay(binding.owner, previous, here, incoming);
                if (next == null) return review();
                rows.add(next);
            }
            for (int i = retained; i < after.size(); i++) {
                Map<String,Object> incoming = R1Json.map(after.get(i));
                if (!VerifiedMealRemovals.uuid(incoming.get("id")) || !noPhoto(incoming)) return review();
                for (String key : incoming.keySet()) if (!FIELDS.contains(key) && !"photo".equals(key)) return review();
                if (!valid(binding.owner, incoming)) return review();
                rows.add(incoming);
            }
            Map<String,Object> next = new LinkedHashMap<>(local);
            next.put("meals", rows);
            // The validated marker prefix can never shrink. Preserve the exact
            // shape from GET too: legacy PUT normalizes null markers to [].
            if (remote.containsKey("_tombstones")) next.put("_tombstones", remote.get("_tombstones"));
            else next.remove("_tombstones");
            int other = VerifiedBatch.merge(base, local, remote, next, readStarted, now);
            if (other < 0) return review();
            if (VerifiedBatch.same(base, remote)) return new Plan(Code.CURRENT, 0, null);
            return new Plan(Code.APPLIED, after.size() - retained + other, next);
        } catch (RuntimeException malformed) {
            return review();
        }
    }

    private static Plan review() { return new Plan(Code.REVIEW, 0, null); }

    private static boolean noPhoto(Map<String,Object> row) {
        return row.get("photo") == null || "".equals(row.get("photo"));
    }

    // Never discard a private attachment, an unreviewed local-only field or an
    // independent edit. On a surviving meal these opaque additions can be kept.
    static boolean matchesLocal(Map<String,Object> previous, Map<String,Object> here, boolean removing) {
        if (!noPhoto(previous)) return false; // local photo is private; tombstone removal may discard its reference
        for (String key : previous.keySet()) {
            if ("photo".equals(key)) continue;
            if (!here.containsKey(key) || !VerifiedBatch.same(previous.get(key), here.get(key))) return false;
        }
        for (String key : here.keySet()) {
            if (!previous.containsKey(key) && !"photo".equals(key) && (removing || FIELDS.contains(key))) return false;
        }
        return true;
    }

    private static boolean valid(String owner, Map<String,Object> row) {
        Map<String,Object> known = SevenRecordProjection.businessRow("meals", row);
        for (String key : AMOUNTS) {
            // Explicit null means unknown, not zero. Do not materialize or erase it.
            if (known.get(key) == null) known.remove(key);
            else if (!VerifiedBatch.bounded(known.get(key))) return false;
        }
        if (known.containsKey("ts") && !VerifiedBatch.bounded(known.get("ts"))) return false;
        if (!(known.get("name") instanceof String) || ((String)known.get("name")).length() > 240) return false;
        return NativeRecordGate.valid(new NativeRecordGate.Edit(owner, (String)known.get("id"),
                                                                 0, null, known, false, false));
    }

    private static Map<String,Object> overlay(String owner, Map<String,Object> previous,
                                               Map<String,Object> here, Map<String,Object> incoming) {
        if (VerifiedBatch.same(previous, incoming)) return here;
        Object id = previous.get("id");
        if (!VerifiedMealRemovals.uuid(id) || !id.equals(incoming.get("id")) || !noPhoto(incoming) ||
            !incoming.keySet().containsAll(previous.keySet())) return null;
        Map<String,Object> composed = new LinkedHashMap<>(here);
        for (String key : incoming.keySet()) {
            if (previous.containsKey(key) && VerifiedBatch.same(previous.get(key), incoming.get(key))) continue;
            if ("name".equals(key)) {
                if (!(previous.get(key) instanceof String) || ((String)previous.get(key)).trim().isEmpty()) return null;
            } else if (!AMOUNTS.contains(key) || !VerifiedBatch.bounded(incoming.get(key))) return null;
            else if (!"servings".equals(key) && previous.get(key) == null &&
                     VerifiedBatch.same(incoming.get(key), 0)) return null; // Missing historical nutrition is not zero.
            composed.put(key, incoming.get(key));
        }
        return valid(owner, incoming) ? composed : null;
    }
}
