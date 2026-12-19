// Mutex counter: WORKERS threads each add to one shared counter ROUNDS times, taking a
// mutex for every addition. Measures a contended lock.
#include <pthread.h>
#include <stdio.h>

#define WORKERS 8
#define ROUNDS 2500000

static long counter = 0;
static pthread_mutex_t lock = PTHREAD_MUTEX_INITIALIZER;

static void *work(void *unused) {
    (void)unused;
    for (long i = 0; i < ROUNDS; i++) {
        pthread_mutex_lock(&lock);
        counter++;
        pthread_mutex_unlock(&lock);
    }
    return NULL;
}

int main(void) {
    pthread_t threads[WORKERS];
    for (int i = 0; i < WORKERS; i++) pthread_create(&threads[i], NULL, work, NULL);
    for (int i = 0; i < WORKERS; i++) pthread_join(threads[i], NULL);
    printf("%ld\n", counter);
    return 0;
}
