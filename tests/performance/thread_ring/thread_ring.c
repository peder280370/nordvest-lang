// Thread ring: RING threads in a circle pass a token HOPS times. Prints which thread
// holds it at the end. Every hop wakes one thread and puts another to sleep.
#include <pthread.h>
#include <stdbool.h>
#include <stdio.h>

#define RING 503
#define HOPS 200000

typedef struct {
    long token;
    bool full, closed;
    pthread_mutex_t lock;
    pthread_cond_t filled, emptied;
} Inbox;

static Inbox inboxes[RING], done;

static void inbox_init(Inbox *b) {
    b->full = false; b->closed = false;
    pthread_mutex_init(&b->lock, NULL);
    pthread_cond_init(&b->filled, NULL);
    pthread_cond_init(&b->emptied, NULL);
}

static void inbox_send(Inbox *b, long token) {
    pthread_mutex_lock(&b->lock);
    while (b->full) pthread_cond_wait(&b->emptied, &b->lock);
    b->token = token;
    b->full = true;
    pthread_cond_signal(&b->filled);
    pthread_mutex_unlock(&b->lock);
}

static bool inbox_receive(Inbox *b, long *token) {
    pthread_mutex_lock(&b->lock);
    while (!b->full && !b->closed) pthread_cond_wait(&b->filled, &b->lock);
    if (!b->full) { pthread_mutex_unlock(&b->lock); return false; }
    *token = b->token;
    b->full = false;
    pthread_cond_signal(&b->emptied);
    pthread_mutex_unlock(&b->lock);
    return true;
}

static void inbox_close(Inbox *b) {
    pthread_mutex_lock(&b->lock);
    b->closed = true;
    pthread_cond_broadcast(&b->filled);
    pthread_mutex_unlock(&b->lock);
}

static void *member(void *arg) {
    long id = (long)arg;
    Inbox *inbox = &inboxes[id - 1], *next = &inboxes[id % RING];
    long token;
    while (inbox_receive(inbox, &token)) {
        if (token == 0) inbox_send(&done, id);
        else inbox_send(next, token - 1);
    }
    return NULL;
}

int main(void) {
    pthread_t threads[RING];
    pthread_attr_t attr;
    pthread_attr_init(&attr);
    pthread_attr_setstacksize(&attr, 256 * 1024);
    inbox_init(&done);
    for (long i = 0; i < RING; i++) inbox_init(&inboxes[i]);
    for (long i = 0; i < RING; i++) pthread_create(&threads[i], &attr, member, (void *)(i + 1));
    inbox_send(&inboxes[0], HOPS);
    long winner = 0;
    inbox_receive(&done, &winner);
    printf("%ld\n", winner);
    for (long i = 0; i < RING; i++) inbox_close(&inboxes[i]);
    for (long i = 0; i < RING; i++) pthread_join(threads[i], NULL);
    return 0;
}
