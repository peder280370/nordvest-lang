/* nv_gpu.c — Buffer<T>, and running the kernels of `gpu` expressions.
 *
 * A kernel comes from the compiler twice (backend/Kernels.kt): as source for the graphics
 * processor, and as a C function, its twin, that computes the same on the CPU. Which one runs is
 * decided here: the back end the kernel names, where there is one and it finds a device, and
 * otherwise the twin on every core. NV_GPU=off asks for the twin, and NV_GPU_STATS=1 for what each
 * expression cost.
 *
 * A kernel cannot panic where it runs. It leaves a code behind instead, carries on with a zero,
 * and the panic is raised here when it has finished.
 */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <inttypes.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

const NvType nv_type_buffer = { "Buffer", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };

#define PAGE 16384              /* the largest page of a supported system: Metal takes whole pages only */

static int64_t elem_bytes(int64_t kind) { return kind == NV_B_F32X4 ? 16 : kind == NV_B_I64 ? 8 : 4; }

/* Pages that a collected Buffer had, kept for the next one of the same size: a program that makes a
 * Buffer at each step then touches no new memory, and the device's view of the pages is kept too.
 * Not memory of the collector, and never an object's only reference. */
#define KEPT 8
#define KEPT_BYTES ((int64_t)1 << 30)
static struct { void *data; int64_t bytes; void *gpu; void (*drop)(void *); } g_kept[KEPT];
static int64_t g_kept_lock, g_kept_bytes;

static void kept_lock(void) { while (nv_atomic_add(&g_kept_lock, 1) != 1) nv_atomic_add(&g_kept_lock, -1); }
static void kept_unlock(void) { nv_atomic_add(&g_kept_lock, -1); }

static void buffer_finalise(void *p) {
    NvBuffer *b = p;
    kept_lock();
    for (int i = 0; i < KEPT && b->data; i++) {
        if (g_kept[i].data || g_kept_bytes + b->bytes > KEPT_BYTES) continue;
        g_kept[i].data = b->data; g_kept[i].bytes = b->bytes; g_kept[i].gpu = b->gpu; g_kept[i].drop = b->drop;
        g_kept_bytes += b->bytes;
        b->data = NULL;
    }
    kept_unlock();
    if (!b->data) return;
    if (b->gpu && b->drop) b->drop(b->gpu);
    nv_plat_pages_free(b->data, b->bytes);
}

/* A Buffer of `len` elements. With `zero` they are 0; without, they are whatever they were, for a caller
 * that writes every one. */
static NvBuffer *buffer_make(int64_t kind, int64_t len, int zero) {
    if (len < 0) nv_panic_c("a Buffer cannot have a negative length");
    int64_t bytes = (len * elem_bytes(kind) + PAGE - 1) / PAGE * PAGE;
    if (bytes == 0) bytes = PAGE;
    nv_gc_external(bytes);
    NvBuffer *b = nv_alloc_final(sizeof *b, buffer_finalise);
    b->h.rc = 1; b->h.type = &nv_type_buffer;
    b->len = len; b->kind = kind; b->bytes = bytes;
    kept_lock();
    for (int i = 0; i < KEPT && !b->data; i++) {
        if (!g_kept[i].data || g_kept[i].bytes != bytes) continue;
        b->data = g_kept[i].data; b->gpu = g_kept[i].gpu; b->drop = g_kept[i].drop;
        g_kept[i].data = NULL;
        g_kept_bytes -= bytes;
    }
    kept_unlock();
    if (b->data) { if (zero) memset(b->data, 0, (size_t)bytes); return b; }
    b->data = nv_plat_pages_alloc(bytes);
    if (!b->data) nv_panic_c("out of memory for a Buffer");
    return b;
}
NvBuffer *nv_buffer_new(int64_t kind, int64_t len) { return buffer_make(kind, len, 1); }
void   *nv_buffer_data(NvBuffer *b) { return b->data; }
int64_t nv_buffer_len(NvBuffer *b) { return b->len; }

