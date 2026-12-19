// Fannkuch: for every permutation of 0..N-1, reverse the first k+1 elements, k being
// the first element, until a 0 leads. Prints a checksum and the largest number of reversals.
public final class Main {
    static final int N = 11;

    public static void main(String[] args) {
        long[] perm = new long[N], perm1 = new long[N], count = new long[N];
        long maxFlips = 0, permCount = 0, checksum = 0;
        int r = N;
        for (int i = 0; i < N; i++) perm1[i] = i;
        for (;;) {
            while (r != 1) { count[r - 1] = r; r--; }
            for (int i = 0; i < N; i++) perm[i] = perm1[i];
            long flips = 0;
            int k = (int) perm[0];
            while (k != 0) {
                int half = (k + 1) / 2;
                for (int i = 0; i < half; i++) {
                    long t = perm[i];
                    perm[i] = perm[k - i];
                    perm[k - i] = t;
                }
                flips++;
                k = (int) perm[0];
            }
            if (flips > maxFlips) maxFlips = flips;
            if (permCount % 2 == 0) checksum += flips; else checksum -= flips;
            for (;;) {
                if (r == N) {
                    System.out.println(checksum);
                    System.out.println(maxFlips);
                    return;
                }
                long first = perm1[0];
                for (int i = 0; i < r; i++) perm1[i] = perm1[i + 1];
                perm1[r] = first;
                count[r]--;
                if (count[r] > 0) break;
                r++;
            }
            permCount++;
        }
    }
}
