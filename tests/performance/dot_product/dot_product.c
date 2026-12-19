/* Dot product: the sum of a[i] * b[i] over two arrays of floats, many times over.
 * The values are whole numbers, so every sum is exact whatever order it is taken in. */
#include <stdio.h>
#include <stdlib.h>

#define N 100000
#define PASSES 3000

int main(void) {
    double *a = malloc(N * sizeof(double)), *b = malloc(N * sizeof(double));
    for (long i = 0; i < N; i++) { a[i] = (double)(i % 17); b[i] = (double)(i % 13); }
    double total = 0.0, last = 0.0;
    for (long pass = 0; pass < PASSES; pass++) {
        a[pass] += 1.0;
        double sum = 0.0;
        for (long i = 0; i < N; i++) sum += a[i] * b[i];
        total += sum;
        last = sum;
    }
    printf("%.1f\n%.1f\n", total, last);
    return 0;
}
