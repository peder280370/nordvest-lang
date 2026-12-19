// Spectral norm: the largest singular value of an infinite matrix, by the power method.
public final class Main {
    static final int N = 4000;

    static double a(long i, long j) {
        return 1.0 / (double) ((i + j) * (i + j + 1) / 2 + i + 1);
    }

    static void times(double[] u, double[] out) {
        for (int i = 0; i < N; i++) {
            double sum = 0.0;
            for (int j = 0; j < N; j++) sum += a(i, j) * u[j];
            out[i] = sum;
        }
    }

    static void timesTransposed(double[] u, double[] out) {
        for (int i = 0; i < N; i++) {
            double sum = 0.0;
            for (int j = 0; j < N; j++) sum += a(j, i) * u[j];
            out[i] = sum;
        }
    }

    public static void main(String[] args) {
        double[] u = new double[N], v = new double[N], t = new double[N];
        java.util.Arrays.fill(u, 1.0);
        for (int round = 0; round < 10; round++) {
            times(u, t);
            timesTransposed(t, v);
            times(v, t);
            timesTransposed(t, u);
        }
        double uv = 0.0, vv = 0.0;
        for (int i = 0; i < N; i++) {
            uv += u[i] * v[i];
            vv += v[i] * v[i];
        }
        System.out.printf(java.util.Locale.ROOT, "%.9f%n", Math.sqrt(uv / vv));
    }
}
