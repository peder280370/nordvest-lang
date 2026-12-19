// Matrix multiplication: the product of two N x N matrices of floats, stored by rows.
#include <stdio.h>
#include <stdlib.h>

#define N 1000

int main(void) {
    double *a = malloc(N * N * sizeof(double)), *b = malloc(N * N * sizeof(double)), *c = calloc(N * N, sizeof(double));
    for (long i = 0; i < N * N; i++) {
        a[i] = (double)((i / N * 31 + i % N * 17) % 100) / 100.0;
        b[i] = (double)((i / N * 13 + i % N * 7) % 100) / 100.0;
    }
    for (long i = 0; i < N; i++) {
        long row = i * N;
        for (long k = 0; k < N; k++) {
            double aik = a[row + k];
            long other = k * N;
            for (long j = 0; j < N; j++) c[row + j] += aik * b[other + j];
        }
    }
    double sum = 0.0;
    for (long i = 0; i < N * N; i++) sum += c[i];
    printf("%.3f\n%.3f\n", sum, c[N * N - 1]);
    return 0;
}
