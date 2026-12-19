// Library sort: sorts N pseudo-random integers with the sort the language provides.
#include <stdio.h>
#include <stdlib.h>

#define N 5000000

static int compare(const void *a, const void *b) {
    long x = *(const long *)a, y = *(const long *)b;
    return (x > y) - (x < y);
}

int main(void) {
    long *xs = malloc(N * sizeof(long));
    long seed = 42;
    for (long i = 0; i < N; i++) {
        seed = (seed * 1103515245 + 12345) & 2147483647;
        xs[i] = seed;
    }
    qsort(xs, N, sizeof(long), compare);
    long outOfOrder = 0, check = 0;
    for (long i = 0; i < N; i++) {
        if (i > 0 && xs[i - 1] > xs[i]) outOfOrder++;
        check = (check * 31 + xs[i]) % 1000000007;
    }
    printf("%ld\n%ld\n%ld\n%ld\n", xs[0], xs[N - 1], outOfOrder, check);
    return 0;
}
