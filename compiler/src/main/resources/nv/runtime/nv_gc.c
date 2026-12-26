/* nv_gc.c — the heap: allocation and a conservative mark-and-sweep collector.
 *
 * Every object the runtime or a compiled program allocates comes from here.
 * Nothing is freed by hand: when enough has been allocated the collector
 * stops the other threads, marks every block it can reach and frees the rest.
 *
 * Conservative means that any word in a stack, a register, a registered root
 * or a block that looks like an address inside a block keeps that block
 * alive. The compiler therefore tells the collector nothing, and C code in
 * the runtime may hold objects in ordinary local variables. A pointer into
 * the middle of a block counts. Blocks never move.
 *
 * Layout. Small blocks (up to 8 KiB) live in 64 KiB spans, each cut into
 * slots of one size, with one bit per slot for "free" and one for "marked".
 * Larger blocks get pages of their own. A two-level table maps every 4 KiB
 * page of the heap to its span, so a word is tested in two loads.
 *
 * Threads. A thread owns one span per size and allocates from it without a
 * lock; only that thread changes the span's free bits, and the collector
 * leaves the span alone until the thread has filled it and taken another.
 * Everything else happens under g_mu. The collector runs inside an
 * allocation with g_mu held and the world stopped (nv_platform.h); while the
 * world is stopped it must not call malloc or free, because a stopped thread
 * may be inside either.
 *
 * Environment: NV_GC=off never collects; NV_GC=stress collects at every
 * allocation (for tests); NV_GC_STATS=1 prints a summary at exit.
 */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <setjmp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define PAGE_SHIFT   12
#define PAGE_BYTES   ((size_t)1 << PAGE_SHIFT)
#define SPAN_BYTES   ((size_t)65536)
#define SPAN_PAGES   (SPAN_BYTES >> PAGE_SHIFT)
#define ARENA_SPANS  64
#define MAX_SMALL    8192
#define FINAL_PREFIX 16                              /* a finalisable block starts with its finaliser */
#define MIN_THRESHOLD ((size_t)16 << 20)             /* collect after at least this much allocation */

enum { K_SCAN, K_ATOMIC, K_FINAL, NKINDS };

static const uint32_t CLASS_SIZE[] = {
    16, 32, 48, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 384, 448, 512, 640, 768, 896, 1024,
    1280, 1536, 1792, 2048, 2560, 3072, 4096, 6144, 8192,
};
#define NCLASSES ((int)(sizeof CLASS_SIZE / sizeof CLASS_SIZE[0]))

typedef struct Span {
    char *base;
    uint32_t size;            /* bytes per slot; 0 for a large block */
    uint32_t nslots, nwords;
    uint32_t cursor;          /* first word of the free bits worth looking at */
    uint8_t kind, cls;
    bool large, marked;       /* marked: large blocks only */
    bool owned;               /* a thread allocates from it without the lock */
    bool dead;                /* found unreachable; waits to be released */
    size_t bytes;             /* large: usable bytes */
    size_t npages;
    void *raw;                /* large: what malloc returned */
    size_t index;             /* position in g_spans */
    struct Span *next;        /* in a list of spans with room, or of spans to release */
    uint64_t bits[];          /* small: nwords of free bits, then nwords of mark bits */
} Span;
#define FREE_BITS(s) ((s)->bits)
#define MARK_BITS(s) ((s)->bits + (s)->nwords)

/* ── page table ─────────────────────────────────────────────────────────── */

#define L1_BITS 18
#define L2_BITS 18
static Span **g_l1[(size_t)1 << L1_BITS];
static uintptr_t g_lo = UINTPTR_MAX, g_hi = 0;       /* every heap address lies in [g_lo, g_hi) */

static inline Span *span_of(uintptr_t a) {
    if (a >> (PAGE_SHIFT + L1_BITS + L2_BITS)) return NULL;
    Span **l2 = g_l1[a >> (PAGE_SHIFT + L2_BITS)];
    return l2 ? l2[(a >> PAGE_SHIFT) & (((size_t)1 << L2_BITS) - 1)] : NULL;
}
static _Noreturn void out_of_memory(void) { nv_panic_c("out of memory"); }

