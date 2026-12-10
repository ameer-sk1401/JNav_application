package com.jnav.core.geo;

import java.util.List;

/**
 * Dilution of precision from satellite geometry. Builds the geometry matrix H (one row per
 * satellite: line-of-sight unit vector in ENU plus a clock column), then Q = (H^T H)^-1.
 * PDOP = sqrt(qEE + qNN + qUU), HDOP = sqrt(qEE + qNN), VDOP = sqrt(qUU).
 */
public final class Dop {

    public record Values(double pdop, double hdop, double vdop) {
        public static final Values NONE = new Values(99.9, 99.9, 99.9);
    }

    private Dop() {}

    /** @param azEl list of {azimuthDeg, elevationDeg} for satellites used in the solution */
    public static Values compute(List<double[]> azEl) {
        if (azEl.size() < 4) return Values.NONE;
        double[][] hth = new double[4][4];
        for (double[] ae : azEl) {
            double az = Math.toRadians(ae[0]), el = Math.toRadians(ae[1]);
            double[] row = {
                -Math.cos(el) * Math.sin(az),   // east
                -Math.cos(el) * Math.cos(az),   // north
                -Math.sin(el),                  // up
                1.0                             // receiver clock
            };
            for (int i = 0; i < 4; i++)
                for (int j = 0; j < 4; j++) hth[i][j] += row[i] * row[j];
        }
        double[][] q = invert(hth);
        if (q == null) return Values.NONE;
        double hd = Math.sqrt(Math.max(0, q[0][0] + q[1][1]));
        double vd = Math.sqrt(Math.max(0, q[2][2]));
        double pd = Math.sqrt(Math.max(0, q[0][0] + q[1][1] + q[2][2]));
        return new Values(round1(pd), round1(hd), round1(vd));
    }

    private static double round1(double v) { return Math.min(99.9, Math.round(v * 10) / 10.0); }

    /** Gauss-Jordan inversion with partial pivoting; returns null for a singular matrix. */
    static double[][] invert(double[][] m) {
        int n = m.length;
        double[][] a = new double[n][2 * n];
        for (int i = 0; i < n; i++) {
            System.arraycopy(m[i], 0, a[i], 0, n);
            a[i][n + i] = 1;
        }
        for (int col = 0; col < n; col++) {
            int pivot = col;
            for (int r = col + 1; r < n; r++) if (Math.abs(a[r][col]) > Math.abs(a[pivot][col])) pivot = r;
            if (Math.abs(a[pivot][col]) < 1e-12) return null;
            double[] tmp = a[col]; a[col] = a[pivot]; a[pivot] = tmp;
            double div = a[col][col];
            for (int j = 0; j < 2 * n; j++) a[col][j] /= div;
            for (int r = 0; r < n; r++) {
                if (r == col) continue;
                double factor = a[r][col];
                for (int j = 0; j < 2 * n; j++) a[r][j] -= factor * a[col][j];
            }
        }
        double[][] inv = new double[n][n];
        for (int i = 0; i < n; i++) System.arraycopy(a[i], n, inv[i], 0, n);
        return inv;
    }
}
