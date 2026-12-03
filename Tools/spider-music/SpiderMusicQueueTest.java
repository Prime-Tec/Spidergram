package org.telegram.messenger.spidergram;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.List;
import java.util.Random;

public final class SpiderMusicQueueTest {
    private static void equal(Object expected, Object actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static <T> List<T> direction(List<T> queue, int index, int dir) {
        ArrayList<T> out = new ArrayList<>();
        for (int i = index + dir; i >= 0 && i < queue.size(); i += dir) out.add(queue.get(i));
        return out;
    }

    public static void main(String[] args) {
        List<String> tracks = Arrays.asList("A", "B", "C", "D", "E");
        for (int direction : new int[]{-1, 1}) {
            for (int seed = 0; seed < 100; seed++) {
                Random random = new Random(seed);
                List<String> old = SpiderMusicQueue.shuffle(new ArrayList<>(), tracks, "C", direction, x -> x, random);
                equal(direction > 0 ? 0 : tracks.size() - 1, old.indexOf("C"));
                equal(new HashSet<>(tracks), new HashSet<>(old));
                equal(tracks.size(), old.size());
                String current = old.get(old.indexOf("C") + direction * 2);
                List<String> combined = Arrays.asList("A", "B", "C", "D", "E", "F", "G", "A");
                List<String> updated = SpiderMusicQueue.shuffle(old, combined, current, direction, x -> x, random);
                equal(new HashSet<>(combined), new HashSet<>(updated));
                equal(7, updated.size());
                equal(direction(old, old.indexOf(current), -direction), direction(updated, updated.indexOf(current), -direction));
                ArrayList<String> originalUpcoming = new ArrayList<>(direction(updated, updated.indexOf(current), direction));
                originalUpcoming.remove("F");
                originalUpcoming.remove("G");
                equal(direction(old, old.indexOf(current), direction), originalUpcoming);
                equal(updated, SpiderMusicQueue.shuffle(updated, combined, current, direction, x -> x, random));
                List<String> currentRemoved = new ArrayList<>(combined);
                currentRemoved.removeIf(current::equals);
                equal(false, SpiderMusicQueue.shuffle(updated, currentRemoved, current, direction, x -> x, random).contains(current));
            }
        }
        equal(3, SpiderMusicQueue.next(5, 0, 1, false, i -> i == 3 || i == 4));
        equal(-1, SpiderMusicQueue.next(5, 3, 1, false, i -> i == 0));
        equal(0, SpiderMusicQueue.next(5, 3, 1, true, i -> i == 0));
        equal(4, SpiderMusicQueue.next(5, 0, -1, true, i -> i == 4));
        equal(-1, SpiderMusicQueue.next(5, 1, 1, true, i -> i == 1));
        equal(-1, SpiderMusicQueue.next(2, 0, 1, true, i -> false));
        equal(-1, SpiderMusicQueue.next(1, 0, 1, true, i -> true));
        equal(-1, SpiderMusicQueue.next(5, -1, 1, true, i -> true));
        List<String> differentChats = Arrays.asList("1:-12:54", "1:-13:54");
        equal(new HashSet<>(differentChats), new HashSet<>(SpiderMusicQueue.shuffle(
            new ArrayList<>(), differentChats, differentChats.get(0), 1, x -> x, new Random(1))));
        System.out.println("SpiderMusicQueue: passed 200 seeded shuffle cases and queue edge cases");
    }
}
