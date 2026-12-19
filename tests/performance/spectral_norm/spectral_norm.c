// Spectral norm: the largest singular value of an infinite matrix, by the power method.
#include <math.h>
#include <stdio.h>
#include <stdlib.h>

#define N 4000

static inline double a(long i, long j) {
    return 1.0 / (double)((i + j) * (i + j + 1) / 2 + i + 1);
}

static void times(const double *u, double *out) {
    for (long i = 0; i < N; i++) {
        double sum = 0.0;
        for (long j = 0; j < N; j++) sum += a(i, j) * u[j];
        out[i] = sum;
    }
}

static void times_transposed(const double *u, double *out) {
    for (long i = 0; i < N; i++) {
        double sum = 0.0;
        for (long j = 0; j < N; j++) sum += a(j, i) * u[j];
        out[i] = sum;
    }
}

int main(void) {
    double *u = malloc(N * sizeof(double)), *v = malloc(N * sizeof(double)), *t = malloc(N * sizeof(double));
    for (int i = 0; i < N; i++) { u[i] = 1.0; v[i] = 0.0; t[i] = 0.0; }
    for (int round = 0; round < 10; round++) {
        times(u, t);
        times_transposed(t, v);
        times(v, t);
        times_transposed(t, u);
    }
    double uv = 0.0, vv = 0.0;
    for (int i = 0; i < N; i++) {
        uv += u[i] * v[i];
        vv += v[i] * v[i];
    }
    printf("%.9f\n", sqrt(uv / vv));
    return 0;
}
