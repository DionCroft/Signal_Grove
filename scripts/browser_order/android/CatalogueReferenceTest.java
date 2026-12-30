package org.hermesmobile.app.local;

/** Plain Java 8 control checks. The last column is the independently tabulated eligible total. */
public final class CatalogueReferenceTest {
    private static final String BLUE = "Blue notebook";
    private static final String GREEN = "Green notebook";
    // Blue flag, stock, unit pence, shipping pence, expected total (-1 means ineligible).
    private static final int[][] ROWS = {
        {0, 99, 0, 0, -1},
        {1, 0, 0, 0, -1},
        {1, 2, 1, 1, -1},
        {1, 3, 0, 0, 0},
        {1, 3, 175, 125, 650},
        {1, 8, 205, 0, 615},
        {1, 3, 200, 15, 615},
        {1, 4, 130, 199, 589},
        {1, 99, 999_999, 999_999, 3_999_996},
        {1, 3, 999_999, 999_998, 3_999_995}
    };

    private static int combinations(int count) {
        int limit = 1;
        for (int i = 0; i < count; i++) limit *= ROWS.length;
        for (int test = 0; test < limit; test++) {
            String[] descriptions = new String[count];
            int[] stock = new int[count], units = new int[count], shipping = new int[count];
            int[] totals = new int[count];
            int code = test;
            for (int i = 0; i < count; i++) {
                int[] row = ROWS[code % ROWS.length];
                code /= ROWS.length;
                descriptions[i] = row[0] == 1 ? BLUE : GREEN;
                stock[i] = row[1];
                units[i] = row[2];
                shipping[i] = row[3];
                totals[i] = row[4];
            }
            int expected = -1;
            if (count == 4) {
                for (int i = 0; i < count; i++) {
                    boolean strictlyCheapest = totals[i] >= 0;
                    for (int j = 0; j < count; j++) {
                        if (j != i && totals[j] >= 0 && totals[j] <= totals[i]) strictlyCheapest = false;
                    }
                    if (strictlyCheapest) expected = i;
                }
            }
            if (CatalogueReference.select(descriptions, stock, units, shipping) != expected) {
                throw new AssertionError("Wrong choice for row count " + count + ", case " + test);
            }
        }
        return limit;
    }

    private static void reject(String[] descriptions, int[] stock, int[] units, int[] shipping) {
        try {
            CatalogueReference.select(descriptions, stock, units, shipping);
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Malformed catalogue was accepted");
    }

    public static void main(String[] args) {
        int tested = combinations(3) + combinations(4);
        for (int size : new int[] {0, 1, 2, 5}) {
            String[] names = new String[size];
            java.util.Arrays.fill(names, BLUE);
            reject(names, new int[size], new int[size], new int[size]);
        }
        for (int size : new int[] {3, 4}) {
            String[] names = new String[size];
            java.util.Arrays.fill(names, BLUE);
            int[] valid = new int[size];
            int[] mismatch = new int[7 - size];
            reject(null, valid, valid, valid);
            for (int[] invalid : new int[][] {null, mismatch}) {
                reject(names, invalid, valid, valid);
                reject(names, valid, invalid, valid);
                reject(names, valid, valid, invalid);
            }
            for (String invalid : new String[] {null, "", "blue notebook", BLUE + " "}) {
                names[size - 1] = invalid;
                reject(names, valid, valid, valid);
            }
            // Even a green row in an incomplete view must be validated.
            names[size - 1] = GREEN;
            int[] bad = new int[size];
            for (int value : new int[] {-1, 100, Integer.MAX_VALUE}) {
                bad[size - 1] = value;
                reject(names, bad, valid, valid);
            }
            for (int value : new int[] {-1, 1_000_000, Integer.MAX_VALUE}) {
                bad[size - 1] = value;
                reject(names, valid, bad, valid);
                reject(names, valid, valid, bad);
            }
        }
        System.out.println("Passed " + tested + " catalogues and malformed input controls");
    }
}
