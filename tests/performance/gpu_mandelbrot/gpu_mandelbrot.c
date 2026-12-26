// Mandelbrot in single precision, the rows on all cores: the steps each point of a
// SIZE x SIZE picture takes to leave, and the sum of them.
#include <pthread.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <unistd.h>

#define SIZE 4096
#define LIMIT 2000

static int *picture;
static atomic_long next_row;

static int escape(float cx, float cy) {
    float x = 0.0f, y = 0.0f;
    int i = 0;
    while (i < LIMIT && x * x + y * y <= 4.0f) {
        float t = x * x - y * y + cx;
        y = 2.0f * x * y + cy;
        x = t;
        i++;
    }
    return i;
}

static void *worker(void *unused) {
    (void)unused;
    for (;;) {
        long y = atomic_fetch_add(&next_row, 1);
        if (y >= SIZE) break;
        for (long x = 0; x < SIZE; x++)
            picture[y * SIZE + x] = escape(3.0f * (float)x / (float)SIZE - 2.0f, 3.0f * (float)y / (float)SIZE - 1.5f);
    }
    return NULL;
}

int main(void) {
    picture = malloc(sizeof(int) * SIZE * SIZE);
    long cores = sysconf(_SC_NPROCESSORS_ONLN);
    if (cores < 1) cores = 1;
    if (cores > 256) cores = 256;
    pthread_t threads[256];
    for (long i = 0; i < cores; i++) pthread_create(&threads[i], NULL, worker, NULL);
    for (long i = 0; i < cores; i++) pthread_join(threads[i], NULL);
    long steps = 0;
    for (long i = 0; i < (long)SIZE * SIZE; i++) steps += picture[i];
    printf("%ld\n", steps);
    return 0;
}
