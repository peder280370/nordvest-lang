/* nv_lib.c — the functions behind the standard library modules (std.fs,
 * std.io, std.fmt, std.hash, std.json, std.log, std.rand, std.time, …).
 *
 * These are reached from Nordvest through `@extern(fn: "nv_…")`. For such
 * functions `T?` of a reference type is a plain pointer that may be NULL.
 * Portable C11: the operating system is reached through nv_platform.h only.
 */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <inttypes.h>
#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* From nv_std.c. */
NvStr *nv_str_to_lower(NvStr *s);
NvStr *nv_str_slice(NvStr *s, int64_t from, int64_t to);
NvBox *nv_str_to_int(NvStr *s);
NvBox *nv_str_to_float(NvStr *s);

static NvStr *S(const char *c) { return nv_str_from_c(c); }
static NvStr *take_c(char *c) { NvStr *s = nv_str_from_c(c ? c : ""); free(c); return s; }

/* ── handles: data attached to an object by identity ────────────────────── */

typedef struct Handle { void *key; void *value; struct Handle *next; } Handle;
static Handle *g_handles[257];
static NvMutex *g_handle_mu;
static void hlock(void) {
    if (!g_handle_mu) { g_handle_mu = nv_plat_mutex_new(); nv_gc_add_root(g_handles, (int64_t)sizeof g_handles); }
    nv_plat_mutex_lock(g_handle_mu);
}
static void hunlock(void) { nv_plat_mutex_unlock(g_handle_mu); }
void nv_handle_put(void *key, void *value) {
    hlock();
    Handle *h = nv_alloc(sizeof *h); size_t b = ((uintptr_t)key >> 4) % 257;
    h->key = key; h->value = value; h->next = g_handles[b]; g_handles[b] = h;
    hunlock();
}
void *nv_handle_get(void *key) {
    void *v = NULL;
    hlock();
    for (Handle *h = g_handles[((uintptr_t)key >> 4) % 257]; h; h = h->next) if (h->key == key) { v = h->value; break; }
    hunlock();
    return v;
}
void *nv_handle_take(void *key) {
    void *v = NULL;
    hlock();
    for (Handle **p = &g_handles[((uintptr_t)key >> 4) % 257]; *p; p = &(*p)->next)
        if ((*p)->key == key) { Handle *h = *p; v = h->value; *p = h->next; break; }
    hunlock();
    return v;
}

/* ── legacy typed collection helpers (std.collections, std.iter) ────────── */

static NvArray *pushed(NvArray *a, nv_word v) { nv_array_push(a, v); return a; }
bool     nv_arr_contains_i64(NvArray *a, int64_t v) { return nv_array_contains(a, v); }
bool     nv_arr_contains_str(NvArray *a, NvStr *v)  { return nv_array_contains(a, NV_W(v)); }
int64_t  nv_arr_index_of_i64(NvArray *a, int64_t v) { return nv_array_index_of(a, v); }
int64_t  nv_arr_index_of_str(NvArray *a, NvStr *v)  { return nv_array_index_of(a, NV_W(v)); }
int64_t  nv_arr_first_i64(NvArray *a) { return nv_array_get(a, 0); }
NvStr   *nv_arr_first_str(NvArray *a) { return NV_P(nv_array_get(a, 0)); }
int64_t  nv_arr_last_i64(NvArray *a)  { return nv_array_get(a, a->len - 1); }
NvStr   *nv_arr_last_str(NvArray *a)  { return NV_P(nv_array_get(a, a->len - 1)); }
NvArray *nv_arr_push_i64(NvArray *a, int64_t v) { return pushed(a, v); }
NvArray *nv_arr_push_str(NvArray *a, NvStr *v)  { return pushed(a, NV_W(v)); }
NvArray *nv_arr_reverse_i64(NvArray *a) { return nv_array_reversed(a); }
NvArray *nv_arr_reverse_str(NvArray *a) { return nv_array_reversed(a); }
NvArray *nv_arr_slice_i64(NvArray *a, int64_t f, int64_t t) { return nv_array_slice(a, f, t); }
NvArray *nv_arr_slice_str(NvArray *a, int64_t f, int64_t t) { return nv_array_slice(a, f, t); }
NvArray *nv_arr_sort_i64(NvArray *a) { return nv_array_sorted(a); }
NvArray *nv_arr_sort_str(NvArray *a) { return nv_array_sorted(a); }

NvMap *nv_map_new(void) { return nv_map_make(&nv_desc_ref, &nv_desc_ref); }
NvMap *nv_map_set_str(NvMap *m, NvStr *k, NvStr *v) { nv_map_set(m, NV_W(k), NV_W(v)); return m; }
NvStr *nv_map_get_str(NvMap *m, NvStr *k) { nv_word v; return nv_map_find(m, NV_W(k), &v) ? NV_P(v) : NULL; }
bool   nv_map_has_str(NvMap *m, NvStr *k) { return nv_map_has(m, NV_W(k)); }

