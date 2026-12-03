package org.telegram.messenger.spidergram;

public final class SpiderMusicPrefetchBudgetTest {
    private static final long M = 1024 * 1024;
    private static int cases;
    private static void expect(boolean expected, boolean actual) {
        cases++;
        if (expected != actual) throw new AssertionError("case " + cases + ": expected " + expected);
    }
    public static void main(String[] args) {
        long w = SpiderMusicPrefetchBudget.WINDOW_MS;
        SpiderMusicPrefetchBudget budget = new SpiderMusicPrefetchBudget();
        expect(true, budget.reserve(100, true, 12 * M));
        expect(true, budget.reserve(200, true, 12 * M));
        expect(false, budget.reserve(300, true, 1));
        expect(true, budget.reserve(300, false, 8 * M));
        expect(false, budget.reserve(301, false, 1));
        expect(false, budget.reserve(100 + w - 1, true, 1));
        expect(true, budget.reserve(100 + w, true, 12 * M));
        expect(false, budget.reserve(100 + w, true, 1));
        expect(false, budget.reserve(100 + w, false, 1));
        expect(true, budget.reserve(300 + w, false, 8 * M));
        budget = new SpiderMusicPrefetchBudget(budget.serialize(), 301 + w);
        expect(false, budget.reserve(301 + w, false, 1));
        expect(true, budget.reserve(301 + w, true, 12 * M));
        expect(false, budget.reserve(301 + w, true, 1));
        expect(false, budget.reserve(301 + w, true, -1));
        expect(false, budget.reserve(301 + w, false, Long.MAX_VALUE));
        budget = new SpiderMusicPrefetchBudget("broken;99999999,1,123;10,0,-1;" + budget.serialize(), 20);
        expect(true, budget.reserve(20, true, 24 * M));
        expect(true, budget.reserve(20, false, 8 * M));
        expect(false, budget.reserve(20, true, 1));
        expect(false, budget.reserve(20, false, 1));
        SpiderMusicPrefetchBudget many = new SpiderMusicPrefetchBudget();
        for (int i = 0; i < 512; i++) expect(true, many.reserve(20, true, 1));
        expect(false, many.reserve(20, true, 1));
        expect(true, many.reserve(20, false, 8 * M));
        expect(true, many.reserve(20 + w, true, 24 * M));
        System.out.println("SpiderMusicPrefetchBudget: passed " + cases + " rolling-window checks");
    }
}