static inline void at(NvBuffer *b, int64_t i) {
    if (i < 0 || i >= b->len) {
        char m[96]; snprintf(m, sizeof m, "index %lld out of range for a Buffer of length %lld", (long long)i, (long long)b->len);
        nv_panic_c(m);
    }
}
double  nv_buffer_get_f(NvBuffer *b, int64_t i) { at(b, i); return (double)((float *)b->data)[i]; }
int64_t nv_buffer_get_i(NvBuffer *b, int64_t i) { at(b, i); return (int64_t)((int32_t *)b->data)[i]; }
double  nv_buffer_get_lane(NvBuffer *b, int64_t i, int64_t k) { at(b, i); return (double)((float *)b->data)[4 * i + k]; }
void nv_buffer_set_f(NvBuffer *b, int64_t i, double v) { at(b, i); ((float *)b->data)[i] = (float)v; }
void nv_buffer_set_i(NvBuffer *b, int64_t i, int64_t v) {
    at(b, i);
    if (v != (int32_t)v) nv_panic_c("a Buffer<i32> holds whole numbers of 32 bits, and this one does not fit");
    ((int32_t *)b->data)[i] = (int32_t)v;
}
void nv_buffer_set_lane(NvBuffer *b, int64_t i, int64_t k, double v) { at(b, i); ((float *)b->data)[4 * i + k] = (float)v; }

/* Buffer.from(xs): [float] becomes Buffer<f32>, [int] becomes Buffer<i32>. */
NvBuffer *nv_buffer_from(NvArray *a, int64_t kind) {
    NvBuffer *b = nv_buffer_new(kind, a->len);
    if (kind == NV_B_F32) for (int64_t i = 0; i < a->len; i++) ((float *)b->data)[i] = (float)nv_to_f(a->data[i]);
    else for (int64_t i = 0; i < a->len; i++) nv_buffer_set_i(b, i, a->data[i]);
    return b;
}
NvArray *nv_buffer_to_array(NvBuffer *b) {
    NvArray *a = nv_array_new(b->len, b->kind == NV_B_F32 ? &nv_desc_float : &nv_desc_int);
    if (b->kind == NV_B_F32) for (int64_t i = 0; i < b->len; i++) nv_array_push(a, nv_from_f((double)((float *)b->data)[i]));
    else for (int64_t i = 0; i < b->len; i++) nv_array_push(a, (nv_word)((int32_t *)b->data)[i]);
    return a;
}

/* ── running a kernel ───────────────────────────────────────────────────── */

static int g_mode;      /* 0 not asked yet, 1 the back end, 2 the twin */
static bool on_device(void) {
    if (!g_mode) {
        char *v = nv_plat_getenv("NV_GPU");
        g_mode = (v && (!strcmp(v, "off") || !strcmp(v, "0"))) ? 2 : 1;
        free(v);
    }
    return g_mode == 1;
}

typedef struct { NvKernel *k; int64_t i0, j0, ni, nj, n, next, chunk; void *out; const nv_word *args; int32_t *err; } TwinJob;

static void twin_worker(void *arg) {
    TwinJob *j = arg;
    for (;;) {
        int64_t lo = nv_atomic_add(&j->next, j->chunk) - j->chunk;
        if (lo >= j->n) return;
        int64_t hi = lo + j->chunk < j->n ? lo + j->chunk : j->n;
        j->k->twin(j->i0, j->j0, j->ni, j->nj, lo, hi, j->out, j->args, j->err);
    }
}
/* The twin over `n` rows or groups, on every core. */
static void twin_run(NvKernel *k, int64_t i0, int64_t j0, int64_t ni, int64_t nj, int64_t n, void *out, const nv_word *args, int32_t *err) {
    int workers = nv_plat_cpu_count();
    if (workers > n) workers = (int)n;
    if (workers > 64) workers = 64;
    TwinJob j = { k, i0, j0, ni, nj, n, 0, n / (workers * 8) > 0 ? n / (workers * 8) : 1, out, args, err };
    NvThread *th[64];
    /* Threads cost more than a small job: the first piece is timed, and what would be done in a fifth of a
     * millisecond is done here. */
    if (workers > 1) {
        int64_t began = nv_plat_mono_ns();
        j.next = j.chunk;
        k->twin(i0, j0, ni, nj, 0, j.chunk, out, args, err);
        int64_t rest = (nv_plat_mono_ns() - began) * ((n - j.chunk) / j.chunk + 1);
        if (rest < 200000) workers = 1;
    }
    for (int w = 1; w < workers; w++) th[w] = nv_plat_thread_start(twin_worker, &j);
    twin_worker(&j);
    for (int w = 1; w < workers; w++) if (th[w]) nv_plat_thread_join(th[w]);
}

