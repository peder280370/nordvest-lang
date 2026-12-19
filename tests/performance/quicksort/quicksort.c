// Quicksort: sorts N pseudo-random integers with a hand-written quicksort.
#include <stdio.h>
#include <stdlib.h>

#define N 5000000

static void quicksort(long *xs, long lo, long hi) {
    if (lo >= hi) return;
    long pivot = xs[lo + (hi - lo) / 2];
    long i = lo, j = hi;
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

int main(void) {
    long *xs = malloc(N * sizeof(long));
    long seed = 42;
    for (long i = 0; i < N; i++) {
        seed = (seed * 1103515245 + 12345) & 2147483647;
        xs[i] = seed;
    }
    quicksort(xs, 0, N - 1);
    long outOfOrder = 0, check = 0;
    for (long i = 0; i < N; i++) {
        if (i > 0 && xs[i - 1] > xs[i]) outOfOrder++;
        check = (check * 31 + xs[i]) % 1000000007;
    }
    printf("%ld\n%ld\n%ld\n%ld\n", xs[0], xs[N - 1], outOfOrder, check);
    return 0;
}