NvArray *nv_iter_range(int64_t a, int64_t b) { return nv_range(a, b); }
NvArray *nv_iter_range_step(int64_t a, int64_t b, int64_t step) {
    NvArray *r = nv_array_new(0, &nv_desc_int);
    if (step > 0) for (int64_t i = a; i < b; i += step) nv_array_push(r, i);
    else if (step < 0) for (int64_t i = a; i > b; i += step) nv_array_push(r, i);
    return r;
}
NvArray *nv_iter_repeat_int(int64_t v, int64_t n) { NvArray *r = nv_array_new(n, &nv_desc_int); for (int64_t i = 0; i < n; i++) nv_array_push(r, v); return r; }
NvArray *nv_iter_repeat_str(NvStr *v, int64_t n) { NvArray *r = nv_array_new(n, &nv_desc_ref); for (int64_t i = 0; i < n; i++) nv_array_push(r, NV_W(v)); return r; }
NvArray *nv_iter_chain_int(NvArray *a, NvArray *b) { return nv_array_concat(a, b); }
NvArray *nv_iter_chain_str(NvArray *a, NvArray *b) { return nv_array_concat(a, b); }

int64_t nv_str_parse_int(NvStr *s) { NvBox *b = nv_str_to_int(s); return b ? b->value : 0; }
double  nv_str_parse_float(NvStr *s) { NvBox *b = nv_str_to_float(s); return b ? nv_to_f(b->value) : 0.0; }

/* ── assertions (std.test) ──────────────────────────────────────────────── */

void nv_assert(bool cond, NvStr *msg) { if (!cond) nv_panic(nv_str_concat(S("assertion failed: "), msg)); }
void nv_fail(NvStr *msg) { nv_panic(msg); }
void nv_assert_ok(NvResult *r)  { if (r->is_err) nv_panic(nv_str_concat(S("expected Ok, got Err: "), nv_error_message(NV_P(r->value)))); }
void nv_assert_err(NvResult *r) { if (!r->is_err) nv_panic_c("expected Err, got Ok"); }
void nv_assert_nil(void *v)     { if (v) nv_panic_c("expected nil"); }
void nv_assert_not_nil(void *v) { if (!v) nv_panic_c("expected a value, got nil"); }
void nv_assert_eq(nv_word a, nv_word b, const NvDesc *d) {
    if (nv_eq(a, b, d)) return;
    nv_panic(nv_str_concat(nv_str_concat(nv_str_concat(S("expected "), nv_to_str(b, d)), S(", got ")), nv_to_str(a, d)));
}

/* ── files (std.io): a file handle is a string object carrying the path ─── */

static NvStr *open_file(NvStr *path, const char *mode) {
    FILE *f = fopen(path->data, mode);
    if (!f) return NULL;
    NvStr *h = nv_str_new(path->data, path->len);
    nv_handle_put(h, f);
    return h;
}
NvStr *nv_file_open_read(NvStr *p)   { return open_file(p, "rb"); }
NvStr *nv_file_open_write(NvStr *p)  { return open_file(p, "wb"); }
NvStr *nv_file_open_append(NvStr *p) { return open_file(p, "ab"); }
void   nv_file_close(NvStr *h) { FILE *f = nv_handle_take(h); if (f) fclose(f); }
bool   nv_file_exists(NvStr *p) { return nv_plat_exists(p->data); }
static NvStr *slurp(FILE *f) {
    size_t cap = 4096, len = 0, n; char *buf = malloc(cap);
    while ((n = fread(buf + len, 1, cap - len, f)) > 0) { len += n; if (len == cap) buf = realloc(buf, cap *= 2); }
    NvStr *s = nv_str_new(buf, (int64_t)len); free(buf); return s;
}
NvStr *nv_file_read_all(NvStr *h) { FILE *f = nv_handle_get(h); return f ? slurp(f) : S(""); }
NvStr *nv_file_read_line(NvStr *h) {
    FILE *f = nv_handle_get(h);
    if (!f) return NULL;
    size_t cap = 128, len = 0; char *buf = malloc(cap); int c;
    while ((c = fgetc(f)) != EOF && c != '\n') { if (len + 1 >= cap) buf = realloc(buf, cap *= 2); buf[len++] = (char)c; }
    if (c == EOF && len == 0) { free(buf); return NULL; }
    if (len && buf[len - 1] == '\r') len--;
    NvStr *s = nv_str_new(buf, (int64_t)len); free(buf); return s;
}
void nv_file_write(NvStr *h, NvStr *s)   { FILE *f = nv_handle_get(h); if (f) fwrite(s->data, 1, (size_t)s->len, f); }
void nv_file_writeln(NvStr *h, NvStr *s) { FILE *f = nv_handle_get(h); if (f) { fwrite(s->data, 1, (size_t)s->len, f); fputc('\n', f); } }

/* ── file system (std.fs) ───────────────────────────────────────────────── */