static void map_pages(char *base, size_t npages, Span *s) {
    uintptr_t a = (uintptr_t)base;
    for (size_t i = 0; i < npages; i++, a += PAGE_BYTES) {
        Span ***slot = &g_l1[a >> (PAGE_SHIFT + L2_BITS)];
        if (!*slot) {
            if (!s) continue;
            *slot = calloc((size_t)1 << L2_BITS, sizeof(Span *));
            if (!*slot) out_of_memory();
        }
        (*slot)[(a >> PAGE_SHIFT) & (((size_t)1 << L2_BITS) - 1)] = s;
    }
    if (s) {
        if ((uintptr_t)base < g_lo) g_lo = (uintptr_t)base;
        if ((uintptr_t)base + npages * PAGE_BYTES > g_hi) g_hi = (uintptr_t)base + npages * PAGE_BYTES;
    }
}

/* ── state, all under g_mu ──────────────────────────────────────────────── */

static NvMutex *g_mu;
static bool g_ready, g_off, g_stress, g_stats;

static Span **g_spans; static size_t g_nspans, g_spans_cap;       /* every span */
static char **g_chunks; static size_t g_nchunks, g_chunks_cap;    /* free 64 KiB pieces */
static Span *g_room[NKINDS][NCLASSES];                            /* unowned spans with free slots */
static Span *g_final_cur[NCLASSES];                               /* finalisable blocks are allocated under the lock */
static Span *g_dead_large, *g_dead_small;

static size_t g_since;                    /* bytes handed out since the last collection */
static size_t g_threshold = MIN_THRESHOLD;
static size_t g_live;                     /* bytes found reachable by the last collection */

typedef struct { void *lo, *hi; } Range;
static Range *g_roots; static size_t g_nroots, g_roots_cap;

static int64_t g_collections, g_pause_ns, g_max_pause_ns;

typedef struct { Span *cur[2][NCLASSES]; } Cache;                 /* K_SCAN and K_ATOMIC */
static _Thread_local Cache t_cache;

static void *xmalloc(size_t n) { void *p = malloc(n); if (!p) out_of_memory(); return p; }

static void gc_init(void) {
    if (g_ready) return;
    g_mu = nv_plat_mutex_new();
    char *mode = nv_plat_getenv("NV_GC");
    if (mode) { g_off = !strcmp(mode, "off"); g_stress = !strcmp(mode, "stress"); free(mode); }
    char *stats = nv_plat_getenv("NV_GC_STATS");
    if (stats) { g_stats = stats[0] && stats[0] != '0'; free(stats); }
    g_ready = true;
}

static inline int class_of(size_t n) {
    if (n <= 128) return (int)((n + 15) / 16) - 1;
    int c = 8;
    while (CLASS_SIZE[c] < n) c++;
    return c;
}

static void add_span(Span *s) {
    if (g_nspans == g_spans_cap) {
        g_spans_cap = g_spans_cap ? g_spans_cap * 2 : 256;
        g_spans = realloc(g_spans, g_spans_cap * sizeof *g_spans);
        if (!g_spans) out_of_memory();
    }
    s->index = g_nspans; g_spans[g_nspans++] = s;
}
static void drop_span(Span *s) {
    Span *last = g_spans[--g_nspans];
    g_spans[s->index] = last; last->index = s->index;
    free(s);
}

static char *take_chunk(void) {
    if (g_nchunks == 0) {
        char *raw = malloc((ARENA_SPANS + 1) * SPAN_BYTES);
        if (!raw) return NULL;
        char *first = (char *)(((uintptr_t)raw + SPAN_BYTES - 1) & ~(uintptr_t)(SPAN_BYTES - 1));
        if (g_chunks_cap < ARENA_SPANS) {
            g_chunks_cap = ARENA_SPANS * 4;
            g_chunks = realloc(g_chunks, g_chunks_cap * sizeof *g_chunks);
            if (!g_chunks) out_of_memory();
        }
        for (int i = ARENA_SPANS - 1; i >= 0; i--) g_chunks[g_nchunks++] = first + (size_t)i * SPAN_BYTES;
    }
    return g_chunks[--g_nchunks];
}
static void give_chunk(char *c) {
    if (g_nchunks == g_chunks_cap) {
        g_chunks_cap = g_chunks_cap ? g_chunks_cap * 2 : 256;
        g_chunks = realloc(g_chunks, g_chunks_cap * sizeof *g_chunks);
        if (!g_chunks) out_of_memory();
    }
    g_chunks[g_nchunks++] = c;
}

