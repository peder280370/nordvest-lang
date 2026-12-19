// Fannkuch: for every permutation of 0..N-1, reverse the first k+1 elements, k being
// the first element, until a 0 leads. Prints a checksum and the largest number of reversals.
#include <stdio.h>

#define N 11

int main(void) {
    long perm[N], perm1[N], count[N];
    long maxFlips = 0, permCount = 0, checksum = 0;
    long r = N;
    for (long i = 0; i < N; i++) { perm[i] = 0; perm1[i] = i; count[i] = 0; }
    for (;;) {
        while (r != 1) { count[r - 1] = r; r--; }
        for (long i = 0; i < N; i++) perm[i] = perm1[i];
        long flips = 0;
        long k = perm[0];
        while (k != 0) {
            long half = (k + 1) / 2;
            for (long i = 0; i < half; i++) {
                long t = perm[i];
                perm[i] = perm[k - i];
                perm[k - i] = t;
            }
            flips++;
            k = perm[0];
        }
        if (flips > maxFlips) maxFlips = flips;
        if (permCount % 2 == 0) checksum += flips; else checksum -= flips;
        for (;;) {
            if (r == N) {
                printf("%ld\n%ld\n", checksum, maxFlips);
                return 0;
            }
            long first = perm1[0];
            for (long i = 0; i < r; i++) perm1[i] = perm1[i + 1];
            perm1[r] = first;
            count[r]--;
            if (count[r] > 0) break;
            r++;
        }
        permCount++;
    }
}