NvStr *nv_fs_read_text(NvStr *p) { FILE *f = fopen(p->data, "rb"); if (!f) return NULL; NvStr *s = slurp(f); fclose(f); return s; }
static bool write_text(NvStr *p, NvStr *t, const char *mode) {
    FILE *f = fopen(p->data, mode); if (!f) return false;
    bool ok = fwrite(t->data, 1, (size_t)t->len, f) == (size_t)t->len;
    return fclose(f) == 0 && ok;
}
void    nv_fs_write_text(NvStr *p, NvStr *t)  { write_text(p, t, "wb"); }
void    nv_fs_append_text(NvStr *p, NvStr *t) { write_text(p, t, "ab"); }
bool    nv_fs_try_write(NvStr *p, NvStr *t, bool append) { return write_text(p, t, append ? "ab" : "wb"); }
/* A file as an array of its bytes, each an int in [0, 255]; NULL if it cannot be opened. */
NvArray *nv_fs_read_bytes(NvStr *p) {
    FILE *f = fopen(p->data, "rb"); if (!f) return NULL;
    NvStr *s = slurp(f); fclose(f);
    return nv_str_bytes(s);
}
/* Writes the low byte of each element. False if the file cannot be opened or written in full. */
bool nv_fs_write_bytes(NvStr *p, NvArray *a) {
    FILE *f = fopen(p->data, "wb"); if (!f) return false;
    unsigned char buf[4096]; bool ok = true;
    for (int64_t i = 0; i < a->len && ok; ) {
        size_t n = 0;
        while (n < sizeof buf && i < a->len) buf[n++] = (unsigned char)a->data[i++];
        ok = fwrite(buf, 1, n, f) == n;
    }
    return fclose(f) == 0 && ok;
}
bool    nv_fs_exists(NvStr *p)  { return nv_plat_exists(p->data); }
bool    nv_fs_is_dir(NvStr *p)  { return nv_plat_is_dir(p->data); }
bool    nv_fs_is_file(NvStr *p) { return nv_plat_is_file(p->data); }
int64_t nv_fs_mkdir(NvStr *p)   { return nv_plat_mkdir(p->data); }
int64_t nv_fs_rm(NvStr *p)      { return nv_plat_remove(p->data); }
int64_t nv_fs_rename(NvStr *a, NvStr *b) { return nv_plat_rename(a->data, b->data); }
int64_t nv_fs_size(NvStr *p)    { return nv_plat_file_size(p->data); }
NvStr  *nv_fs_cwd(void)         { return take_c(nv_plat_cwd()); }
int64_t nv_fs_chdir(NvStr *p)   { return nv_plat_chdir(p->data); }
NvArray *nv_fs_list_dir(NvStr *p) {
    int64_t n = 0; char **names = nv_plat_list_dir(p->data, &n);
    NvArray *a = nv_array_new(n, &nv_desc_ref);
    for (int64_t i = 0; i < n; i++) nv_array_push(a, NV_W(take_c(names[i])));
    free(names);
    return nv_array_sorted(a);
}
static bool is_sep(char c) { return c == '/' || c == nv_plat_path_sep(); }
NvStr *nv_fs_join_path(NvStr *base, NvStr *part) {
    if (!base->len) return part;
    if (part->len && is_sep(part->data[0])) return part;
    if (is_sep(base->data[base->len - 1])) return nv_str_concat(base, part);
    return nv_str_concat(nv_str_concat(base, S("/")), part);
}
static int64_t last_sep(NvStr *p) { for (int64_t i = p->len - 1; i >= 0; i--) if (is_sep(p->data[i])) return i; return -1; }
NvStr *nv_fs_parent_dir(NvStr *p) { int64_t i = last_sep(p); return i < 0 ? S(".") : i == 0 ? S("/") : nv_str_new(p->data, i); }
NvStr *nv_fs_file_name(NvStr *p)  { int64_t i = last_sep(p); return nv_str_new(p->data + i + 1, p->len - i - 1); }
NvStr *nv_fs_file_ext(NvStr *p) {
    int64_t s = last_sep(p);
    for (int64_t i = p->len - 1; i > s + 1; i--) if (p->data[i] == '.') return nv_str_new(p->data + i + 1, p->len - i - 1);
    return S("");
}

/* ── processes (std.process) ────────────────────────────────────────────── */

NvStr  *nv_process_capture(NvStr *cmd) { int rc; return take_c(nv_plat_capture(cmd->data, &rc)); }
int64_t nv_process_run(NvStr *cmd) { int rc = -1; free(nv_plat_capture(cmd->data, &rc)); return rc; }
int64_t nv_process_chdir(NvStr *p) { return nv_plat_chdir(p->data); }
NvStr  *nv_process_cwd(void) { return take_c(nv_plat_cwd()); }
void    nv_process_exit(int64_t code) { fflush(stdout); exit((int)code); }
NvStr  *nv_process_getenv(NvStr *n) { char *v = nv_plat_getenv(n->data); return v ? take_c(v) : NULL; }
void    nv_process_setenv(NvStr *n, NvStr *v) { nv_plat_setenv(n->data, v->data); }
int64_t nv_process_pid(void) { return nv_plat_pid(); }

/* ── time (std.time) ────────────────────────────────────────────────────── */

int64_t nv_time_now_ms(void) { return nv_plat_wall_ms(); }
double  nv_time_now_float(void) { return (double)nv_plat_wall_ms() / 1000.0; }
int64_t nv_time_monotonic_ns(void) { return nv_plat_mono_ns(); }
void    nv_time_sleep_ms(int64_t ms) { nv_plat_sleep_ms(ms); }

/* ── random numbers (std.rand): xoshiro256** ────────────────────────────── */