static Span *new_small_span(int cls, int kind) {
    char *base = take_chunk();
    if (!base) return NULL;
    uint32_t size = CLASS_SIZE[cls], nslots = (uint32_t)(SPAN_BYTES / size), nwords = (nslots + 63) / 64;
    Span *s = xmalloc(sizeof(Span) + 2 * (size_t)nwords * sizeof(uint64_t));
    memset(s, 0, sizeof(Span) + 2 * (size_t)nwords * sizeof(uint64_t));
    s->base = base; s->size = size; s->nslots = nslots; s->nwords = nwords;
    s->kind = (uint8_t)kind; s->cls = (uint8_t)cls; s->npages = SPAN_PAGES;
    for (uint32_t i = 0; i < nslots; i++) FREE_BITS(s)[i >> 6] |= (uint64_t)1 << (i & 63);
    map_pages(base, SPAN_PAGES, s);
    add_span(s);
    return s;
}

/* The next free slot of a span its caller owns, or NULL. Not zeroed. */
static inline void *take_slot(Span *s) {
    uint64_t *f = FREE_BITS(s);
    for (uint32_t i = s->cursor; i < s->nwords; i++) {
        uint64_t w = f[i];
        if (w) {
            f[i] = w & (w - 1);
            s->cursor = i;
            return s->base + ((size_t)i * 64 + (size_t)__builtin_ctzll(w)) * s->size;
        }
    }
    s->cursor = s->nwords;
    return NULL;
}
static bool has_room(const Span *s) {
    for (uint32_t i = 0; i < s->nwords; i++) if (FREE_BITS(s)[i]) return true;
    return false;
}
static size_t free_bytes(const Span *s) {
    size_t n = 0;
    for (uint32_t i = 0; i < s->nwords; i++) n += (size_t)__builtin_popcountll(FREE_BITS(s)[i]);
    return n * s->size;
}
static void offer(Span *s) { s->next = g_room[s->kind][s->cls]; g_room[s->kind][s->cls] = s; }

/* ── marking ────────────────────────────────────────────────────────────── */

typedef struct { char *p; size_t n; } Work;
static Work *g_work; static size_t g_nwork, g_work_cap;
static bool g_overflow;

static inline void push(char *p, size_t n) {
    if (g_nwork == g_work_cap) { g_overflow = true; return; }     /* stays marked; found again by rescan() */
    g_work[g_nwork].p = p; g_work[g_nwork].n = n; g_nwork++;
}

static inline void mark_word(uintptr_t w) {
    if (w < g_lo || w >= g_hi) return;
    Span *s = span_of(w);
    if (!s || s->dead) return;
    if (s->large) {
        if (s->marked) return;
        s->marked = true;
        if (s->kind != K_ATOMIC) push(s->base, s->bytes);
        return;
    }
    size_t idx = (size_t)(w - (uintptr_t)s->base) / s->size;
    if (idx >= s->nslots) return;
    uint64_t bit = (uint64_t)1 << (idx & 63); size_t wi = idx >> 6;
    if ((FREE_BITS(s)[wi] | MARK_BITS(s)[wi]) & bit) return;       /* not a block, or seen already */
    MARK_BITS(s)[wi] |= bit;
    if (s->kind != K_ATOMIC) push(s->base + idx * s->size, s->size);
}
static void scan(char *lo, char *hi) {
    uintptr_t a = ((uintptr_t)lo + 7) & ~(uintptr_t)7;
    for (; a + 8 <= (uintptr_t)hi; a += 8) mark_word(*(uintptr_t *)a);
}
static void drain(void) {
    while (g_nwork) { Work w = g_work[--g_nwork]; scan(w.p, w.p + w.n); }
}
static void mark_range(void *lo, void *hi) { scan(lo, hi); drain(); }

/* The work list filled up: scan every marked block again until nothing new turns up. */
static void rescan(void) {
    while (g_overflow) {
        g_overflow = false;
        for (size_t i = 0; i < g_nspans; i++) {
            Span *s = g_spans[i];
            if (s->kind == K_ATOMIC || s->dead) continue;
            if (s->large) { if (s->marked) mark_range(s->base, s->base + s->bytes); continue; }
            for (uint32_t k = 0; k < s->nslots; k++)
                if (MARK_BITS(s)[k >> 6] & ((uint64_t)1 << (k & 63))) mark_range(s->base + (size_t)k * s->size, s->base + (size_t)(k + 1) * s->size);
        }
    }
}

/* Scans the calling thread's stack from this frame up. The caller has spilled its registers. */
static __attribute__((noinline)) void mark_own_stack(void *base) {
    volatile uintptr_t here = 0;
    mark_range((void *)&here, base);
}

/* ── sweeping ───────────────────────────────────────────────────────────── */

