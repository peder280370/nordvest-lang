// Library sort: sorts N pseudo-random integers with the sort the language provides.
public final class Main {
    static final int N = 5000000;

    public static void main(String[] args) {
        long[] xs = new long[N];
        long seed = 42;
        for (int i = 0; i < N; i++) {
            seed = (seed * 1103515245 + 12345) & 2147483647;
            xs[i] = seed;
        }
        java.util.Arrays.sort(xs);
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
