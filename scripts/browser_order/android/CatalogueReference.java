package org.hermesmobile.app.local;

/** Deterministic lab control. Returns a row index only, with no authority to act. */
public final class CatalogueReference {
    private CatalogueReference() {}

    /** Return -1 for an incomplete catalogue, no eligible row or tied minimum. */
    public static int select(String[] descriptions, int[] stock, int[] unitPence, int[] shippingPence) {
        if (descriptions == null || stock == null || unitPence == null || shippingPence == null
                || (descriptions.length != 3 && descriptions.length != 4)
                || stock.length != descriptions.length || unitPence.length != descriptions.length
                || shippingPence.length != descriptions.length) {
            throw new IllegalArgumentException("Invalid catalogue shape");
        }

        int winner = -1;
        int lowest = Integer.MAX_VALUE;
        for (int i = 0; i < descriptions.length; i++) {
            boolean blue = "Blue notebook".equals(descriptions[i]);
            if ((!blue && !"Green notebook".equals(descriptions[i]))
                    || stock[i] < 0 || stock[i] > 99
                    || unitPence[i] < 0 || unitPence[i] > 999_999
                    || shippingPence[i] < 0 || shippingPence[i] > 999_999) {
                throw new IllegalArgumentException("Invalid catalogue row");
            }
            if (!blue || stock[i] < 3) continue;
            int total = 3 * unitPence[i] + shippingPence[i];
            if (total < lowest) {
                lowest = total;
                winner = i;
            } else if (total == lowest) {
                winner = -1;
            }
        }
        return descriptions.length == 4 ? winner : -1;
    }
}