static uint64_t g_rng[4]; static bool g_rng_ready;
static uint64_t splitmix(uint64_t *x) { uint64_t z = (*x += 0x9E3779B97F4A7C15ull); z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ull; z = (z ^ (z >> 27)) * 0x94D049BB133111EBull; return z ^ (z >> 31); }
void nv_rand_seed(int64_t s) { uint64_t x = (uint64_t)s; for (int i = 0; i < 4; i++) g_rng[i] = splitmix(&x); g_rng_ready = true; }
void nv_rand_init(void) { nv_rand_seed((int64_t)nv_plat_entropy()); }
static uint64_t rotl(uint64_t x, int k) { return (x << k) | (x >> (64 - k)); }
static uint64_t rng_next(void) {
    if (!g_rng_ready) nv_rand_init();
    uint64_t r = rotl(g_rng[1] * 5, 7) * 9, t = g_rng[1] << 17;
    g_rng[2] ^= g_rng[0]; g_rng[3] ^= g_rng[1]; g_rng[1] ^= g_rng[2]; g_rng[0] ^= g_rng[3]; g_rng[2] ^= t; g_rng[3] = rotl(g_rng[3], 45);
    return r;
}
int64_t nv_rand_next(void) { return (int64_t)(rng_next() >> 1); }
int64_t nv_rand_int(int64_t lo, int64_t hi) { return hi <= lo ? lo : lo + (int64_t)(rng_next() % (uint64_t)(hi - lo)); }
double  nv_rand_float(void) { return (double)(rng_next() >> 11) * (1.0 / 9007199254740992.0); }
bool    nv_rand_bool(void) { return rng_next() >> 63; }

/* ── formatting (std.fmt) ───────────────────────────────────────────────── */

NvStr *nv_fmt_int(int64_t n, int64_t width, NvStr *pad, int64_t radix) {
    char digits[72]; int k = 0; uint64_t u = (uint64_t)(n < 0 ? -n : n);
    if (radix < 2 || radix > 36) radix = 10;
    do { int d = (int)(u % (uint64_t)radix); digits[k++] = (char)(d < 10 ? '0' + d : 'a' + d - 10); u /= (uint64_t)radix; } while (u);
    char out[160]; int o = 0;
    char pc = pad && pad->len ? pad->data[0] : ' ';
    int total = k + (n < 0);
    if (n < 0 && pc == '0') out[o++] = '-';
    for (int64_t i = total; i < width && o < 80; i++) out[o++] = pc;
    if (n < 0 && pc != '0') out[o++] = '-';
    while (k) out[o++] = digits[--k];
    return nv_str_new(out, o);
}
NvStr *nv_fmt_float(double x, int64_t precision, NvStr *notation) {
    char b[400]; char n = notation && notation->len ? notation->data[0] : 'f';
    if (n != 'e' && n != 'g' && n != 'E' && n != 'G') n = 'f';
    char spec[8] = { '%', '.', '*', n, 0 };
    int len = snprintf(b, sizeof b, spec, (int)(precision < 0 ? 6 : precision), x);
    return nv_str_new(b, len);
}
NvStr *nv_fmt_truncate(NvStr *s, int64_t width, NvStr *suffix) {
    if (nv_str_len(s) <= width) return s;
    int64_t keep = width - nv_str_len(suffix);
    return nv_str_concat(nv_str_slice(s, 0, keep < 0 ? 0 : keep), suffix);
}
NvStr *nv_fmt_file_size(int64_t bytes) {
    static const char *units[] = { "B", "KB", "MB", "GB", "TB", "PB" };
    char b[48];
    if (bytes < 1024) { int n = snprintf(b, sizeof b, "%" PRId64 " B", bytes); return nv_str_new(b, n); }
    double v = (double)bytes; int u = 0;
    while (v >= 1024.0 && u < 5) { v /= 1024.0; u++; }
    int n = snprintf(b, sizeof b, "%.1f %s", v, units[u]);
    return nv_str_new(b, n);
}
NvStr *nv_fmt_duration(int64_t ms) {
    char b[64]; int n;
    if (ms < 1000) n = snprintf(b, sizeof b, "%" PRId64 "ms", ms);
    else if (ms < 60000) n = snprintf(b, sizeof b, "%" PRId64 "s", ms / 1000);
    else if (ms < 3600000) n = snprintf(b, sizeof b, "%" PRId64 "m %" PRId64 "s", ms / 60000, ms / 1000 % 60);
    else n = snprintf(b, sizeof b, "%" PRId64 "h %" PRId64 "m", ms / 3600000, ms / 60000 % 60);
    return nv_str_new(b, n);
}
NvStr *nv_fmt_thousands(int64_t n, NvStr *sep) {
    char digits[32]; int k = snprintf(digits, sizeof digits, "%" PRIu64, (uint64_t)(n < 0 ? -n : n));
    NvStr *out = n < 0 ? S("-") : S("");
    for (int i = 0; i < k; i++) {
        if (i && (k - i) % 3 == 0) out = nv_str_concat(out, sep);
        out = nv_str_concat(out, nv_str_new(digits + i, 1));
    }
    return out;
}

/* ── logging (std.log) ──────────────────────────────────────────────────── */

