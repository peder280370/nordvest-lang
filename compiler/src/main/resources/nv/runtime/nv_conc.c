/* nv_conc.c — tasks, channels, select, parallel loops and generators.
 *
 * Built on the thread, mutex and condition primitives of nv_platform.h.
 * A task is a thread. A sequence is pulled by whoever wants its next value:
 * the body of a generator function is a coroutine, and needs no thread.
 */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <stdlib.h>
#include <string.h>

typedef nv_word (*Fn0)(void *);
typedef nv_word (*Fn1)(void *, nv_word);

/* ── tasks ──────────────────────────────────────────────────────────────── */

typedef struct NvTask {
    NvHeader h;
    NvClosure *body;
    nv_word result;
    const NvDesc *desc;
    NvMutex *mu; NvCond *cv;
    bool done;
    struct NvTask *next_in_scope;
} NvTask;

static const NvType nv_type_task = { "Task", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
static const NvType nv_type_chan = { "Channel", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
static const NvType nv_type_gen  = { "Sequence", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };

/* Innermost `parallel` scope of the current thread: tasks spawned inside are joined when it ends. */
typedef struct Scope { NvTask *tasks; struct Scope *outer; } Scope;
static _Thread_local Scope *t_scope;

static void task_main(void *arg) {
    NvTask *t = arg;
    nv_word r = ((Fn0)t->body->fn)(t->body);
    nv_plat_mutex_lock(t->mu);
    t->result = r; t->done = true;
    nv_plat_cond_broadcast(t->cv);
    nv_plat_mutex_unlock(t->mu);
}

static void task_finalise(void *p) { NvTask *t = p; nv_plat_mutex_free(t->mu); nv_plat_cond_free(t->cv); }
NvTask *nv_spawn(NvClosure *body, const NvDesc *desc) {
    NvTask *t = nv_alloc_final(sizeof *t, task_finalise);
    t->h.rc = 1; t->h.type = &nv_type_task;
    t->body = body; t->desc = desc;
    t->mu = nv_plat_mutex_new(); t->cv = nv_plat_cond_new();
    if (t_scope) { t->next_in_scope = t_scope->tasks; t_scope->tasks = t; }
    NvThread *th = nv_plat_thread_start(task_main, t);
    if (!th) nv_panic_c("could not start a thread");
    nv_plat_thread_detach(th);
    return t;
}
nv_word nv_task_wait(NvTask *t) {
    nv_plat_mutex_lock(t->mu);
    while (!t->done) nv_plat_cond_wait(t->cv, t->mu);
    nv_plat_mutex_unlock(t->mu);
    return t->result;
}
bool nv_task_done(NvTask *t) { nv_plat_mutex_lock(t->mu); bool d = t->done; nv_plat_mutex_unlock(t->mu); return d; }

void *nv_scope_enter(void) { Scope *s = nv_alloc(sizeof *s); s->outer = t_scope; t_scope = s; return s; }
void nv_scope_exit(void *p) {
    Scope *s = p;
    for (NvTask *t = s->tasks; t; t = t->next_in_scope) nv_task_wait(t);
    t_scope = s->outer;
}

/* ── parallel loops ─────────────────────────────────────────────────────── */

typedef struct { NvClosure *body; nv_word *in, *out; int64_t n; int64_t next; int64_t chunk; } ParJob;

static void par_worker(void *arg) {
    ParJob *j = arg;
    for (;;) {
        int64_t start = nv_atomic_add(&j->next, j->chunk) - j->chunk;
        if (start >= j->n) return;
        int64_t end = start + j->chunk < j->n ? start + j->chunk : j->n;
        for (int64_t i = start; i < end; i++) { nv_word r = ((Fn1)j->body->fn)(j->body, j->in[i]); if (j->out) j->out[i] = r; }
    }
}
static void par_run(NvClosure *body, nv_word *in, nv_word *out, int64_t n) {
    if (n <= 0) return;
    int workers = nv_plat_cpu_count();
    if (workers > n) workers = (int)n;
    if (workers > 64) workers = 64;
    ParJob j = { body, in, out, n, 0, n / (workers * 4) > 0 ? n / (workers * 4) : 1 };
    NvThread *th[64];
    for (int w = 1; w < workers; w++) th[w] = nv_plat_thread_start(par_worker, &j);
    par_worker(&j);
    for (int w = 1; w < workers; w++) if (th[w]) nv_plat_thread_join(th[w]);
}
/* Apply body to every element on several threads; results keep the order of the input. */
NvArray *nv_par_map(NvArray *a, NvClosure *body, const NvDesc *d) {
    NvArray *r = nv_array_new(a->len, d);
    r->len = a->len;
    par_run(body, a->data, r->data, a->len);
    return r;
}
void nv_par_each(NvArray *a, NvClosure *body) { par_run(body, a->data, NULL, a->len); }

/* ── channels ───────────────────────────────────────────────────────────── */

static NvMutex *g_select_mu; static NvCond *g_select_cv;      /* wakes selectors when any channel changes */
static int64_t g_select_ready;
static void select_init(void) {
    if (g_select_mu) return;
    static int64_t once;
    if (nv_atomic_add(&once, 1) == 1) { g_select_cv = nv_plat_cond_new(); g_select_mu = nv_plat_mutex_new(); nv_atomic_add(&g_select_ready, 1); }
    else while (!g_select_ready) nv_plat_sleep_ms(1);
}
static void select_notify(void) {
    select_init();
    nv_plat_mutex_lock(g_select_mu); nv_plat_cond_broadcast(g_select_cv); nv_plat_mutex_unlock(g_select_mu);
}

typedef struct NvChan {
    NvHeader h;
    NvMutex *mu; NvCond *not_empty, *not_full;
    nv_word *buf; int64_t cap, head, count;
    int64_t receivers;        /* threads waiting in recv: lets an unbuffered send complete */
    bool closed;
    const NvDesc *desc;
} NvChan;

static void chan_finalise(void *p) {
    NvChan *c = p;
    nv_plat_mutex_free(c->mu); nv_plat_cond_free(c->not_empty); nv_plat_cond_free(c->not_full);
}
NvChan *nv_chan_new(int64_t capacity, const NvDesc *desc) {
    NvChan *c = nv_alloc_final(sizeof *c, chan_finalise);
    c->h.rc = 1; c->h.type = &nv_type_chan;
    c->mu = nv_plat_mutex_new(); c->not_empty = nv_plat_cond_new(); c->not_full = nv_plat_cond_new();
    c->cap = capacity > 0 ? capacity : 0;
    c->buf = nv_alloc((c->cap + 1) * 8);
    c->desc = desc;
    select_init();
    return c;
}
void nv_chan_send(NvChan *c, nv_word v) {
    nv_plat_mutex_lock(c->mu);
    /* An unbuffered channel holds one value in flight and waits for it to be taken. */
    int64_t room = c->cap > 0 ? c->cap : 1;
    while (c->count >= room && !c->closed) nv_plat_cond_wait(c->not_full, c->mu);
    if (c->closed) { nv_plat_mutex_unlock(c->mu); nv_panic_c("send on a closed channel"); }
    c->buf[(c->head + c->count) % (c->cap + 1)] = v;
    c->count++;
    nv_plat_cond_signal(c->not_empty);
    if (c->cap == 0) while (c->count > 0 && !c->closed) nv_plat_cond_wait(c->not_full, c->mu);
    nv_plat_mutex_unlock(c->mu);
    select_notify();
}
static bool take(NvChan *c, nv_word *out) {       /* with c->mu held */
    if (c->count == 0) return false;
    *out = c->buf[c->head];
    c->head = (c->head + 1) % (c->cap + 1);
    c->count--;
    nv_plat_cond_broadcast(c->not_full);
    return true;
}
/* The `_into` functions are what the compiler calls where a `T?` is taken apart at once (`for v in ch`,
 * `if let`, `??`): the value goes to *out and the result says whether there was one, so nothing is boxed. */
bool nv_chan_recv_into(NvChan *c, nv_word *out) {
    nv_plat_mutex_lock(c->mu);
    while (c->count == 0 && !c->closed) nv_plat_cond_wait(c->not_empty, c->mu);
    bool ok = take(c, out);
    nv_plat_mutex_unlock(c->mu);
    return ok;
}
bool nv_chan_try_recv_into(NvChan *c, nv_word *out) {
    nv_plat_mutex_lock(c->mu);
    bool ok = take(c, out);
    nv_plat_mutex_unlock(c->mu);
    return ok;
}
void *nv_chan_recv(NvChan *c) { nv_word v; return nv_chan_recv_into(c, &v) ? nv_some(v, c->desc) : NULL; }
void *nv_chan_try_recv(NvChan *c) { nv_word v; return nv_chan_try_recv_into(c, &v) ? nv_some(v, c->desc) : NULL; }
void nv_chan_close(NvChan *c) {
    nv_plat_mutex_lock(c->mu);
    c->closed = true;
    nv_plat_cond_broadcast(c->not_empty); nv_plat_cond_broadcast(c->not_full);
    nv_plat_mutex_unlock(c->mu);
    select_notify();
}
bool nv_chan_is_closed(NvChan *c) { nv_plat_mutex_lock(c->mu); bool r = c->closed; nv_plat_mutex_unlock(c->mu); return r; }
int64_t nv_chan_len(NvChan *c) { nv_plat_mutex_lock(c->mu); int64_t r = c->count; nv_plat_mutex_unlock(c->mu); return r; }

/* Wait for the first of n channels to deliver. timeout_ms: -1 waits forever, 0 does not wait.
 * Returns the channel's index with the value in *out, -1 on timeout, -2 when all are closed and empty. */
int64_t nv_select(NvChan **chans, int64_t n, int64_t timeout_ms, nv_word *out) {
    select_init();
    int64_t deadline = timeout_ms > 0 ? nv_plat_mono_ns() / 1000000 + timeout_ms : 0;
    for (;;) {
        int64_t open = 0;
        for (int64_t i = 0; i < n; i++) {
            NvChan *c = chans[i];
            nv_plat_mutex_lock(c->mu);
            bool ok = take(c, out);
            if (!c->closed || c->count > 0) open++;
            nv_plat_mutex_unlock(c->mu);
            if (ok) return i;
        }
        if (timeout_ms == 0) return -1;
        if (n > 0 && open == 0) return -2;
        nv_plat_mutex_lock(g_select_mu);
        if (timeout_ms < 0) nv_plat_cond_wait_ms(g_select_cv, g_select_mu, 50);
        else {
            int64_t left = deadline - nv_plat_mono_ns() / 1000000;
            if (left <= 0) { nv_plat_mutex_unlock(g_select_mu); return -1; }
            nv_plat_cond_wait_ms(g_select_cv, g_select_mu, left < 50 ? left : 50);
        }
        nv_plat_mutex_unlock(g_select_mu);
    }
}

/* ── sequences ──────────────────────────────────────────────────────────── */

/* A Sequence<T> gives its values one at a time, when asked. It is the body of a generator
 * function, which the compiler emits as an LLVM coroutine (a frame on the collected heap, resumed
 * for each value), an array being walked, or another sequence with a function applied on the way
 * through. Nothing runs until a value is pulled. */

typedef nv_word (*Fn1)(void *, nv_word);
typedef nv_word (*Fn2)(void *, nv_word, nv_word);
#define CALL1(c, a)    (((Fn1)((NvClosure *)(c))->fn)((c), (a)))
#define CALL2(c, a, b) (((Fn2)((NvClosure *)(c))->fn)((c), (a), (b)))

enum { S_CORO, S_ARRAY, S_MAP, S_FILTER, S_FLAT_MAP, S_TAKE, S_DROP, S_TAKE_WHILE, S_DROP_WHILE, S_ZIP, S_ENUMERATE, S_CHUNKED };

typedef struct NvGen {
    NvHeader h;
    int kind;
    bool started, done;
    const NvDesc *desc;             /* of the values it gives */
    NvClosure *fn;                  /* the body of a generator function, or the function a combinator applies */
    void *frame;                    /* S_CORO: the coroutine, once it has been started */
    struct NvGen *src, *other;      /* where a combinator pulls from; `other` is the second sequence of a zip */
    NvArray *array; int64_t pos;    /* S_ARRAY, and the array S_FLAT_MAP is handing out */
    int64_t n;                      /* S_TAKE and S_DROP: how many are left; S_ENUMERATE: the next index; S_CHUNKED: the size */
} NvGen;

/* How LLVM lays out the frame of a coroutine (the layout coroutine handles of C++ rely on): the
 * function that carries on from where the body stopped, null once the body has finished; the one
 * that would free the frame, never called since the collector owns it; then the promise, which the
 * emitter declares as one word and stores each yielded value in. */
typedef struct NvCoro { void (*resume)(void *); void (*destroy)(void *); nv_word promise; } NvCoro;

static NvGen *gen(int kind, const NvDesc *desc) {
    NvGen *g = nv_alloc(sizeof *g);
    g->h.rc = 1; g->h.type = &nv_type_gen;
    g->kind = kind; g->desc = desc;
    return g;
}
static NvGen *over(int kind, NvGen *src, void *fn, const NvDesc *desc) {
    NvGen *g = gen(kind, desc); g->src = src; g->fn = fn; return g;
}
NvGen *nv_gen_new(NvClosure *body, const NvDesc *desc) { NvGen *g = gen(S_CORO, desc); g->fn = body; return g; }
NvGen *nv_gen_from_array(NvArray *a) { NvGen *g = gen(S_ARRAY, a->elem); g->array = a; return g; }

/* The record of calls in progress, around a suspension: the frame of a generator's body is in the
 * coroutine, and is linked in only while the body runs. Functions, so that the thread-local is
 * found anew each time: a sequence may be pulled from another task than the one that started it. */
void nv_trace_enter(NvFrame *f) { f->up = nv_trace_top; nv_trace_top = f; }
void nv_trace_leave(NvFrame *f) { nv_trace_top = f->up; }

static NvTuple *pair(nv_word a, const NvDesc *da, nv_word b, const NvDesc *db) {
    const NvDesc **descs = nv_alloc(16); descs[0] = da; descs[1] = db;
    NvTuple *t = nv_tuple_new(2, descs); t->items[0] = a; t->items[1] = b; return t;
}

/* The next value, or false when the sequence has finished. */
static bool gen_pull(NvGen *g, nv_word *out) {
    if (g->done) return false;
    nv_word v;
    switch (g->kind) {
    case S_CORO:
        if (!g->frame) g->frame = (void *)(intptr_t)((Fn0)g->fn->fn)(g->fn);
        ((NvCoro *)g->frame)->resume(g->frame);
        if (!((NvCoro *)g->frame)->resume) break;
        *out = ((NvCoro *)g->frame)->promise;
        return true;
    case S_ARRAY:
        if (g->pos >= g->array->len) break;
        *out = g->array->data[g->pos++];
        return true;
    case S_MAP:
        if (!gen_pull(g->src, &v)) break;
        *out = CALL1(g->fn, v);
        return true;
    case S_FILTER:
        while (gen_pull(g->src, &v)) if (CALL1(g->fn, v) & 1) { *out = v; return true; }
        break;
    case S_FLAT_MAP:
        for (;;) {
            if (g->array && g->pos < g->array->len) { *out = g->array->data[g->pos++]; return true; }
            if (!gen_pull(g->src, &v)) break;
            g->array = (NvArray *)(intptr_t)CALL1(g->fn, v); g->pos = 0;
        }
        break;
    case S_TAKE:
        if (g->n <= 0 || !gen_pull(g->src, out)) break;
        g->n--;
        return true;
    case S_DROP:
        for (; g->n > 0; g->n--) if (!gen_pull(g->src, &v)) { g->done = true; return false; }
        if (!gen_pull(g->src, out)) break;
        return true;
    case S_TAKE_WHILE:
        if (!gen_pull(g->src, &v) || !(CALL1(g->fn, v) & 1)) break;
        *out = v;
        return true;
    case S_DROP_WHILE:
        while (gen_pull(g->src, &v)) if (g->started || !(CALL1(g->fn, v) & 1)) { g->started = true; *out = v; return true; }
        break;
    case S_ZIP: {
        nv_word w;
        if (!gen_pull(g->src, &v) || !gen_pull(g->other, &w)) break;
        *out = (nv_word)(intptr_t)pair(v, g->src->desc, w, g->other->desc);
        return true;
    }
    case S_ENUMERATE:
        if (!gen_pull(g->src, &v)) break;
        *out = (nv_word)(intptr_t)pair(g->n++, &nv_desc_int, v, g->src->desc);
        return true;
    case S_CHUNKED: {
        NvArray *a = nv_array_new(g->n, g->src->desc);
        while (a->len < g->n && gen_pull(g->src, &v)) nv_array_push(a, v);
        if (a->len == 0) break;
        *out = (nv_word)(intptr_t)a;
        return true;
    }
    }
    g->done = true;
    return false;
}
/* The next value as a `T?`. */
void *nv_gen_next(NvGen *g) { nv_word v; return gen_pull(g, &v) ? nv_some(v, g->desc) : NULL; }
bool nv_gen_next_into(NvGen *g, nv_word *out) { return gen_pull(g, out); }

/* Each of these gives a new sequence that pulls from g; none of them pulls anything itself. */
NvGen *nv_gen_map(NvGen *g, void *f, const NvDesc *d) { return over(S_MAP, g, f, d); }
NvGen *nv_gen_filter(NvGen *g, void *f) { return over(S_FILTER, g, f, g->desc); }
NvGen *nv_gen_flat_map(NvGen *g, void *f, const NvDesc *d) { return over(S_FLAT_MAP, g, f, d); }
NvGen *nv_gen_take_while(NvGen *g, void *f) { return over(S_TAKE_WHILE, g, f, g->desc); }
NvGen *nv_gen_drop_while(NvGen *g, void *f) { return over(S_DROP_WHILE, g, f, g->desc); }
NvGen *nv_gen_limit(NvGen *g, int64_t n) { NvGen *r = over(S_TAKE, g, NULL, g->desc); r->n = n; return r; }
NvGen *nv_gen_drop(NvGen *g, int64_t n) { NvGen *r = over(S_DROP, g, NULL, g->desc); r->n = n; return r; }
NvGen *nv_gen_zip(NvGen *g, NvGen *other) { NvGen *r = over(S_ZIP, g, NULL, &nv_desc_ref); r->other = other; return r; }
NvGen *nv_gen_enumerate(NvGen *g) { return over(S_ENUMERATE, g, NULL, &nv_desc_ref); }
NvGen *nv_gen_chunked(NvGen *g, int64_t n) {
    if (n < 1) nv_panic_c("chunked needs a size of at least 1");
    NvGen *r = over(S_CHUNKED, g, NULL, &nv_desc_ref); r->n = n; return r;
}

/* These pull until they have their answer, and no further. */
NvArray *nv_gen_take(NvGen *g, int64_t n, const NvDesc *d) {
    NvArray *a = nv_array_new(0, d);
    nv_word v;
    for (int64_t i = 0; i < n; i++) { if (!gen_pull(g, &v)) break; nv_array_push(a, v); }
    return a;
}
void nv_gen_each(NvGen *g, void *f) { nv_word v; while (gen_pull(g, &v)) CALL1(f, v); }
nv_word nv_gen_reduce(NvGen *g, nv_word init, void *f) { nv_word v; while (gen_pull(g, &v)) init = CALL2(f, init, v); return init; }
void *nv_gen_find(NvGen *g, void *f) { nv_word v; while (gen_pull(g, &v)) if (CALL1(f, v) & 1) return nv_some(v, g->desc); return NULL; }
bool nv_gen_any(NvGen *g, void *f) { nv_word v; while (gen_pull(g, &v)) if (CALL1(f, v) & 1) return true; return false; }
bool nv_gen_all(NvGen *g, void *f) { nv_word v; while (gen_pull(g, &v)) if (!(CALL1(f, v) & 1)) return false; return true; }
int64_t nv_gen_count(NvGen *g) { nv_word v; int64_t n = 0; while (gen_pull(g, &v)) n++; return n; }
