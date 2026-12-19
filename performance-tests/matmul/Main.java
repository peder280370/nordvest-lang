// Matrix multiplication: the product of two N x N matrices of floats, stored by rows.
public final class Main {
    static final int N = 1000;

    public static void main(String[] args) {
        double[] a = new double[N * N], b = new double[N * N], c = new double[N * N];
        for (int i = 0; i < N * N; i++) {
            a[i] = (double) ((i / N * 31 + i % N * 17) % 100) / 100.0;
            b[i] = (double) ((i / N * 13 + i % N * 7) % 100) / 100.0;
        }
        for (int i = 0; i < N; i++) {
            int row = i * N;
            for (int k = 0; k < N; k++) {
                double aik = a[row + k];
                int other = k * N;
                for (int j = 0; j < N; j++) c[row + j] += aik * b[other + j];
            }
        }
        double sum = 0.0;
        for (int i = 0; i < N * N; i++) sum += c[i];
        System.out.printf(java.util.Locale.ROOT, "%.3f%n%.3f%n", sum, c[N * N - 1]);
    }
}
