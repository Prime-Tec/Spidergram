package org.telegram.messenger.spidergram;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Random;
import java.util.function.Function;
import java.util.function.IntPredicate;

/** Queue operations shared by playback and read-ahead. No Android dependencies. */
public final class SpiderMusicQueue {
    private SpiderMusicQueue() {}

    // -1 means no eligible track; no scan revisits the currently playing track.
    public static int next(int size, int current, int direction, boolean wrap, IntPredicate eligible) {
        if (size < 2 || current < 0 || current >= size) return -1;
        for (int step = 1; step < size; step++) {
            int index = current + direction * step;
            if (index < 0 || index >= size) {
                if (!wrap) return -1;
                index = Math.floorMod(index, size);
            }
            if (eligible.test(index)) return index;
        }
        return -1;
    }

    /** Keep the existing order and put newly discovered tracks only on the unplayed side. */
    public static <T, K> List<T> shuffle(List<T> old, List<T> tracks, T current, int dir,
                                           Function<T, K> key, Random random) {
        final ArrayList<T> ordered = new ArrayList<>();
        final HashSet<K> seen = new HashSet<>();
        final HashSet<K> available = new HashSet<>();
        for (T track : tracks) available.add(key.apply(track));
        final K currentKey = current == null ? null : key.apply(current);
        final ArrayList<T> added = new ArrayList<>();
        for (T track : old) {
            K k = key.apply(track);
            if (available.contains(k) && seen.add(k)) ordered.add(track);
        }
        int index = -1;
        for (int i = 0; i < ordered.size(); i++) {
            if (key.apply(ordered.get(i)).equals(currentKey)) { index = i; break; }
        }
        if (index < 0 && current != null && available.contains(currentKey)) {
            ordered.clear();
            seen.clear();
            ordered.add(current);
            seen.add(currentKey);
            index = 0;
        }
        for (T track : tracks) if (seen.add(key.apply(track))) added.add(track);
        if (old.isEmpty() || index < 0) Collections.shuffle(added, random);
        if (index < 0) {
            ordered.addAll(added);
        } else {
            for (T track : added) {
                if (dir > 0) {
                    int start = index + 1;
                    ordered.add(start + random.nextInt(ordered.size() - index), track);
                } else {
                    ordered.add(random.nextInt(index + 1), track);
                    index++;
                }
            }
        }
        return ordered;
    }
}