/* ── a Buffer as bytes, and bytes as a Buffer (std.bytes) ─────────────────────────────────────
 * For a file or a socket: the numbers as they lie in memory, four bytes each, which on every
 * system nv runs on is the least significant byte first. Each way is one copy. */
NvBytes *nv_buffer_to_bytes(NvBuffer *b) { return nv_bytes_from(b->data, b->len * elem_bytes(b->kind)); }

/* A Buffer of `kind` holding the numbers the bytes are, or NULL where they are no whole number of them. */
NvBuffer *nv_buffer_from_bytes(NvBytes *s, int64_t kind) {
    int64_t each = elem_bytes(kind);
    if (s->len % each != 0) return NULL;
    NvBuffer *b = buffer_make(kind, s->len / each, 0);
    if (s->len > 0) memcpy(b->data, s->data, (size_t)s->len);
    return b;
}

/* A Buffer<i32> with an element for each byte. */
NvBuffer *nv_buffer_from_each_byte(NvBytes *s) {
    NvBuffer *b = buffer_make(NV_B_I32, s->len, 0);
    int32_t *to = b->data;
    for (int64_t i = 0; i < s->len; i++) to[i] = s->data[i];
    return b;
}

static _Noreturn void failed(NvKernel *k, int32_t code) {
    const char *what =
        code & NV_E_INDEX  ? "an index was out of range" :
        code & NV_E_DIVIDE ? "an integer was divided by zero" :
        code & NV_E_FIT    ? "a whole number did not fit the 32 bits of a Buffer<i32>" :
        code & NV_E_POWER  ? "an integer was raised to a negative power" :
        code & NV_E_LONG   ? "a loop inside it would run more than 2147483647 times" :
                             "an assertion or a contract failed";
    char m[512]; snprintf(m, sizeof m, "in the gpu expression at %s: %s", k->where, what);
    nv_panic_c(m);
}

/* NV_GPU_STATS=1: what each gpu expression cost, said on the standard error stream when the program
 * ends, the dearest first: where it is written, how often it ran, the time in all and for a run, and
 * how many elements a run made. The time is from the call to the result, so it holds the starting of
 * the kernel and the waiting for it. The first run of each is left out: it compiles the kernel. */
typedef struct { NvKernel *k; int64_t runs, ns, elements, first_ns; } KernelCost;
static KernelCost *g_costs;
static int64_t g_cost_count, g_cost_room;
static int g_stats;     /* 0 not asked yet, 1 counting, 2 not */
static NvMutex *g_cost_lock;

static int by_cost(const void *a, const void *b) {
    int64_t x = ((const KernelCost *)a)->ns, y = ((const KernelCost *)b)->ns;
    return x < y ? 1 : x > y ? -1 : 0;
}
static void costs_report(void) {
    int64_t all = 0, runs = 0;
    qsort(g_costs, (size_t)g_cost_count, sizeof *g_costs, by_cost);
    for (int64_t i = 0; i < g_cost_count; i++) { all += g_costs[i].ns; runs += g_costs[i].runs; }
    fprintf(stderr, "nv: gpu expressions %s: %" PRId64 " runs after the first of each, %.1f ms in all\n",
            on_device() ? "on the device" : "on the cores", runs, (double)all / 1e6);
    fprintf(stderr, "nv: %10s %6s %8s %10s %12s %10s  %s\n", "ms", "share", "runs", "µs a run", "elements", "first, ms", "where");
    for (int64_t i = 0; i < g_cost_count; i++) {
        KernelCost *c = &g_costs[i];
        fprintf(stderr, "nv: %10.1f %5.1f%% %8" PRId64 " %10.0f %12" PRId64 " %10.1f  %s\n", (double)c->ns / 1e6,
                all ? 100.0 * (double)c->ns / (double)all : 0.0, c->runs, c->runs ? (double)c->ns / 1e3 / (double)c->runs : 0.0,
                c->runs ? c->elements / c->runs : 0, (double)c->first_ns / 1e6, c->k->where);
    }
}
static bool counting(void) {
    if (!g_stats) {
        char *v = nv_plat_getenv("NV_GPU_STATS");
        g_stats = (v && *v && strcmp(v, "0")) ? 1 : 2;
        free(v);
        if (g_stats == 1) { g_cost_lock = nv_plat_mutex_new(); atexit(costs_report); }
    }
    return g_stats == 1;
}
static void cost_of(NvKernel *k, int64_t ns, int64_t elements) {
    nv_plat_mutex_lock(g_cost_lock);
    int64_t i = 0;
    while (i < g_cost_count && g_costs[i].k != k) i++;
    if (i == g_cost_count) {
        if (g_cost_count == g_cost_room) g_costs = realloc(g_costs, (size_t)(g_cost_room = g_cost_room ? 2 * g_cost_room : 64) * sizeof *g_costs);
        g_costs[g_cost_count++] = (KernelCost){ k, 0, 0, 0, ns };
    } else { g_costs[i].runs++; g_costs[i].ns += ns; g_costs[i].elements += elements; }
    nv_plat_mutex_unlock(g_cost_lock);
}

