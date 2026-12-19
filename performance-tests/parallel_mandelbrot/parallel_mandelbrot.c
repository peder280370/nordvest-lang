// Parallel Mandelbrot: counts the bounded points of a SIZE x SIZE grid, rows on all cores.
// One thread per core; each takes the next row from a shared counter.
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <unistd.h>

#define SIZE 6000
#define LIMIT 100

static atomic_long next_row;
static atomic_long total;

static long row(long py) {
    long inside = 0;
    double ci = 2.0 * (double)py / (double)SIZE - 1.0;
    for (long px = 0; px < SIZE; px++) {
        double cr = 2.0 * (double)px / (double)SIZE - 1.5;
        double zr = 0.0, zi = 0.0;
        int i = 0;
        while (i < LIMIT && zr * zr + zi * zi <= 4.0) {
            double t = zr * zr - zi * zi + cr;
            zi = 2.0 * zr * zi + ci;
            zr = t;
            i++;
        }
        if (zr * zr + zi * zi <= 4.0) inside++;
    }
    return inside;
}

static void *worker(void *unused) {
    (void)unused;
    long inside = 0;
    for (;;) {
        long py = atomic_fetch_add(&next_row, 1);
        if (py >= SIZE) break;
        inside += row(py);
    }
    atomic_fetch_add(&total, inside);
    return NULL;
}

int main(void) {
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;
    if (cores > 256) cores = 256;
    pthread_t threads[256];
    for (long i = 0; i < cores; i++) pthread_create(&threads[i], NULL, worker, NULL);
    for (long i = 0; i < cores; i++) pthread_join(threads[i], NULL);
    printf("%ld\n", atomic_load(&total));
    return 0;
}
