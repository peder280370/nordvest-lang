// Task spawn: starts TASKS short tasks, BATCH at a time, and waits for each result.
// Measures what it costs to start a task and collect its value. A task is a thread.
#include <pthread.h>
#include <stdio.h>

#define TASKS 20000
#define BATCH 100

static void *steps(void *arg) {
    long n = (long)arg, count = 0;
    while (n != 1) {
        n = n % 2 == 0 ? n / 2 : 3 * n + 1;
        count++;
    }
    return (void *)count;
}

int main(void) {
    long total = 0;
    pthread_t tasks[BATCH];
    for (long first = 1; first <= TASKS; first += BATCH) {
        for (long i = 0; i < BATCH; i++) pthread_create(&tasks[i], NULL, steps, (void *)(first + i));
        for (long i = 0; i < BATCH; i++) {
            void *result;
            pthread_join(tasks[i], &result);
            total += (long)result;
        }
    }
    printf("%ld\n", total);
    return 0;
}
