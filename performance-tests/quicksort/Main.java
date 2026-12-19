// Quicksort: sorts N pseudo-random integers with a hand-written quicksort.
public final class Main {
    static final int N = 5000000;

    static void quicksort(long[] xs, int lo, int hi) {
        if (lo >= hi) return;
        long pivot = xs[lo + (hi - lo) / 2];
        int i = lo, j = hi;
        while (i <= j) {
            while (xs[i] < pivot) i++;
            while (xs[j] > pivot) j--;
            if (i <= j) {
                long t = xs[i];
                xs[i] = xs[j];
                xs[j] = t;
                i++;
                j--;
            }
        }
        quicksort(xs, lo, j);
        quicksort(xs, i, hi);
    }

    public static void main(String[] args) {
        long[] xs = new long[N];
        long seed = 42;
        for (int i = 0; i < N; i++) {
            seed = (seed * 1103515245 + 12345) & 2147483647;
            xs[i] = seed;
        }
        quicksort(xs, 0, N - 1);
        long outOfOrder = 0, check = 0;
        for (int i = 0; i < N; i++) {
            if (i > 0 && xs[i - 1] > xs[i]) outOfOrder++;
            check = (check * 31 + xs[i]) % 1000000007;
        }
        System.out.println(xs[0]);
        System.out.println(xs[N - 1]);
        System.out.println(outOfOrder);
        System.out.println(check);
    }
}