static inline uint64_t valid_bits(const Span *s, uint32_t word) {
    uint32_t left = s->nslots - word * 64;
    return left >= 64 ? ~(uint64_t)0 : (((uint64_t)1 << left) - 1);
}

/* With the world stopped: frees unmarked slots in place and lists what must be released later. */
static void sweep(void) {
    size_t live = 0;
    for (int c = 0; c < NCLASSES; c++) { g_room[K_SCAN][c] = NULL; g_room[K_ATOMIC][c] = NULL; }
    g_dead_large = NULL; g_dead_small = NULL;
    for (size_t i = 0; i < g_nspans; i++) {
        Span *s = g_spans[i];
        if (s->large) {
            if (s->marked) { s->marked = false; live += s->bytes; }
            else { s->dead = true; s->next = g_dead_large; g_dead_large = s; }
            continue;
        }
        if (s->kind == K_FINAL) continue;                      /* run_finalisers() */
        if (s->owned) {
            /* Its thread may be between taking a slot and holding the slot's address, so a slot
             * that looks allocated and unreachable may be about to be used. Nothing is freed
             * here: the span is swept once the thread has filled it and let it go. */
            for (uint32_t w = 0; w < s->nwords; w++) {
                live += (size_t)__builtin_popcountll(MARK_BITS(s)[w]) * s->size;
                MARK_BITS(s)[w] = 0;
            }
            continue;
        }
        bool any_live = false, any_free = false;
        for (uint32_t w = 0; w < s->nwords; w++) {
            uint64_t m = MARK_BITS(s)[w], f = ~m & valid_bits(s, w);
            FREE_BITS(s)[w] = f; MARK_BITS(s)[w] = 0;
            if (m) { any_live = true; live += (size_t)__builtin_popcountll(m) * s->size; }
            if (f) any_free = true;
        }
        s->cursor = 0;
        if (!any_live) { s->dead = true; s->next = g_dead_small; g_dead_small = s; }
        else if (any_free) offer(s);
    }
    g_live = live;
}

/* After the world has started again, still under the lock. */
static void run_finalisers(void) {
    for (int c = 0; c < NCLASSES; c++) g_room[K_FINAL][c] = NULL;
    for (size_t i = 0; i < g_nspans; i++) {
        Span *s = g_spans[i];
        if (s->large || s->kind != K_FINAL) continue;
        for (uint32_t k = 0; k < s->nslots; k++) {
            uint64_t bit = (uint64_t)1 << (k & 63);
            if (FREE_BITS(s)[k >> 6] & bit) continue;
            if (MARK_BITS(s)[k >> 6] & bit) { g_live += s->size; continue; }
            char *block = s->base + (size_t)k * s->size;
            void (*fin)(void *) = *(void (**)(void *))block;
            if (fin) { *(void (**)(void *))block = NULL; fin(block + FINAL_PREFIX); }
            FREE_BITS(s)[k >> 6] |= bit;
        }
        for (uint32_t w = 0; w < s->nwords; w++) MARK_BITS(s)[w] = 0;
        s->cursor = 0;
        if (!s->owned && has_room(s)) offer(s);
    }
}
static void release_dead(void) {
    for (Span *s = g_dead_large, *next; s; s = next) {
        next = s->next;
        map_pages(s->base, s->npages, NULL);
        free(s->raw);
        drop_span(s);
    }
    for (Span *s = g_dead_small, *next; s; s = next) {
        next = s->next;
        map_pages(s->base, s->npages, NULL);
        give_chunk(s->base);
        drop_span(s);
    }
    g_dead_large = NULL; g_dead_small = NULL;
}

static void on_roots(void *lo, void *hi) { mark_range(lo, hi); }

