// Channel pipeline: one thread produces ITEMS integers, a second transforms them, the
// main thread adds them up. The stages are joined by bounded queues.
// C has no channel: this one is a ring buffer under a mutex with two conditions.
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>

#define ITEMS 2000000
#define CAPACITY 1024

typedef struct {
    long items[CAPACITY];
    int head, count;
    bool closed;
    pthread_mutex_t lock;
    pthread_cond_t not_empty, not_full;
} Channel;

static void channel_init(Channel *c) {
    c->head = 0; c->count = 0; c->closed = false;
    pthread_mutex_init(&c->lock, NULL);
    pthread_cond_init(&c->not_empty, NULL);
    pthread_cond_init(&c->not_full, NULL);
}

static void channel_send(Channel *c, long v) {
    pthread_mutex_lock(&c->lock);
    while (c->count == CAPACITY) pthread_cond_wait(&c->not_full, &c->lock);
    c->items[(c->head + c->count) % CAPACITY] = v;
    c->count++;
    pthread_cond_signal(&c->not_empty);
    pthread_mutex_unlock(&c->lock);
}

static bool channel_receive(Channel *c, long *v) {
    pthread_mutex_lock(&c->lock);
    while (c->count == 0 && !c->closed) pthread_cond_wait(&c->not_empty, &c->lock);
    if (c->count == 0) { pthread_mutex_unlock(&c->lock); return false; }
    *v = c->items[c->head];
    c->head = (c->head + 1) % CAPACITY;
    c->count--;
    pthread_cond_signal(&c->not_full);
    pthread_mutex_unlock(&c->lock);
    return true;
}

static void channel_close(Channel *c) {
    pthread_mutex_lock(&c->lock);
    c->closed = true;
    pthread_cond_broadcast(&c->not_empty);
    pthread_mutex_unlock(&c->lock);
}

static Channel numbers, results;

static void *produce(void *unused) {
    (void)unused;
    for (long i = 0; i < ITEMS; i++) channel_send(&numbers, i);
    channel_close(&numbers);
    return NULL;
}

static void *transform(void *unused) {
    (void)unused;
    long v;
    while (channel_receive(&numbers, &v)) channel_send(&results, v * v % 1000);
    channel_close(&results);
    return NULL;
}

int main(void) {
    channel_init(&numbers);
    channel_init(&results);
    pthread_t a, b;
    pthread_create(&a, NULL, produce, NULL);
    pthread_create(&b, NULL, transform, NULL);
    long sum = 0, v;
    while (channel_receive(&results, &v)) sum += v;
    pthread_join(a, NULL);
    pthread_join(b, NULL);
    printf("%ld\n", sum);
    return 0;
}
