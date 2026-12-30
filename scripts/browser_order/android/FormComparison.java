package org.hermesmobile.app.local;

/** Compare complete controller fields with the fixed lab request for three items at pickup B. */
public final class FormComparison {
    private FormComparison() {}

    public static String compare(int quantity, String pickup) {
        if (quantity < 1 || quantity > 99 || !("A".equals(pickup) || "B".equals(pickup))) {
            throw new IllegalArgumentException("Invalid lab order fields");
        }
        if (quantity != 3) return "B".equals(pickup) ? "quantity" : "both";
        return "B".equals(pickup) ? "match" : "pickup";
    }

    public static String explain(int quantity, String pickup) {
        switch (compare(quantity, pickup)) {
            case "match":
                return "The lab order matches the requested quantity of 3 and pickup B.";
            case "quantity":
                return "The lab order shows quantity " + quantity + ". The requested quantity is 3.";
            case "pickup":
                return "The lab order shows pickup " + pickup + ". The request specifies pickup B.";
            case "both":
                return "The lab order shows quantity " + quantity + " and pickup " + pickup
                        + ". The request specifies quantity 3 and pickup B.";
            default:
                throw new AssertionError("Unknown comparison");
        }
    }
}
