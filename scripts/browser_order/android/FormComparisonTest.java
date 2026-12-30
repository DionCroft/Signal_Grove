package org.hermesmobile.app.local;

/** Standalone Java 8 checks for all 198 complete forms and malformed inputs. */
public final class FormComparisonTest {
    private static void expect(String expected, String actual) {
        if (!expected.equals(actual)) throw new AssertionError("Expected " + expected + ", received " + actual);
    }

    private static void reject(Runnable call) {
        try {
            call.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError("Accepted invalid lab fields");
    }

    private static void invalid(int quantity, String pickup) {
        reject(() -> FormComparison.compare(quantity, pickup));
        reject(() -> FormComparison.explain(quantity, pickup));
    }

    public static void main(String[] args) {
        for (int quantity = 1; quantity <= 99; quantity++) {
            expect(quantity == 3 ? "pickup" : "both", FormComparison.compare(quantity, new String("A")));
            expect(quantity == 3 ? "match" : "quantity", FormComparison.compare(quantity, new String("B")));
        }
        expect("The lab order matches the requested quantity of 3 and pickup B.", FormComparison.explain(3, "B"));
        expect("The lab order shows quantity 1. The requested quantity is 3.", FormComparison.explain(1, "B"));
        expect("The lab order shows pickup A. The request specifies pickup B.", FormComparison.explain(3, "A"));
        expect("The lab order shows quantity 99 and pickup A. The request specifies quantity 3 and pickup B.",
                FormComparison.explain(99, "A"));

        for (int q : new int[]{Integer.MIN_VALUE, -1, 0, 100, Integer.MAX_VALUE}) invalid(q, "B");
        for (String p : new String[]{null, "", "a", "b", "C", " B", "B ", "AB", "A\nB"}) invalid(3, p);
        System.out.println("Passed 198 form comparisons, four descriptions and 14 invalid inputs on both methods.");
    }
}
