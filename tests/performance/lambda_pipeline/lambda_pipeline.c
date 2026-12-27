#include <stdio.h>
#include <stdlib.h>
int main(void) {
    long n = 5000000; long *xs = malloc(n * 8);
    for (long i = 0; i < n; i++) xs[i] = i;
    long total = 0;
    for (long round = 0; round < 40; round++) {
        long *ys = malloc(n * 8); for (long i = 0; i < n; i++) ys[i] = xs[i] * 2 + round;
        long *zs = malloc(n * 8); long m = 0; for (long i = 0; i < n; i++) if (ys[i] % 3 == 0) zs[m++] = ys[i];
        long s = 0; for (long i = 0; i < m; i++) s += zs[i];
        total += s; free(ys); free(zs);
    }
    printf("%ld\n", total);
}
