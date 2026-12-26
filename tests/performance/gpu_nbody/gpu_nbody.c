// Gravity between every pair of N bodies, STEPS times, in single precision: the bodies
// are shared out over all cores. A body is four floats: where it is, and its mass.
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

#define N 32768
#define STEPS 10
#define DT 0.01f

static float *pos, *vel, *acc;
static atomic_long next_body;

static void *worker(void *unused) {
    (void)unused;
    for (;;) {
        long from = atomic_fetch_add(&next_body, 64);
        if (from >= N) break;
        for (long i = from; i < from + 64 && i < N; i++) {
            float px = pos[4 * i], py = pos[4 * i + 1], pz = pos[4 * i + 2];
            float ax = 0.0f, ay = 0.0f, az = 0.0f;
            for (long j = 0; j < N; j++) {
                float dx = pos[4 * j] - px, dy = pos[4 * j + 1] - py, dz = pos[4 * j + 2] - pz;
                float r2 = dx * dx + dy * dy + dz * dz + 0.01f;
                float s = pos[4 * j + 3] / (r2 * sqrtf(r2));
                ax += dx * s; ay += dy * s; az += dz * s;
            }
            acc[4 * i] = ax; acc[4 * i + 1] = ay; acc[4 * i + 2] = az; acc[4 * i + 3] = 0.0f;
        }
    }
    return NULL;
}

int main(void) {
    pos = malloc(sizeof(float) * 4 * N);
    vel = calloc(4 * N, sizeof(float));
    acc = malloc(sizeof(float) * 4 * N);
    long seed = 42;
    for (long i = 0; i < N; i++) {
        for (int k = 0; k < 3; k++) {
            seed = (seed * 1103515245 + 12345) % 2147483648;
            pos[4 * i + k] = (float)(seed / 1024 % 2048) / 1024.0f - 1.0f;
        }
        pos[4 * i + 3] = 1.0f / (float)N;
    }
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;
    if (cores > 256) cores = 256;
    pthread_t threads[256];
    for (int step = 0; step < STEPS; step++) {
        atomic_store(&next_body, 0);
        for (long i = 0; i < cores; i++) pthread_create(&threads[i], NULL, worker, NULL);
        for (long i = 0; i < cores; i++) pthread_join(threads[i], NULL);
        for (long k = 0; k < 4 * N; k++) vel[k] = vel[k] + acc[k] * DT;
        for (long k = 0; k < 4 * N; k++) pos[k] = pos[k] + vel[k] * DT;
    }
    double energy = 0.0;
    for (long i = 0; i < N; i++) energy += vel[4 * i] * vel[4 * i] + vel[4 * i + 1] * vel[4 * i + 1] + vel[4 * i + 2] * vel[4 * i + 2];
    printf("%.1f\n", round(energy * 100.0));
    printf("%.1f\n", round((double)pos[0] * 1000.0));
    return 0;
}