static int g_log_level = 2;      /* trace 0, debug 1, info 2, warn 3, error 4, fatal 5 */
static void log_at(int level, const char *tag, NvStr *msg, NvStr *cause) {
    if (level < g_log_level) return;
    fflush(stdout);
    if (cause) fprintf(stderr, "[%s] %s: %s\n", tag, msg->data, cause->data);
    else fprintf(stderr, "[%s] %s\n", tag, msg->data);
}
void nv_log_trace(NvStr *m) { log_at(0, "TRACE", m, NULL); }
void nv_log_debug(NvStr *m) { log_at(1, "DEBUG", m, NULL); }
void nv_log_info(NvStr *m)  { log_at(2, "INFO", m, NULL); }
void nv_log_warn(NvStr *m)  { log_at(3, "WARN", m, NULL); }
void nv_log_error(NvStr *m) { log_at(4, "ERROR", m, NULL); }
void nv_log_fatal(NvStr *m) { log_at(5, "FATAL", m, NULL); exit(1); }
void nv_log_warnWith(NvStr *m, NvStr *c)  { log_at(3, "WARN", m, c); }
void nv_log_errorWith(NvStr *m, NvStr *c) { log_at(4, "ERROR", m, c); }
void nv_log_flush(void) { fflush(stderr); fflush(stdout); }
void nv_log_set_trace_enabled(bool on) { (void)on; }
void nv_log_set_level(NvStr *l) {
    static const char *names[] = { "trace", "debug", "info", "warn", "error", "fatal" };
    NvStr *low = nv_str_to_lower(l);
    for (int i = 0; i < 6; i++) if (strcmp(low->data, names[i]) == 0) g_log_level = i;
}

/* ── hashing (std.hash) ─────────────────────────────────────────────────── */

