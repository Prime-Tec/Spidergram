package org.telegram.messenger.spidergram;

public final class SpiderCatalogDownloadBudgetTest {
    private static final long MIB = 1024L * 1024;
    private static int cases;
    private static void equal(long expected, long actual) {
        if (++cases > 0 && expected != actual) {
            throw new AssertionError("case " + cases + ": expected " + expected + ", got " + actual);
        }
    }
    public static void main(String[] args) {
        long w = SpiderCatalogDownloadBudget.WINDOW_MS;
        SpiderCatalogDownloadBudget b = new SpiderCatalogDownloadBudget();
        equal(-1, b.admit(0, 0));
        equal(-1, b.admit(0, 24 * MIB + 1));
        equal(-1, b.admit(-1, 1));
        equal(0, b.admit(100, 8 * MIB));
        equal(0, b.admit(200, 16 * MIB));
        equal(0, b.admit(300, 24 * MIB));
        equal(190, b.admit(w + 10, 24 * MIB));
        equal(1, b.admit(w + 99, 1));
        equal(0, b.admit(w + 100, 8 * MIB));
        equal(100, b.admit(w + 100, 16 * MIB));
        equal(0, b.admit(w + 200, 16 * MIB));
        equal(0, b.admit(w + 300, 24 * MIB));
        equal(0, b.admit(3 * w, 24 * MIB));
        equal(0, b.admit(3 * w, 24 * MIB));
        equal(w, b.admit(3 * w, 1));
        equal(0, b.admit(4 * w, 1));
        SpiderCatalogDownloadBudget count = new SpiderCatalogDownloadBudget();
        equal(0, count.admit(0, 1));
        equal(0, count.admit(0, 1));
        equal(0, count.admit(0, 1));
        equal(1, count.admit(w - 1, 1));
        equal(0, count.admit(w, 1));
        System.out.println("SpiderCatalogDownloadBudget: passed " + cases + " size and retry checks");
    }
}