/* With g_mu held. Does nothing on a thread the platform layer does not know. */
static void collect(void) {
    void *base = nv_plat_stack_base();
    if (!base) return;
    int64_t t0 = nv_plat_mono_ns();

    /* The work list is sized before the world stops; overflow is handled by rescan(). */
    size_t want = (size_t)1 << 16;
    for (size_t i = 0; i < g_nspans; i++) want += g_spans[i]->large ? 1 : g_spans[i]->nslots / 8;
    if (want > ((size_t)1 << 21)) want = (size_t)1 << 21;
    if (want > g_work_cap) {
        free(g_work);
        g_work = xmalloc(want * sizeof *g_work);
        g_work_cap = want;
    }
    g_nwork = 0; g_overflow = false;

    nv_plat_world_stop();
    for (size_t i = 0; i < g_nroots; i++) mark_range(g_roots[i].lo, g_roots[i].hi);
    nv_plat_world_roots(on_roots);
    __builtin_unwind_init();                    /* every callee-saved register is now in this frame */
    jmp_buf registers;
    if (setjmp(registers) == 0) mark_own_stack(base);
    rescan();
    sweep();
    nv_plat_world_resume();

    run_finalisers();
    release_dead();
    g_since = 0;
    g_threshold = g_live > MIN_THRESHOLD ? g_live : MIN_THRESHOLD;

    int64_t pause = nv_plat_mono_ns() - t0;
    g_collections++; g_pause_ns += pause;
    if (pause > g_max_pause_ns) g_max_pause_ns = pause;
}
static inline void maybe_collect(void) {
    if (!g_off && (g_stress || g_since >= g_threshold)) collect();
}

/* ── allocation ─────────────────────────────────────────────────────────── */

static void *alloc_small_slow(int cls, int kind) {
    nv_plat_mutex_lock(g_mu);
    maybe_collect();
    Span *s = t_cache.cur[kind][cls];
    void *p = s ? take_slot(s) : NULL;          /* in stress mode every allocation comes this way */
    if (!p) {
        if (s) s->owned = false;                /* full: it is listed again when a sweep frees something in it */
        s = g_room[kind][cls];
        if (s) g_room[kind][cls] = s->next;
        else {
            s = new_small_span(cls, kind);
            if (!s && !g_off) { collect(); s = g_room[kind][cls]; if (s) g_room[kind][cls] = s->next; else s = new_small_span(cls, kind); }
            if (!s) { nv_plat_mutex_unlock(g_mu); out_of_memory(); }
        }
        s->owned = true; s->next = NULL;
        t_cache.cur[kind][cls] = s;
        g_since += free_bytes(s);
        p = take_slot(s);
    }
    nv_plat_mutex_unlock(g_mu);
    return p;
}

static void *alloc_large(size_t n, int kind) {
    nv_plat_mutex_lock(g_mu);
    maybe_collect();
    /* One spare word, so that a pointer just past the end still points into the block. */
    size_t npages = (n + 8 + PAGE_BYTES - 1) >> PAGE_SHIFT;
    char *raw = calloc(npages + 1, PAGE_BYTES);
    if (!raw && !g_off) { collect(); raw = calloc(npages + 1, PAGE_BYTES); }
    if (!raw) { nv_plat_mutex_unlock(g_mu); out_of_memory(); }
    Span *s = xmalloc(sizeof(Span));
    memset(s, 0, sizeof(Span));
    s->base = (char *)(((uintptr_t)raw + PAGE_BYTES - 1) & ~(uintptr_t)(PAGE_BYTES - 1));
    s->large = true; s->kind = (uint8_t)kind; s->bytes = npages * PAGE_BYTES; s->npages = npages; s->raw = raw;
    map_pages(s->base, npages, s);
    add_span(s);
    g_since += s->bytes;
    void *p = s->base;
    nv_plat_mutex_unlock(g_mu);
    return p;
}

static inline void *alloc(int64_t bytes, int kind) {
    size_t n = bytes > 0 ? (size_t)bytes : 1;
    if (!g_ready) gc_init();
    if (n > MAX_SMALL) return alloc_large(n, kind);
    int cls = class_of(n);
    Span *s = t_cache.cur[kind][cls];
    void *p = (s && !g_stress) ? take_slot(s) : NULL;
    if (!p) p = alloc_small_slow(cls, kind);
    memset(p, 0, CLASS_SIZE[cls]);
    return p;
}

void *nv_alloc(int64_t bytes)        { return alloc(bytes, K_SCAN); }
void *nv_alloc_atomic(int64_t bytes) { return alloc(bytes, K_ATOMIC); }

void *nv_alloc_final(int64_t bytes, void (*finalise)(void *)) {
    size_t n = (size_t)(bytes > 0 ? bytes : 1) + FINAL_PREFIX;
    if (n > MAX_SMALL) nv_panic_c("a finalisable block is too large");
    if (!g_ready) gc_init();
    int cls = class_of(n);
    nv_plat_mutex_lock(g_mu);
    maybe_collect();
    Span *s = g_final_cur[cls];
    char *p = s ? take_slot(s) : NULL;
    if (!p) {
        if (s) s->owned = false;
        s = g_room[K_FINAL][cls];
        if (s) g_room[K_FINAL][cls] = s->next; else s = new_small_span(cls, K_FINAL);
        if (!s) { nv_plat_mutex_unlock(g_mu); out_of_memory(); }
        s->owned = true; s->next = NULL;
        g_final_cur[cls] = s;
        g_since += free_bytes(s);
        p = take_slot(s);
    }
    memset(p, 0, CLASS_SIZE[cls]);
    *(void (**)(void *))p = finalise;
    nv_plat_mutex_unlock(g_mu);
    return p + FINAL_PREFIX;
}