int64_t nv_hash_fnv1a(NvStr *s) { uint64_t h = 1469598103934665603ull; for (int64_t i = 0; i < s->len; i++) { h ^= (unsigned char)s->data[i]; h *= 1099511628211ull; } return (int64_t)h; }
int64_t nv_hash_djb2(NvStr *s) { uint64_t h = 5381; for (int64_t i = 0; i < s->len; i++) h = h * 33 + (unsigned char)s->data[i]; return (int64_t)h; }
int64_t nv_hash_combine(int64_t a, int64_t b) { uint64_t x = (uint64_t)a; x ^= (uint64_t)b + 0x9E3779B97F4A7C15ull + (x << 6) + (x >> 2); return (int64_t)x; }
int64_t nv_hash_crc32(NvStr *s) {
    uint32_t c = 0xFFFFFFFFu;
    for (int64_t i = 0; i < s->len; i++) { c ^= (unsigned char)s->data[i]; for (int k = 0; k < 8; k++) c = (c >> 1) ^ (0xEDB88320u & (0u - (c & 1))); }
    return (int64_t)(c ^ 0xFFFFFFFFu);
}
int64_t nv_hash_murmur3(NvStr *s, int64_t seed) {
    uint32_t h = (uint32_t)seed; const unsigned char *d = (const unsigned char *)s->data; int64_t n = s->len, i = 0;
    for (; i + 4 <= n; i += 4) {
        uint32_t k = (uint32_t)d[i] | (uint32_t)d[i + 1] << 8 | (uint32_t)d[i + 2] << 16 | (uint32_t)d[i + 3] << 24;
        k *= 0xcc9e2d51u; k = (k << 15) | (k >> 17); k *= 0x1b873593u;
        h ^= k; h = (h << 13) | (h >> 19); h = h * 5 + 0xe6546b64u;
    }
    uint32_t k = 0;
    switch (n & 3) { case 3: k ^= (uint32_t)d[i + 2] << 16; /* fallthrough */ case 2: k ^= (uint32_t)d[i + 1] << 8; /* fallthrough */
        case 1: k ^= d[i]; k *= 0xcc9e2d51u; k = (k << 15) | (k >> 17); k *= 0x1b873593u; h ^= k; }
    h ^= (uint32_t)n; h ^= h >> 16; h *= 0x85ebca6bu; h ^= h >> 13; h *= 0xc2b2ae35u; h ^= h >> 16;
    return (int64_t)h;
}
static NvStr *hex(const unsigned char *d, int n) {
    char b[130]; for (int i = 0; i < n; i++) snprintf(b + 2 * i, 3, "%02x", d[i]);
    return nv_str_new(b, 2 * n);
}
static uint32_t rol32(uint32_t x, int c) { return (x << c) | (x >> (32 - c)); }
static uint32_t ror32(uint32_t x, int c) { return (x >> c) | (x << (32 - c)); }
/* Pads a message as MD5 and SHA-256 require; big selects the byte order of the length. */
static unsigned char *md_pad(NvStr *s, bool big, size_t *total) {
    size_t n = (size_t)s->len; *total = ((n + 8) / 64 + 1) * 64;
    unsigned char *m = calloc(*total, 1); memcpy(m, s->data, n); m[n] = 0x80;
    uint64_t bits = (uint64_t)n * 8;
    for (int i = 0; i < 8; i++) m[*total - 8 + i] = (unsigned char)(big ? bits >> (56 - 8 * i) : bits >> (8 * i));
    return m;
}
NvStr *nv_hash_md5(NvStr *s) {
    static const int r[64] = { 7,12,17,22,7,12,17,22,7,12,17,22,7,12,17,22, 5,9,14,20,5,9,14,20,5,9,14,20,5,9,14,20,
                               4,11,16,23,4,11,16,23,4,11,16,23,4,11,16,23, 6,10,15,21,6,10,15,21,6,10,15,21,6,10,15,21 };
    uint32_t K[64]; for (int i = 0; i < 64; i++) K[i] = (uint32_t)floor(fabs(sin(i + 1.0)) * 4294967296.0);
    uint32_t h[4] = { 0x67452301u, 0xefcdab89u, 0x98badcfeu, 0x10325476u };
    size_t total; unsigned char *m = md_pad(s, false, &total);
    for (size_t off = 0; off < total; off += 64) {
        uint32_t w[16]; for (int i = 0; i < 16; i++) w[i] = (uint32_t)m[off + 4 * i] | (uint32_t)m[off + 4 * i + 1] << 8 | (uint32_t)m[off + 4 * i + 2] << 16 | (uint32_t)m[off + 4 * i + 3] << 24;
        uint32_t a = h[0], b = h[1], c = h[2], d = h[3];
        for (int i = 0; i < 64; i++) {
            uint32_t f; int g;
            if (i < 16) { f = (b & c) | (~b & d); g = i; } else if (i < 32) { f = (d & b) | (~d & c); g = (5 * i + 1) % 16; }
            else if (i < 48) { f = b ^ c ^ d; g = (3 * i + 5) % 16; } else { f = c ^ (b | ~d); g = (7 * i) % 16; }
            uint32_t t = d; d = c; c = b; b = b + rol32(a + f + K[i] + w[g], r[i]); a = t;
        }
        h[0] += a; h[1] += b; h[2] += c; h[3] += d;
    }
    free(m);
    unsigned char out[16]; for (int i = 0; i < 16; i++) out[i] = (unsigned char)(h[i / 4] >> (8 * (i % 4)));
    return hex(out, 16);
}
NvStr *nv_hash_sha256(NvStr *s) {
    static const uint32_t K[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2 };
    uint32_t h[8] = { 0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19 };
    size_t total; unsigned char *m = md_pad(s, true, &total);
    for (size_t off = 0; off < total; off += 64) {
        uint32_t w[64];
        for (int i = 0; i < 16; i++) w[i] = (uint32_t)m[off + 4 * i] << 24 | (uint32_t)m[off + 4 * i + 1] << 16 | (uint32_t)m[off + 4 * i + 2] << 8 | m[off + 4 * i + 3];
        for (int i = 16; i < 64; i++) {
            uint32_t s0 = ror32(w[i - 15], 7) ^ ror32(w[i - 15], 18) ^ (w[i - 15] >> 3), s1 = ror32(w[i - 2], 17) ^ ror32(w[i - 2], 19) ^ (w[i - 2] >> 10);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint32_t v[8]; memcpy(v, h, sizeof v);
        for (int i = 0; i < 64; i++) {
            uint32_t S1 = ror32(v[4], 6) ^ ror32(v[4], 11) ^ ror32(v[4], 25), ch = (v[4] & v[5]) ^ (~v[4] & v[6]);
            uint32_t t1 = v[7] + S1 + ch + K[i] + w[i];
            uint32_t S0 = ror32(v[0], 2) ^ ror32(v[0], 13) ^ ror32(v[0], 22), maj = (v[0] & v[1]) ^ (v[0] & v[2]) ^ (v[1] & v[2]);
            uint32_t t2 = S0 + maj;
            v[7] = v[6]; v[6] = v[5]; v[5] = v[4]; v[4] = v[3] + t1; v[3] = v[2]; v[2] = v[1]; v[1] = v[0]; v[0] = t1 + t2;
        }
        for (int i = 0; i < 8; i++) h[i] += v[i];
    }
    free(m);
    unsigned char out[32]; for (int i = 0; i < 32; i++) out[i] = (unsigned char)(h[i / 4] >> (24 - 8 * (i % 4)));
    return hex(out, 32);
}

/* ── JSON (std.json): a value is its JSON text ──────────────────────────── */

static const char *j_ws(const char *p) { while (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') p++; return p; }
static const char *j_string(const char *p) {            /* p at the opening quote; NULL if malformed */
    for (p++; *p && *p != '"'; p++) if (*p == '\\') { p++; if (!*p) return NULL; }
    return *p == '"' ? p + 1 : NULL;
}
static const char *j_value(const char *p) {             /* end of the value starting at p; NULL if malformed */
    p = j_ws(p);
    if (*p == '"') return j_string(p);
    if (*p == '{' || *p == '[') {
        char open = *p, close = open == '{' ? '}' : ']';
        p = j_ws(p + 1);
        if (*p == close) return p + 1;
        for (;;) {
            if (open == '{') { p = j_ws(p); if (*p != '"') return NULL; p = j_string(p); if (!p) return NULL; p = j_ws(p); if (*p != ':') return NULL; p++; }
            p = j_value(p); if (!p) return NULL;
            p = j_ws(p);
            if (*p == ',') { p++; continue; }
            return *p == close ? p + 1 : NULL;
        }
    }
    if (!strncmp(p, "true", 4)) return p + 4;
    if (!strncmp(p, "false", 5)) return p + 5;
    if (!strncmp(p, "null", 4)) return p + 4;
    const char *q = p;
    if (*q == '-') q++;
    if (*q < '0' || *q > '9') return NULL;
    while (*q >= '0' && *q <= '9') q++;
    if (*q == '.') { q++; if (*q < '0' || *q > '9') return NULL; while (*q >= '0' && *q <= '9') q++; }
    if (*q == 'e' || *q == 'E') { q++; if (*q == '+' || *q == '-') q++; if (*q < '0' || *q > '9') return NULL; while (*q >= '0' && *q <= '9') q++; }
    return q;
}
static NvStr *j_sub(const char *a, const char *b) { return nv_str_new(a, (int64_t)(b - a)); }

NvResult *nv_json_parse(NvStr *s) {
    const char *p = j_ws(s->data), *e = j_value(p);
    if (!e || *j_ws(e)) return nv_err(NV_W(S("invalid JSON")), &nv_desc_ref);
    return nv_ok(NV_W(j_sub(p, e)), &nv_desc_ref);
}
bool nv_json_is_null(NvStr *v) { return strncmp(j_ws(v->data), "null", 4) == 0; }
NvStr *nv_json_get_field(NvStr *obj, NvStr *key) {
    const char *p = j_ws(obj->data);
    if (*p != '{') return NULL;
    p = j_ws(p + 1);
    while (*p == '"') {
        const char *ke = j_string(p); if (!ke) return NULL;
        bool hit = (ke - p - 2) == key->len && memcmp(p + 1, key->data, (size_t)key->len) == 0;
        p = j_ws(ke); if (*p != ':') return NULL;
        const char *vs = j_ws(p + 1), *ve = j_value(vs); if (!ve) return NULL;
        if (hit) return j_sub(vs, ve);
        p = j_ws(ve); if (*p != ',') return NULL;
        p = j_ws(p + 1);
    }
    return NULL;
}
static const char *j_index(NvStr *arr, int64_t idx, const char **end, int64_t *count) {
    const char *p = j_ws(arr->data); int64_t i = 0;
    if (count) *count = 0;
    if (*p != '[') return NULL;
    p = j_ws(p + 1);
    while (*p && *p != ']') {
        const char *ve = j_value(p); if (!ve) return NULL;
        if (i == idx && !count) { *end = ve; return p; }
        i++; p = j_ws(ve);
        if (*p == ',') p = j_ws(p + 1);
    }
    if (count) *count = i;
    return NULL;
}
NvStr  *nv_json_get_index(NvStr *arr, int64_t idx) { const char *e, *s = j_index(arr, idx, &e, NULL); return s ? j_sub(s, e) : NULL; }
int64_t nv_json_array_len(NvStr *arr) { int64_t n; j_index(arr, -1, NULL, &n); return n; }
int64_t nv_json_int_value(NvStr *v) { return (int64_t)strtod(j_ws(v->data), NULL); }
double  nv_json_float_value(NvStr *v) { return strtod(j_ws(v->data), NULL); }
bool    nv_json_bool_value(NvStr *v) { return strncmp(j_ws(v->data), "true", 4) == 0; }
NvStr *nv_json_str_value(NvStr *v) {
    const char *p = j_ws(v->data);
    if (*p != '"') return v;
    char *out = malloc((size_t)v->len + 1); int64_t n = 0;
    for (p++; *p && *p != '"'; p++) {
        if (*p != '\\') { out[n++] = *p; continue; }
        p++;
        switch (*p) {
            case 'n': out[n++] = '\n'; break; case 't': out[n++] = '\t'; break; case 'r': out[n++] = '\r'; break;
            case 'b': out[n++] = '\b'; break; case 'f': out[n++] = '\f'; break;
            case 'u': {
                unsigned cp = 0; int k;
                for (k = 1; k <= 4 && p[k]; k++) { char c = p[k]; cp = cp * 16 + (unsigned)(c <= '9' ? c - '0' : (c | 32) - 'a' + 10); }
                p += k - 1;
                NvStr *enc = nv_char_to_str(cp); memcpy(out + n, enc->data, (size_t)enc->len); n += enc->len;
                break;
            }
            default: out[n++] = *p;
        }
    }
    NvStr *r = nv_str_new(out, n); free(out); return r;
}
NvStr *nv_json_make_string(NvStr *s) {
    char *out = malloc((size_t)s->len * 6 + 3); int64_t n = 0;
    out[n++] = '"';
    for (int64_t i = 0; i < s->len; i++) {
        unsigned char c = (unsigned char)s->data[i];
        if (c == '"' || c == '\\') { out[n++] = '\\'; out[n++] = (char)c; }
        else if (c == '\n') { out[n++] = '\\'; out[n++] = 'n'; }
        else if (c == '\t') { out[n++] = '\\'; out[n++] = 't'; }
        else if (c == '\r') { out[n++] = '\\'; out[n++] = 'r'; }
        else if (c < 0x20) n += snprintf(out + n, 7, "\\u%04x", c);
        else out[n++] = (char)c;
    }
    out[n++] = '"';
    NvStr *r = nv_str_new(out, n); free(out); return r;
}
NvStr *nv_json_make_int(int64_t n) { return nv_int_to_str(n); }
NvStr *nv_json_make_float(double f) { return nv_float_to_str(f); }
NvStr *nv_json_make_bool(bool b) { return S(b ? "true" : "false"); }
NvStr *nv_json_make_null(void) { return S("null"); }
/* Compact form: whitespace outside strings removed. */
NvStr *nv_json_stringify(NvStr *v) {
    char *out = malloc((size_t)v->len + 1); int64_t n = 0;
    for (const char *p = v->data; *p; ) {
        if (*p == '"') { const char *e = j_string(p); if (!e) e = p + strlen(p); memcpy(out + n, p, (size_t)(e - p)); n += e - p; p = e; }
        else if (*p == ' ' || *p == '\t' || *p == '\n' || *p == '\r') p++;
        else out[n++] = *p++;
    }
    NvStr *r = nv_str_new(out, n); free(out); return r;
}

/* ── @config: typed reads from the environment; NULL when unset or malformed ── */

static NvStr *env_value(NvStr *name) { char *v = nv_plat_getenv(name->data); return v ? take_c(v) : NULL; }
NvStr *nv_config_str(NvStr *name) { return env_value(name); }
NvBox *nv_config_int(NvStr *name) { NvStr *v = env_value(name); return v ? nv_str_to_int(v) : NULL; }
NvBox *nv_config_float(NvStr *name) { NvStr *v = env_value(name); return v ? nv_str_to_float(v) : NULL; }
NvBox *nv_config_bool(NvStr *name) {
    NvStr *v = env_value(name);
    if (!v) return NULL;
    NvStr *l = nv_str_to_lower(v);
    static const char *yes[] = { "true", "1", "yes", "on" }, *no[] = { "false", "0", "no", "off" };
    for (int i = 0; i < 4; i++) {
        if (!strcmp(l->data, yes[i])) return nv_box(1, &nv_desc_bool);
        if (!strcmp(l->data, no[i])) return nv_box(0, &nv_desc_bool);
    }
    return NULL;
}

/* ── JSON: kinds, object keys and builders ──────────────────────────────── */

/* 0 null, 1 bool, 2 number, 3 string, 4 array, 5 object, -1 not JSON. */
int64_t nv_json_kind(NvStr *v) {
    const char *p = j_ws(v->data);
    switch (*p) {
        case 'n': return 0; case 't': case 'f': return 1; case '"': return 3; case '[': return 4; case '{': return 5;
        default: return (*p == '-' || (*p >= '0' && *p <= '9')) ? 2 : -1;
    }
}
NvArray *nv_json_keys(NvStr *obj) {
    NvArray *out = nv_array_new(0, &nv_desc_ref);
    const char *p = j_ws(obj->data);
    if (*p != '{') return out;
    p = j_ws(p + 1);
    while (*p == '"') {
        const char *ke = j_string(p); if (!ke) break;
        nv_array_push(out, NV_W(nv_json_str_value(j_sub(p, ke))));
        p = j_ws(ke); if (*p != ':') break;
        const char *ve = j_value(p + 1); if (!ve) break;
        p = j_ws(ve); if (*p != ',') break;
        p = j_ws(p + 1);
    }
    return out;
}
NvStr *nv_json_make_array(NvArray *items) {
    NvStr *out = S("[");
    for (int64_t i = 0; i < items->len; i++) { if (i) out = nv_str_concat(out, S(",")); out = nv_str_concat(out, NV_P(items->data[i])); }
    return nv_str_concat(out, S("]"));
}
NvStr *nv_json_make_object(NvArray *keys, NvArray *values) {
    NvStr *out = S("{");
    for (int64_t i = 0; i < keys->len && i < values->len; i++) {
        if (i) out = nv_str_concat(out, S(","));
        out = nv_str_concat(nv_str_concat(nv_str_concat(out, nv_json_make_string(NV_P(keys->data[i]))), S(":")), NV_P(values->data[i]));
    }
    return nv_str_concat(out, S("}"));
}

void nv_log_fatalWith(NvStr *m, NvStr *c) { log_at(5, "FATAL", m, c); exit(1); }

/* ── locks and wait groups (std.concurrent); handles are pointers held in an int ── */

typedef struct { NvMutex *mu; NvCond *cv; int64_t count; } WaitGroup;
int64_t nv_mutex_new(void) { return (int64_t)(intptr_t)nv_plat_mutex_new(); }
void    nv_mutex_lock(int64_t m) { nv_plat_mutex_lock((NvMutex *)(intptr_t)m); }
void    nv_mutex_unlock(int64_t m) { nv_plat_mutex_unlock((NvMutex *)(intptr_t)m); }
int64_t nv_wait_group_new(int64_t n) { WaitGroup *w = malloc(sizeof *w); w->mu = nv_plat_mutex_new(); w->cv = nv_plat_cond_new(); w->count = n; return (int64_t)(intptr_t)w; }
void nv_wait_group_add(int64_t h, int64_t n) {
    WaitGroup *w = (WaitGroup *)(intptr_t)h;
    nv_plat_mutex_lock(w->mu); w->count += n; if (w->count <= 0) nv_plat_cond_broadcast(w->cv); nv_plat_mutex_unlock(w->mu);
}
void nv_wait_group_done(int64_t h) { nv_wait_group_add(h, -1); }
void nv_wait_group_wait(int64_t h) {
    WaitGroup *w = (WaitGroup *)(intptr_t)h;
    nv_plat_mutex_lock(w->mu); while (w->count > 0) nv_plat_cond_wait(w->cv, w->mu); nv_plat_mutex_unlock(w->mu);
}