/* `gw` by `gh` threads on the device, or `rows` calls of the twin. */
static void run(NvKernel *k, int64_t i0, int64_t j0, int64_t ni, int64_t nj, NvBuffer *out, int64_t gw, int64_t gh, int64_t rows, NvArray *args) {
    int32_t err = 0;
    const nv_word *a = args ? args->data : NULL;
    int64_t began = counting() ? nv_plat_mono_ns() : 0;
    if (!(on_device() && k->backend && k->backend(k, i0, j0, ni, nj, out, gw, gh, a, &err)))
        twin_run(k, i0, j0, ni, nj, rows, out->data, a, &err);
    if (began) cost_of(k, nv_plat_mono_ns() - began, gw * gh);
    if (err) failed(k, err);
}

/* `[body for i ∈ … for j ∈ … gpu]`: one element for each index, row after row. */
NvBuffer *nv_gpu_map(NvKernel *k, int64_t i0, int64_t ni, int64_t j0, int64_t nj, NvArray *args) {
    if (ni < 0) ni = 0;
    if (k->dims == 1) nj = 1; else if (nj < 0) nj = 0;
    NvBuffer *out = buffer_make(k->out, ni * nj, 0);
    if (ni * nj > 0) run(k, i0, j0, ni, nj, out, k->dims == 1 ? ni : nj, k->dims == 1 ? 1 : ni, ni, args);
    return out;
}

/* A reduction: each thread combines NV_GROUP terms, and the groups are combined here. */
static NvBuffer *partials(NvKernel *k, int64_t i0, int64_t n, NvArray *args) {
    int64_t groups = (n + NV_GROUP - 1) / NV_GROUP;
    NvBuffer *out = buffer_make(k->out, groups, 0);
    if (groups > 0) run(k, i0, 0, n, 1, out, groups, 1, groups, args);
    return out;
}
double nv_gpu_reduce_f(NvKernel *k, int64_t i0, int64_t n, NvArray *args) {
    if (n < 0) n = 0;
    NvBuffer *p = partials(k, i0, n, args);
    const float *v = p->data;
    double r = k->op == NV_K_PRODUCT ? 1.0 : 0.0;
    for (int64_t g = 0; g < p->len; g++) { if (k->op == NV_K_PRODUCT) r *= (double)v[g]; else r += (double)v[g]; }
    return r;
}
int64_t nv_gpu_reduce_i(NvKernel *k, int64_t i0, int64_t n, NvArray *args) {
    if (n < 0) n = 0;
    NvBuffer *p = partials(k, i0, n, args);
    const int64_t *v = p->data;
    /* Wrapping, as + and * on int do. */
    uint64_t r = (k->op == NV_K_PRODUCT || k->op == NV_K_ALL) ? 1 : 0;
    for (int64_t g = 0; g < p->len; g++) switch (k->op) {
        case NV_K_PRODUCT: r *= (uint64_t)v[g]; break;
        case NV_K_ALL:     r &= (uint64_t)(v[g] != 0); break;
        case NV_K_ANY:     r |= (uint64_t)(v[g] != 0); break;
        default:           r += (uint64_t)v[g]; break;
    }
    return (int64_t)r;
}
