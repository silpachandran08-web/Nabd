package com.nabd.edge;

/** ACC-054: the only position this Edge ever stores for demand, cut to 5 characters (a cell of about 5 km) before it reaches a table. */
final class Geohash {

    private static final String BASE32 = "0123456789bcdefghjkmnpqrstuvwxyz";

    private Geohash() {
    }

    static String encode5(double lat, double lng) {
        double[] latR = {-90, 90}, lngR = {-180, 180};
        StringBuilder out = new StringBuilder(5);
        boolean evenBit = true;
        int bit = 0, ch = 0;
        while (out.length() < 5) {
            double[] r = evenBit ? lngR : latR;
            double v = evenBit ? lng : lat;
            double mid = (r[0] + r[1]) / 2;
            ch <<= 1;
            if (v >= mid) {
                ch |= 1;
                r[0] = mid;
            } else {
                r[1] = mid;
            }
            evenBit = !evenBit;
            if (++bit == 5) {
                out.append(BASE32.charAt(ch));
                bit = 0;
                ch = 0;
            }
        }
        return out.toString();
    }
}