/* Gives a block back early. Only large blocks are released at once; a small one waits for the
 * collector. A pointer that is not from this heap goes to free(). */
void nv_free(void *p) {
    if (!p) return;
    Span *s = g_ready ? span_of((uintptr_t)p) : NULL;
    if (!s) { free(p); return; }
    if (!s->large) return;
    nv_plat_mutex_lock(g_mu);
    if (span_of((uintptr_t)p) == s && s->base == (char *)p && !s->dead) {
        map_pages(s->base, s->npages, NULL);
        free(s->raw);
        drop_span(s);
    }
    nv_plat_mutex_unlock(g_mu);
}

static void *regrow(void *p, int64_t bytes, int kind) {
    if (!p) return alloc(bytes, kind);
    Span *s = g_ready ? span_of((uintptr_t)p) : NULL;
    if (!s) { void *q = realloc(p, (size_t)(bytes > 0 ? bytes : 1)); if (!q) out_of_memory(); return q; }
    size_t have = s->large ? s->bytes - 8 : s->size;
    if ((size_t)bytes <= have) return p;
    void *q = alloc(bytes, s->kind == K_FINAL ? K_SCAN : s->kind);
    memcpy(q, p, have);
    nv_free(p);
    return q;
}
void *nv_realloc(void *p, int64_t bytes)        { return regrow(p, bytes, K_SCAN); }
void *nv_realloc_atomic(void *p, int64_t bytes) { return regrow(p, bytes, K_ATOMIC); }

/* ── roots, threads, control ────────────────────────────────────────────── */

/* Memory outside the heap that may hold references: a global variable, a static table. */
void nv_gc_add_root(void *p, int64_t bytes) {
    if (!g_ready) gc_init();
    nv_plat_mutex_lock(g_mu);
    if (g_nroots == g_roots_cap) {
        g_roots_cap = g_roots_cap ? g_roots_cap * 2 : 64;
        g_roots = realloc(g_roots, g_roots_cap * sizeof *g_roots);
        if (!g_roots) out_of_memory();
    }
    g_roots[g_nroots].lo = p; g_roots[g_nroots].hi = (char *)p + bytes; g_nroots++;
    nv_plat_mutex_unlock(g_mu);
}

/* Called by the platform layer on a thread that is about to end: its spans go back. */
void nv_thread_exiting(void) {
    if (!g_ready) return;
    nv_plat_mutex_lock(g_mu);
    for (int k = 0; k < 2; k++) for (int c = 0; c < NCLASSES; c++) {
        Span *s = t_cache.cur[k][c];
        if (!s) continue;
        s->owned = false;
        if (has_room(s)) offer(s);
        t_cache.cur[k][c] = NULL;
    }
    nv_plat_mutex_unlock(g_mu);
}

void nv_gc_collect(void) {
    if (!g_ready) gc_init();
    nv_plat_mutex_lock(g_mu);
    if (!g_off) collect();
    nv_plat_mutex_unlock(g_mu);
}
/* Memory outside the heap that a heap object owns and its finaliser frees (a Buffer's pages): it
 * counts towards the next collection, or a program that makes many would never run one. */
void nv_gc_external(int64_t bytes) {
    if (!g_ready) gc_init();
    nv_plat_mutex_lock(g_mu);
    g_since += (size_t)(bytes > 0 ? bytes : 0);
    maybe_collect();
    nv_plat_mutex_unlock(g_mu);
}
/* Bytes in use after the last collection, plus what has been allocated since. */
int64_t nv_gc_heap_bytes(void) { return (int64_t)(g_live + g_since); }

void nv_gc_start(void) { gc_init(); }
void nv_gc_report(void) {
    if (!g_stats) return;
    fprintf(stderr, "gc: %lld collections, %.1f ms paused in all, longest %.1f ms, %.1f MB live after the last\n",
            (long long)g_collections, (double)g_pause_ns / 1e6, (double)g_max_pause_ns / 1e6, (double)g_live / (1024.0 * 1024.0));
}
