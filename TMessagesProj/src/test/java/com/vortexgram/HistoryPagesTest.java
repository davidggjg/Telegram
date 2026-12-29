package com.vortexgram;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;
import java.util.stream.Collectors;
import java.util.stream.IntStream;

public class HistoryPagesTest {

    /** Counts places the way messages.getHistory does: 0 is the newest message older than offsetId. */
    private static ArrayList<Integer> server(TreeSet<Integer> history, int offsetId, int addOffset, int limit) {
        ArrayList<Integer> newestFirst = new ArrayList<>(history.descendingSet());
        int base = (int) newestFirst.stream().filter(id -> id >= offsetId).count();
        int from = Math.max(0, base + addOffset);
        int to = Math.max(from, Math.min(newestFirst.size(), base + addOffset + limit));
        return new ArrayList<>(newestFirst.subList(from, to));
    }

    private static TreeSet<Integer> history(int last, Integer... deleted) {
        TreeSet<Integer> ids = IntStream.rangeClosed(1, last).boxed().collect(Collectors.toCollection(TreeSet::new));
        ids.removeAll(List.of(deleted));
        return ids;
    }

    private static ArrayList<Integer> newer(TreeSet<Integer> history, int shown, int count) {
        ArrayList<Integer> page = server(history, shown, -count - 1, HistoryPages.newerLimit(shown, count));
        HistoryPages.trimNewer(page, id -> id, shown, count);
        return page;
    }

    @Test
    public void theUsualRequestSkipsTheMessageAfterADeletedOne() {
        assertEquals(61, (int) server(history(200, 60), 60, -51, 50).stream().min(Integer::compare).orElse(0) - 1);
    }

    @Test
    public void nothingIsSkippedAfterADeletedMessage() {
        ArrayList<Integer> page = newer(history(200, 60), 60, 50);
        assertEquals(50, page.size());
        assertEquals(110, (int) page.get(0));
        assertEquals(61, (int) page.get(49));
    }

    @Test
    public void nothingIsRepeatedAfterAnExistingMessage() {
        ArrayList<Integer> page = newer(history(200), 60, 50);
        assertEquals(50, page.size());
        assertEquals(110, (int) page.get(0));
        assertEquals(61, (int) page.get(49));
    }

    @Test
    public void walkingToTheEndFindsEveryMessage() {
        TreeSet<Integer> history = history(500, 60, 110, 111, 160, 499, 500);
        int shown = 60;
        TreeSet<Integer> seen = new TreeSet<>();
        for (int request = 0; request < 50; request++) {
            ArrayList<Integer> page = newer(history, shown, 50);
            if (page.isEmpty()) {
                break;
            }
            seen.addAll(page);
            shown = page.get(0);
        }
        assertEquals(new TreeSet<>(history.tailSet(61)), seen);
    }

    @Test
    public void nothingNewIsAnEmptyPage() {
        assertTrue(newer(history(200), 200, 50).isEmpty());
        assertTrue(newer(history(200, 200), 200, 50).isEmpty());
    }
}
