// Dot product: the sum of a[i] * b[i] over two arrays of floats, many times over.
// The values are whole numbers, so every sum is exact whatever order it is taken in.
public final class Main {
    static final int N = 100000;
    static final int PASSES = 3000;

    public static void main(String[] args) {
        double[] a = new double[N], b = new double[N];
        for (int i = 0; i < N; i++) { a[i] = (double) (i % 17); b[i] = (double) (i % 13); }
        double total = 0.0, last = 0.0;
        for (int pass = 0; pass < PASSES; pass++) {
            a[pass] += 1.0;
            double sum = 0.0;
            for (int i = 0; i < N; i++) sum += a[i] * b[i];
            total += sum;
            last = sum;
        }
        System.out.printf(java.util.Locale.ROOT, "%.1f%n%.1f%n", total, last);
    }
}
