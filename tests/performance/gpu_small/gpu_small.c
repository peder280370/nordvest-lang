// The case a graphics processor loses: a plate so small that starting a kernel costs more than its work.
// Heat spreading over a SIZE x SIZE plate, STEPS times, in single precision: each cell
// becomes the mean of its four neighbours, and the rim keeps its heat.
#include <math.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

#define SIZE 64
#define STEPS 3000
#define THREADS 0

static float *plate, *next;

static void rows(long from, long to) {
    for (long y = from; y < to; y++)
        for (long x = 0; x < SIZE; x++) {
            long at = y * SIZE + x;
            if (x == 0 || y == 0 || x == SIZE - 1 || y == SIZE - 1) next[at] = plate[at];
            else next[at] = 0.25f * (plate[at - 1] + plate[at + 1] + plate[at - SIZE] + plate[at + SIZE]);
        }
}

#if THREADS
static atomic_long next_row;
static void *worker(void *unused) {
    (void)unused;
    for (;;) {
        long y = atomic_fetch_add(&next_row, 16);
        if (y >= SIZE) break;
        rows(y, y + 16 < SIZE ? y + 16 : SIZE);
    }
    return NULL;
}
#endif

int main(void) {
    plate = calloc((size_t)SIZE * SIZE, sizeof(float));
    next = calloc((size_t)SIZE * SIZE, sizeof(float));
    for (long x = 0; x < SIZE; x++) plate[x] = 100.0f;
#if THREADS
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;
    if (cores > 256) cores = 256;
    pthread_t threads[256];
#endif
    for (int step = 0; step < STEPS; step++) {
#if THREADS
        atomic_store(&next_row, 0);
        for (long i = 0; i < cores; i++) pthread_create(&threads[i], NULL, worker, NULL);
        for (long i = 0; i < cores; i++) pthread_join(threads[i], NULL);
#else
        rows(0, SIZE);
#endif
        float *t = plate; plate = next; next = t;
    }
    double total = 0.0;
    for (long i = 0; i < (long)SIZE * SIZE; i++) total += plate[i];
    printf("%.1f\n", round(total));
    printf("%.1f\n", round((double)plate[3 * SIZE + SIZE / 2] * 1000.0));
    return 0;
}
