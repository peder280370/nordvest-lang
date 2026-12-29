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
/* About n bytes from where the file is, as text: a few more where n would end inside a character of UTF-8, so that
   pieces read one after the other are each whole text. NULL at the end of the file, or if it is closed. */
NvStr *nv_file_read_text(NvStr *h, int64_t n) {
    FILE *f = nv_handle_get(h);
    if (!f || n < 1) return NULL;
    char *buf = malloc((size_t)n + 4);
    size_t len = fread(buf, 1, (size_t)n, f);
    if (len == 0) { free(buf); return NULL; }
    /* The last character is whole when the bytes that continue it are as many as its first byte says. */
    for (int more = 0; more < 3; more++) {
        size_t lead = len;
        while (lead > 0 && len - lead < 3 && ((unsigned char)buf[lead - 1] & 0xC0) == 0x80) lead--;
        if (lead == 0) break;
        unsigned char c = (unsigned char)buf[lead - 1];
        size_t want = c >= 0xF0 ? 4 : c >= 0xE0 ? 3 : c >= 0xC0 ? 2 : 1;
        if (len - (lead - 1) >= want) break;
        int next = fgetc(f);
        if (next == EOF) break;
        buf[len++] = (char)next;
    }
    NvStr *s = nv_str_new(buf, (int64_t)len); free(buf); return s;
}
/* Up to n bytes from where the file is; NULL at its end, or if it is closed. */
NvBytes *nv_file_read_bytes(NvStr *h, int64_t n) {
    FILE *f = nv_handle_get(h);
    if (!f || n < 1) return NULL;
    NvBytes *b = NULL;
    unsigned char buf[4096];
    while (n > 0) {
        size_t got = fread(buf, 1, n < (int64_t)sizeof buf ? (size_t)n : sizeof buf, f);
        if (got == 0) break;
        if (!b) b = nv_bytes_new();
        nv_bytes_add(b, buf, (int64_t)got);
        n -= (int64_t)got;
    }
    return b;
}
/* Moves to a place counted in bytes from the start of the file. In steps, since `fseek` takes a long, which on some systems ends at two gigabytes. */
bool nv_file_seek(NvStr *h, int64_t to) {
    FILE *f = nv_handle_get(h);
    if (!f || to < 0 || fseek(f, 0, SEEK_SET) != 0) return false;
    while (to > 0) {
        long step = to > (1 << 30) ? (1 << 30) : (long)to;
        if (fseek(f, step, SEEK_CUR) != 0) return false;
        to -= step;
    }
    return true;
}
/* Writes the bytes. False if the file is closed or the write falls short. */
bool nv_file_write_bytes(NvStr *h, NvBytes *b) {
    FILE *f = nv_handle_get(h);
    if (!f) return false;
    return b->len == 0 || fwrite(b->data, 1, (size_t)b->len, f) == (size_t)b->len;
}
void nv_file_write(NvStr *h, NvStr *s)   { FILE *f = nv_handle_get(h); if (f) fwrite(s->data, 1, (size_t)s->len, f); }
void nv_file_writeln(NvStr *h, NvStr *s) { FILE *f = nv_handle_get(h); if (f) { fwrite(s->data, 1, (size_t)s->len, f); fputc('\n', f); } }

/* ── TCP (std.net): a handle is a string object carrying the other side's address ──
 * What a handle stands for is a NetSock, a block of the collected heap that holds no
 * reference: closing takes it out of the table and a task still reading it finds fd -1.
 * A call that fails leaves why in t_net_code, which nv_net_error reads on the same task. */

enum { NET_BUF = NV_NET_BUF };
typedef NvNetSock NetSock;
static _Thread_local int64_t t_net_code;                /* 0, or one of NV_NET_… */
static _Thread_local char t_net_text[200];

static void *net_no(int64_t code, const char *text) {
    t_net_code = code;
    snprintf(t_net_text, sizeof t_net_text, "%s", text ? text : nv_plat_net_reason());
    return NULL;
}
static NetSock *net_of(NvStr *h) {
    NetSock *s = nv_handle_get(h);
    t_net_code = 0;
    if (!s || s->fd < 0) return net_no(NV_NET_CLOSED, "closed on this side");
    return s;
}
static NvStr *net_handle(int64_t fd, bool remote) {
    NetSock *s = nv_alloc_atomic((int64_t)sizeof *s);
    s->fd = fd; s->timeout_ms = -1; s->ending = -1;
    NvStr *h = take_c(nv_plat_net_address(fd, remote));
    nv_handle_put(h, s);
    return h;
}
/* Why the last call on this task failed: 0 if it did not, else 1 timed out, 2 refused, 3 unknown host,
   4 address in use, 5 closed, 6 anything else, 7 a certificate that was not accepted. */
/* The end of a connection, once: whoever takes the socket out of `ending` closes it. */
static void net_end(NetSock *s) {
    int64_t fd = atomic_exchange(&s->ending, -1);
    if (fd < 0) return;
    if (s->tls) { void *tls = s->tls; s->tls = NULL; s->ops->free(tls); }
    nv_plat_net_close(fd);
}
bool nv_net_hold(NvNetSock *s) {
    atomic_fetch_add(&s->users, 1);
    if (s->fd >= 0) return true;
    nv_net_release(s);
    net_no(NV_NET_CLOSED, "closed on this side");
    return false;
}
void nv_net_release(NvNetSock *s) {
    if (atomic_fetch_sub(&s->users, 1) == 1 && s->fd < 0) net_end(s);
}
NvNetSock *nv_net_sock(NvStr *h) { return net_of(h); }
void *nv_net_fail(int64_t code, const char *text) { return net_no(code, text); }
int64_t nv_net_error(void) { return -t_net_code; }
NvStr  *nv_net_error_text(void) { return S(t_net_text); }

NvStr *nv_net_connect(NvStr *host, int64_t port, int64_t timeout_ms) {
    t_net_code = 0;
    int64_t fd = nv_plat_net_connect(host->data, (int)port, timeout_ms);
    return fd < 0 ? net_no(fd, NULL) : net_handle(fd, true);
}
NvStr *nv_net_listen(NvStr *host, int64_t port, int64_t backlog) {
    t_net_code = 0;
    int64_t fd = nv_plat_net_listen(host->data, (int)port, (int)backlog);
    return fd < 0 ? net_no(fd, NULL) : net_handle(fd, false);
}
NvStr *nv_net_accept(NvStr *h, int64_t timeout_ms) {
    NetSock *l = net_of(h);
    if (!l || !nv_net_hold(l)) return NULL;
    int64_t fd = nv_plat_net_accept(l->fd, timeout_ms);
    bool closed = l->fd < 0;
    nv_net_release(l);
    if (fd < 0) return net_no(closed ? NV_NET_CLOSED : fd, NULL);
    return net_handle(fd, true);
}
int64_t nv_net_port(NvStr *h) {
    NetSock *s = net_of(h);
    if (!s || !nv_net_hold(s)) return -1;
    int64_t port = nv_plat_net_port(s->fd);
    nv_net_release(s);
    return port;
}
NvStr *nv_net_local(NvStr *h) {
    NetSock *s = net_of(h);
    if (!s || !nv_net_hold(s)) return S("");
    char *address = nv_plat_net_address(s->fd, false);
    nv_net_release(s);
    return take_c(address);
}
void    nv_net_set_timeout(NvStr *h, int64_t ms) { NetSock *s = net_of(h); if (s) s->timeout_ms = ms; }

/* Makes sure the buffer holds something. False at the end of what the other side sent (t_net_code 0), or on a failure. */
static bool net_fill(NetSock *s) {
    if (s->pos < s->len) return true;
    if (!nv_net_hold(s)) return false;
    bool tls = s->tls != NULL;
    int64_t got = tls ? s->ops->read(s->tls, s->buf, NET_BUF) : nv_plat_net_read(s->fd, s->buf, NET_BUF, s->timeout_ms);
    bool closed = s->fd < 0;
    nv_net_release(s);
    if (got < 0) { if (closed) net_no(NV_NET_CLOSED, "closed on this side"); else if (!tls) net_no(got, NULL); return false; }
    s->pos = 0; s->len = got;
    return got > 0;
}
/* What has arrived, at most n bytes of it: waits only while there is nothing. NULL at the end, or on a failure. */
NvBytes *nv_net_read(NvStr *h, int64_t n) {
    NetSock *s = net_of(h);
    if (!s || n < 1 || !net_fill(s)) return NULL;
    int64_t take = s->len - s->pos < n ? s->len - s->pos : n;
    NvBytes *b = nv_bytes_from(s->buf + s->pos, take);
    s->pos += take;
    return b;
}
/* Exactly n bytes as text. NULL on a failure, which is NV_NET_CLOSED where the other side ended before n. */
NvStr *nv_net_read_text(NvStr *h, int64_t n) {
    NetSock *s = net_of(h);
    if (!s || n < 0) return NULL;
    char *out = malloc((size_t)n + 1);
    if (!out) return net_no(NV_NET_OTHER, "out of memory");
    for (int64_t done = 0; done < n; ) {
        if (!net_fill(s)) { free(out); return t_net_code ? NULL : net_no(NV_NET_CLOSED, "the other side closed before sending it all"); }
        int64_t take = s->len - s->pos < n - done ? s->len - s->pos : n - done;
        memcpy(out + done, s->buf + s->pos, (size_t)take);
        s->pos += take; done += take;
    }
    NvStr *r = nv_str_new(out, n); free(out); return r;
}
/* Everything up to the end as text; what was read is given even when the other side breaks off, since
   a sender that names no length ends its message by closing. NULL on a failure before the first byte. */
NvStr *nv_net_read_all_text(NvStr *h) {
    NetSock *s = net_of(h);
    if (!s) return NULL;
    size_t cap = 4096, len = 0; char *out = malloc(cap);
    while (net_fill(s)) {
        size_t take = (size_t)(s->len - s->pos);
        if (len + take > cap) { while (len + take > cap) cap *= 2; out = realloc(out, cap); }
        memcpy(out + len, s->buf + s->pos, take); len += take;
        s->pos = s->len;
    }
    if (t_net_code && len == 0) { free(out); return NULL; }
    t_net_code = 0;
    NvStr *r = nv_str_new(out, (int64_t)len); free(out); return r;
}
/* The next line without its \n or \r\n. NULL at the end, or on a failure: a line of more than limit bytes is one. */
NvStr *nv_net_read_line(NvStr *h, int64_t limit) {
    NetSock *s = net_of(h);
    if (!s) return NULL;
    size_t cap = 256, len = 0; char *line = malloc(cap); bool ended = false;
    while (!ended) {
        if (!net_fill(s)) {
            if (t_net_code || len == 0) { free(line); return NULL; }
            break;
        }
        unsigned char *from = s->buf + s->pos, *nl = memchr(from, '\n', (size_t)(s->len - s->pos));
        size_t take = nl ? (size_t)(nl - from) : (size_t)(s->len - s->pos);
        if ((int64_t)(len + take) > limit) { free(line); return net_no(NV_NET_OTHER, "a line longer than the limit"); }
        if (len + take + 1 > cap) { while (len + take + 1 > cap) cap *= 2; line = realloc(line, cap); }
        memcpy(line + len, from, take); len += take;
        s->pos += (int64_t)take + (nl ? 1 : 0);
        ended = nl != NULL;
    }
    if (len && line[len - 1] == '\r') len--;
    NvStr *r = nv_str_new(line, (int64_t)len); free(line); return r;
}
static bool net_send(NetSock *s, const void *bytes, int64_t n) {
    if (!nv_net_hold(s)) return false;
    bool tls = s->tls != NULL;
    int64_t r = tls ? s->ops->write(s->tls, bytes, n) : nv_plat_net_write(s->fd, bytes, n, s->timeout_ms);
    bool closed = s->fd < 0;
    nv_net_release(s);
    if (r < 0) { if (closed) net_no(NV_NET_CLOSED, "closed on this side"); else if (!tls) net_no(r, NULL); return false; }
    return true;
}
bool nv_net_write(NvStr *h, NvStr *text) { NetSock *s = net_of(h); return s && net_send(s, text->data, text->len); }
bool nv_net_write_bytes(NvStr *h, NvBytes *b) { NetSock *s = net_of(h); return s && net_send(s, b->data, b->len); }
void nv_net_finish(NvStr *h) {
    NetSock *s = net_of(h);
    if (!s || !nv_net_hold(s)) return;
    if (s->tls) s->ops->finish(s->tls);
    nv_plat_net_finish(s->fd);
    nv_net_release(s);
}
/* Closes at once for every call that comes after; a task that is inside one is woken, where the system
   wakes it, and the socket is closed when the last of them has left. */
void nv_net_close(NvStr *h) {
    NetSock *s = nv_handle_take(h);
    if (!s || s->fd < 0) return;
    atomic_fetch_add(&s->users, 1);
    /* An encrypted connection says goodbye, if no other task is in the middle of using it. */
    if (s->tls && atomic_load(&s->users) == 1) s->ops->finish(s->tls);
    int64_t fd = s->fd;
    atomic_store(&s->ending, fd);
    s->fd = -1;
    if (atomic_load(&s->users) > 1) nv_plat_net_finish(fd);
    nv_net_release(s);
}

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
/* A file as its bytes; NULL if it cannot be opened. */
NvBytes *nv_fs_read_bytes(NvStr *p) {
    FILE *f = fopen(p->data, "rb"); if (!f) return NULL;
    NvStr *s = slurp(f); fclose(f);
    return nv_bytes_from(s->data, s->len);
}
/* Writes the bytes. False if the file cannot be opened or written in full. */
bool nv_fs_write_bytes(NvStr *p, NvBytes *b) {
    FILE *f = fopen(p->data, "wb"); if (!f) return false;
    bool ok = b->len == 0 || fwrite(b->data, 1, (size_t)b->len, f) == (size_t)b->len;
    return fclose(f) == 0 && ok;
}
bool    nv_fs_exists(NvStr *p)  { return nv_plat_exists(p->data); }
bool    nv_fs_is_dir(NvStr *p)  { return nv_plat_is_dir(p->data); }
bool    nv_fs_is_file(NvStr *p) { return nv_plat_is_file(p->data); }
int64_t nv_fs_mkdir(NvStr *p)   { return nv_plat_mkdir(p->data); }
int64_t nv_fs_rm(NvStr *p)      { return nv_plat_remove(p->data); }
int64_t nv_fs_rename(NvStr *a, NvStr *b) { return nv_plat_rename(a->data, b->data); }
int64_t nv_fs_size(NvStr *p)    { return nv_plat_file_size(p->data); }
int64_t nv_fs_mode(NvStr *p)    { return nv_plat_file_mode(p->data); }
bool    nv_fs_chmod(NvStr *p, int64_t mode) { return nv_plat_chmod(p->data, mode) == 0; }
int64_t nv_fs_mtime(NvStr *p)   { return nv_plat_file_mtime(p->data); }
bool    nv_fs_set_mtime(NvStr *p, int64_t seconds) { return nv_plat_set_mtime(p->data, seconds) == 0; }
bool    nv_fs_symlink(NvStr *target, NvStr *link) { return nv_plat_symlink(target->data, link->data) == 0; }
NvStr  *nv_fs_readlink(NvStr *p) { char *c = nv_plat_readlink(p->data); return c ? take_c(c) : NULL; }
bool    nv_fs_is_link(NvStr *p) { return nv_plat_is_link(p->data); }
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
NvStr  *nv_process_exe_path(void) { char *p = nv_plat_exe_path(); return p ? take_c(p) : NULL; }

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
/* One generator for every task: a turn at it is a few instructions, taken under a flag, so that two
   tasks never leave its four words half changed. */
static atomic_flag g_rng_busy = ATOMIC_FLAG_INIT;
static uint64_t rng_next(void) {
    while (atomic_flag_test_and_set(&g_rng_busy)) { }
    if (!g_rng_ready) nv_rand_init();
    uint64_t r = rotl(g_rng[1] * 5, 7) * 9, t = g_rng[1] << 17;
    g_rng[2] ^= g_rng[0]; g_rng[3] ^= g_rng[1]; g_rng[1] ^= g_rng[2]; g_rng[0] ^= g_rng[3]; g_rng[2] ^= t; g_rng[3] = rotl(g_rng[3], 45);
    atomic_flag_clear(&g_rng_busy);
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

/* ── signals (std.signal) ───────────────────────────────────────────────── */

bool nv_signal_set(int64_t sig, int64_t what) { return nv_plat_signal_set((int)sig, (int)what); }
int64_t nv_signal_count(int64_t sig) { return nv_plat_signal_count((int)sig); }
/* The next signal that has arrived more often than `seen` says of it, an array of an int for each signal
   (below 0: not asked for), which is counted up by one; -1 when the time is up (below 0: it never is). */
int64_t nv_signal_next(NvArray *seen, int64_t timeout_ms) {
    if (seen->len < NV_SIG_COUNT) nv_panic_c("signal: the counts are too few");
    return nv_plat_signal_wait((int64_t *)seen->data, timeout_ms);
}
bool nv_signal_send(int64_t pid, int64_t sig) { return nv_plat_signal_send(pid, (int)sig); }

/* ── hashing (std.hash) ─────────────────────────────────────────────────── */

int64_t nv_hash_fnv1a(NvStr *s) { uint64_t h = 1469598103934665603ull; for (int64_t i = 0; i < s->len; i++) { h ^= (unsigned char)s->data[i]; h *= 1099511628211ull; } return (int64_t)h; }
int64_t nv_hash_djb2(NvStr *s) { uint64_t h = 5381; for (int64_t i = 0; i < s->len; i++) h = h * 33 + (unsigned char)s->data[i]; return (int64_t)h; }
int64_t nv_hash_combine(int64_t a, int64_t b) { uint64_t x = (uint64_t)a; x ^= (uint64_t)b + 0x9E3779B97F4A7C15ull + (x << 6) + (x >> 2); return (int64_t)x; }
/* CRC-32 of each byte, for the polynomial of zip, gzip and PNG. */
static const uint32_t CRC32[256] = {
    0x00000000u, 0x77073096u, 0xEE0E612Cu, 0x990951BAu, 0x076DC419u, 0x706AF48Fu, 0xE963A535u, 0x9E6495A3u,
    0x0EDB8832u, 0x79DCB8A4u, 0xE0D5E91Eu, 0x97D2D988u, 0x09B64C2Bu, 0x7EB17CBDu, 0xE7B82D07u, 0x90BF1D91u,
    0x1DB71064u, 0x6AB020F2u, 0xF3B97148u, 0x84BE41DEu, 0x1ADAD47Du, 0x6DDDE4EBu, 0xF4D4B551u, 0x83D385C7u,
    0x136C9856u, 0x646BA8C0u, 0xFD62F97Au, 0x8A65C9ECu, 0x14015C4Fu, 0x63066CD9u, 0xFA0F3D63u, 0x8D080DF5u,
    0x3B6E20C8u, 0x4C69105Eu, 0xD56041E4u, 0xA2677172u, 0x3C03E4D1u, 0x4B04D447u, 0xD20D85FDu, 0xA50AB56Bu,
    0x35B5A8FAu, 0x42B2986Cu, 0xDBBBC9D6u, 0xACBCF940u, 0x32D86CE3u, 0x45DF5C75u, 0xDCD60DCFu, 0xABD13D59u,
    0x26D930ACu, 0x51DE003Au, 0xC8D75180u, 0xBFD06116u, 0x21B4F4B5u, 0x56B3C423u, 0xCFBA9599u, 0xB8BDA50Fu,
    0x2802B89Eu, 0x5F058808u, 0xC60CD9B2u, 0xB10BE924u, 0x2F6F7C87u, 0x58684C11u, 0xC1611DABu, 0xB6662D3Du,
    0x76DC4190u, 0x01DB7106u, 0x98D220BCu, 0xEFD5102Au, 0x71B18589u, 0x06B6B51Fu, 0x9FBFE4A5u, 0xE8B8D433u,
    0x7807C9A2u, 0x0F00F934u, 0x9609A88Eu, 0xE10E9818u, 0x7F6A0DBBu, 0x086D3D2Du, 0x91646C97u, 0xE6635C01u,
    0x6B6B51F4u, 0x1C6C6162u, 0x856530D8u, 0xF262004Eu, 0x6C0695EDu, 0x1B01A57Bu, 0x8208F4C1u, 0xF50FC457u,
    0x65B0D9C6u, 0x12B7E950u, 0x8BBEB8EAu, 0xFCB9887Cu, 0x62DD1DDFu, 0x15DA2D49u, 0x8CD37CF3u, 0xFBD44C65u,
    0x4DB26158u, 0x3AB551CEu, 0xA3BC0074u, 0xD4BB30E2u, 0x4ADFA541u, 0x3DD895D7u, 0xA4D1C46Du, 0xD3D6F4FBu,
    0x4369E96Au, 0x346ED9FCu, 0xAD678846u, 0xDA60B8D0u, 0x44042D73u, 0x33031DE5u, 0xAA0A4C5Fu, 0xDD0D7CC9u,
    0x5005713Cu, 0x270241AAu, 0xBE0B1010u, 0xC90C2086u, 0x5768B525u, 0x206F85B3u, 0xB966D409u, 0xCE61E49Fu,
    0x5EDEF90Eu, 0x29D9C998u, 0xB0D09822u, 0xC7D7A8B4u, 0x59B33D17u, 0x2EB40D81u, 0xB7BD5C3Bu, 0xC0BA6CADu,
    0xEDB88320u, 0x9ABFB3B6u, 0x03B6E20Cu, 0x74B1D29Au, 0xEAD54739u, 0x9DD277AFu, 0x04DB2615u, 0x73DC1683u,
    0xE3630B12u, 0x94643B84u, 0x0D6D6A3Eu, 0x7A6A5AA8u, 0xE40ECF0Bu, 0x9309FF9Du, 0x0A00AE27u, 0x7D079EB1u,
    0xF00F9344u, 0x8708A3D2u, 0x1E01F268u, 0x6906C2FEu, 0xF762575Du, 0x806567CBu, 0x196C3671u, 0x6E6B06E7u,
    0xFED41B76u, 0x89D32BE0u, 0x10DA7A5Au, 0x67DD4ACCu, 0xF9B9DF6Fu, 0x8EBEEFF9u, 0x17B7BE43u, 0x60B08ED5u,
    0xD6D6A3E8u, 0xA1D1937Eu, 0x38D8C2C4u, 0x4FDFF252u, 0xD1BB67F1u, 0xA6BC5767u, 0x3FB506DDu, 0x48B2364Bu,
    0xD80D2BDAu, 0xAF0A1B4Cu, 0x36034AF6u, 0x41047A60u, 0xDF60EFC3u, 0xA867DF55u, 0x316E8EEFu, 0x4669BE79u,
    0xCB61B38Cu, 0xBC66831Au, 0x256FD2A0u, 0x5268E236u, 0xCC0C7795u, 0xBB0B4703u, 0x220216B9u, 0x5505262Fu,
    0xC5BA3BBEu, 0xB2BD0B28u, 0x2BB45A92u, 0x5CB36A04u, 0xC2D7FFA7u, 0xB5D0CF31u, 0x2CD99E8Bu, 0x5BDEAE1Du,
    0x9B64C2B0u, 0xEC63F226u, 0x756AA39Cu, 0x026D930Au, 0x9C0906A9u, 0xEB0E363Fu, 0x72076785u, 0x05005713u,
    0x95BF4A82u, 0xE2B87A14u, 0x7BB12BAEu, 0x0CB61B38u, 0x92D28E9Bu, 0xE5D5BE0Du, 0x7CDCEFB7u, 0x0BDBDF21u,
    0x86D3D2D4u, 0xF1D4E242u, 0x68DDB3F8u, 0x1FDA836Eu, 0x81BE16CDu, 0xF6B9265Bu, 0x6FB077E1u, 0x18B74777u,
    0x88085AE6u, 0xFF0F6A70u, 0x66063BCAu, 0x11010B5Cu, 0x8F659EFFu, 0xF862AE69u, 0x616BFFD3u, 0x166CCF45u,
    0xA00AE278u, 0xD70DD2EEu, 0x4E048354u, 0x3903B3C2u, 0xA7672661u, 0xD06016F7u, 0x4969474Du, 0x3E6E77DBu,
    0xAED16A4Au, 0xD9D65ADCu, 0x40DF0B66u, 0x37D83BF0u, 0xA9BCAE53u, 0xDEBB9EC5u, 0x47B2CF7Fu, 0x30B5FFE9u,
    0xBDBDF21Cu, 0xCABAC28Au, 0x53B39330u, 0x24B4A3A6u, 0xBAD03605u, 0xCDD70693u, 0x54DE5729u, 0x23D967BFu,
    0xB3667A2Eu, 0xC4614AB8u, 0x5D681B02u, 0x2A6F2B94u, 0xB40BBE37u, 0xC30C8EA1u, 0x5A05DF1Bu, 0x2D02EF8Du,
};
static int64_t crc32_of(const unsigned char *d, int64_t n) {
    uint32_t c = 0xFFFFFFFFu;
    for (int64_t i = 0; i < n; i++) c = CRC32[(c ^ d[i]) & 255] ^ c >> 8;
    return (int64_t)(c ^ 0xFFFFFFFFu);
}
int64_t nv_hash_crc32(NvStr *s) { return crc32_of((const unsigned char *)s->data, s->len); }
int64_t nv_hash_crc32_bytes(NvBytes *b) { return crc32_of(b->data, b->len); }
/* The checksum of what `sum` is the checksum of with these bytes after it: 0 is that of nothing. */
int64_t nv_hash_crc32_more(int64_t sum, NvBytes *b) {
    uint32_t c = (uint32_t)sum ^ 0xFFFFFFFFu;
    for (int64_t i = 0; i < b->len; i++) c = CRC32[(c ^ b->data[i]) & 255] ^ c >> 8;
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
/* SHA-256 of n bytes. */
static void sha256(const unsigned char *d, size_t n, unsigned char out[32]) {
    static const uint32_t K[64] = {
        0x428a2f98,0x71374491,0xb5c0fbcf,0xe9b5dba5,0x3956c25b,0x59f111f1,0x923f82a4,0xab1c5ed5,0xd807aa98,0x12835b01,0x243185be,0x550c7dc3,0x72be5d74,0x80deb1fe,0x9bdc06a7,0xc19bf174,
        0xe49b69c1,0xefbe4786,0x0fc19dc6,0x240ca1cc,0x2de92c6f,0x4a7484aa,0x5cb0a9dc,0x76f988da,0x983e5152,0xa831c66d,0xb00327c8,0xbf597fc7,0xc6e00bf3,0xd5a79147,0x06ca6351,0x14292967,
        0x27b70a85,0x2e1b2138,0x4d2c6dfc,0x53380d13,0x650a7354,0x766a0abb,0x81c2c92e,0x92722c85,0xa2bfe8a1,0xa81a664b,0xc24b8b70,0xc76c51a3,0xd192e819,0xd6990624,0xf40e3585,0x106aa070,
        0x19a4c116,0x1e376c08,0x2748774c,0x34b0bcb5,0x391c0cb3,0x4ed8aa4a,0x5b9cca4f,0x682e6ff3,0x748f82ee,0x78a5636f,0x84c87814,0x8cc70208,0x90befffa,0xa4506ceb,0xbef9a3f7,0xc67178f2 };
    uint32_t h[8] = { 0x6a09e667,0xbb67ae85,0x3c6ef372,0xa54ff53a,0x510e527f,0x9b05688c,0x1f83d9ab,0x5be0cd19 };
    size_t total = ((n + 8) / 64 + 1) * 64;
    unsigned char *m = calloc(total, 1); if (n) memcpy(m, d, n); m[n] = 0x80;
    for (int i = 0; i < 8; i++) m[total - 8 + i] = (unsigned char)((uint64_t)n * 8 >> (56 - 8 * i));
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
    for (int i = 0; i < 32; i++) out[i] = (unsigned char)(h[i / 4] >> (24 - 8 * (i % 4)));
}
NvStr *nv_hash_sha256(NvStr *s) {
    unsigned char out[32]; sha256((const unsigned char *)s->data, (size_t)s->len, out);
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

/* ── SHA-512 and Ed25519 (std.hash, std.crypto) ─────────────────────────────
 * Verification only: a program checks a signature (of a licence, of a file it was sent); signing is
 * done by whoever holds the private key, with `nv pkg dist --sign` or any other Ed25519. The curve
 * arithmetic is TweetNaCl's (public domain: Bernstein, van Gastel, Janssen, Lange, Schwabe, Smetsers),
 * which is small and has no table to get wrong. */

static uint64_t ror64(uint64_t x, int n) { return x >> n | x << (64 - n); }

static void sha512(const unsigned char *m, size_t n, unsigned char out[64]) {
    static const uint64_t K[80] = {
        0x428a2f98d728ae22ull,0x7137449123ef65cdull,0xb5c0fbcfec4d3b2full,0xe9b5dba58189dbbcull,0x3956c25bf348b538ull,0x59f111f1b605d019ull,0x923f82a4af194f9bull,0xab1c5ed5da6d8118ull,
        0xd807aa98a3030242ull,0x12835b0145706fbeull,0x243185be4ee4b28cull,0x550c7dc3d5ffb4e2ull,0x72be5d74f27b896full,0x80deb1fe3b1696b1ull,0x9bdc06a725c71235ull,0xc19bf174cf692694ull,
        0xe49b69c19ef14ad2ull,0xefbe4786384f25e3ull,0x0fc19dc68b8cd5b5ull,0x240ca1cc77ac9c65ull,0x2de92c6f592b0275ull,0x4a7484aa6ea6e483ull,0x5cb0a9dcbd41fbd4ull,0x76f988da831153b5ull,
        0x983e5152ee66dfabull,0xa831c66d2db43210ull,0xb00327c898fb213full,0xbf597fc7beef0ee4ull,0xc6e00bf33da88fc2ull,0xd5a79147930aa725ull,0x06ca6351e003826full,0x142929670a0e6e70ull,
        0x27b70a8546d22ffcull,0x2e1b21385c26c926ull,0x4d2c6dfc5ac42aedull,0x53380d139d95b3dfull,0x650a73548baf63deull,0x766a0abb3c77b2a8ull,0x81c2c92e47edaee6ull,0x92722c851482353bull,
        0xa2bfe8a14cf10364ull,0xa81a664bbc423001ull,0xc24b8b70d0f89791ull,0xc76c51a30654be30ull,0xd192e819d6ef5218ull,0xd69906245565a910ull,0xf40e35855771202aull,0x106aa07032bbd1b8ull,
        0x19a4c116b8d2d0c8ull,0x1e376c085141ab53ull,0x2748774cdf8eeb99ull,0x34b0bcb5e19b48a8ull,0x391c0cb3c5c95a63ull,0x4ed8aa4ae3418acbull,0x5b9cca4f7763e373ull,0x682e6ff3d6b2b8a3ull,
        0x748f82ee5defb2fcull,0x78a5636f43172f60ull,0x84c87814a1f0ab72ull,0x8cc702081a6439ecull,0x90befffa23631e28ull,0xa4506cebde82bde9ull,0xbef9a3f7b2c67915ull,0xc67178f2e372532bull,
        0xca273eceea26619cull,0xd186b8c721c0c207ull,0xeada7dd6cde0eb1eull,0xf57d4f7fee6ed178ull,0x06f067aa72176fbaull,0x0a637dc5a2c898a6ull,0x113f9804bef90daeull,0x1b710b35131c471bull,
        0x28db77f523047d84ull,0x32caab7b40c72493ull,0x3c9ebe0a15c9bebcull,0x431d67c49c100d4cull,0x4cc5d4becb3e42b6ull,0x597f299cfc657e2aull,0x5fcb6fab3ad6faecull,0x6c44198c4a475817ull };
    uint64_t h[8] = { 0x6a09e667f3bcc908ull,0xbb67ae8584caa73bull,0x3c6ef372fe94f82bull,0xa54ff53a5f1d36f1ull,0x510e527fade682d1ull,0x9b05688c2b3e6c1full,0x1f83d9abfb41bd6bull,0x5be0cd19137e2179ull };
    size_t total = (n + 17 + 127) / 128 * 128;
    unsigned char *p = calloc(total, 1);
    memcpy(p, m, n); p[n] = 0x80;
    uint64_t bits = (uint64_t)n * 8;
    for (int i = 0; i < 8; i++) p[total - 1 - i] = (unsigned char)(bits >> (8 * i));
    for (size_t off = 0; off < total; off += 128) {
        uint64_t w[80];
        for (int i = 0; i < 16; i++) { w[i] = 0; for (int j = 0; j < 8; j++) w[i] = w[i] << 8 | p[off + 8 * i + j]; }
        for (int i = 16; i < 80; i++) {
            uint64_t s0 = ror64(w[i - 15], 1) ^ ror64(w[i - 15], 8) ^ (w[i - 15] >> 7), s1 = ror64(w[i - 2], 19) ^ ror64(w[i - 2], 61) ^ (w[i - 2] >> 6);
            w[i] = w[i - 16] + s0 + w[i - 7] + s1;
        }
        uint64_t v[8]; memcpy(v, h, sizeof v);
        for (int i = 0; i < 80; i++) {
            uint64_t S1 = ror64(v[4], 14) ^ ror64(v[4], 18) ^ ror64(v[4], 41), ch = (v[4] & v[5]) ^ (~v[4] & v[6]);
            uint64_t t1 = v[7] + S1 + ch + K[i] + w[i];
            uint64_t S0 = ror64(v[0], 28) ^ ror64(v[0], 34) ^ ror64(v[0], 39), maj = (v[0] & v[1]) ^ (v[0] & v[2]) ^ (v[1] & v[2]);
            v[7] = v[6]; v[6] = v[5]; v[5] = v[4]; v[4] = v[3] + t1; v[3] = v[2]; v[2] = v[1]; v[1] = v[0]; v[0] = t1 + S0 + maj;
        }
        for (int i = 0; i < 8; i++) h[i] += v[i];
    }
    free(p);
    for (int i = 0; i < 8; i++) for (int j = 0; j < 8; j++) out[8 * i + j] = (unsigned char)(h[i] >> (56 - 8 * j));
}

NvStr *nv_hash_sha512(NvStr *s) {
    unsigned char out[64];
    sha512((const unsigned char *)s->data, (size_t)s->len, out);
    return hex(out, 64);
}

typedef int64_t gf[16];
static const gf gf0 = {0}, gf1 = {1},
    ed_D  = {0x78a3, 0x1359, 0x4dca, 0x75eb, 0xd8ab, 0x4141, 0x0a4d, 0x0070, 0xe898, 0x7779, 0x4079, 0x8cc7, 0xfe73, 0x2b6f, 0x6cee, 0x5203},
    ed_D2 = {0xf159, 0x26b2, 0x9b94, 0xebd6, 0xb156, 0x8283, 0x149a, 0x00e0, 0xd130, 0xeef3, 0x80f2, 0x198e, 0xfce7, 0x56df, 0xd9dc, 0x2406},
    ed_X  = {0xd51a, 0x8f25, 0x2d60, 0xc956, 0xa7b2, 0x9525, 0xc760, 0x692c, 0xdc5c, 0xfdd6, 0xe231, 0xc0a4, 0x53fe, 0xcd6e, 0x36d3, 0x2169},
    ed_Y  = {0x6658, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666, 0x6666},
    ed_I  = {0xa0b0, 0x4a0e, 0x1b27, 0xc4ee, 0xe478, 0xad2f, 0x1806, 0x2f43, 0xd7a7, 0x3dfb, 0x0099, 0x2b4d, 0xdf0b, 0x4fc1, 0x2480, 0x2b83};

static void gf_set(gf r, const gf a) { for (int i = 0; i < 16; i++) r[i] = a[i]; }
static void gf_car(gf o) {
    for (int i = 0; i < 16; i++) {
        o[i] += (1LL << 16);
        int64_t c = o[i] >> 16;
        o[(i + 1) * (i < 15)] += c - 1 + 37 * (c - 1) * (i == 15);
        o[i] -= c * 65536;
    }
}
static void gf_sel(gf p, gf q, int b) {
    int64_t c = ~(int64_t)(b - 1);
    for (int i = 0; i < 16; i++) { int64_t t = c & (p[i] ^ q[i]); p[i] ^= t; q[i] ^= t; }
}
static void gf_pack(unsigned char *o, const gf n) {
    gf m, t;
    gf_set(t, n);
    gf_car(t); gf_car(t); gf_car(t);
    for (int j = 0; j < 2; j++) {
        m[0] = t[0] - 0xffed;
        for (int i = 1; i < 15; i++) { m[i] = t[i] - 0xffff - ((m[i - 1] >> 16) & 1); m[i - 1] &= 0xffff; }
        m[15] = t[15] - 0x7fff - ((m[14] >> 16) & 1);
        int b = (int)((m[15] >> 16) & 1);
        m[14] &= 0xffff;
        gf_sel(t, m, 1 - b);
    }
    for (int i = 0; i < 16; i++) { o[2 * i] = (unsigned char)(t[i] & 0xff); o[2 * i + 1] = (unsigned char)(t[i] >> 8); }
}
static bool gf_neq(const gf a, const gf b) { unsigned char c[32], d[32]; gf_pack(c, a); gf_pack(d, b); return memcmp(c, d, 32) != 0; }
static unsigned char gf_par(const gf a) { unsigned char d[32]; gf_pack(d, a); return d[0] & 1; }
static void gf_unpack(gf o, const unsigned char *n) { for (int i = 0; i < 16; i++) o[i] = n[2 * i] + ((int64_t)n[2 * i + 1] << 8); o[15] &= 0x7fff; }
static void gf_add(gf o, const gf a, const gf b) { for (int i = 0; i < 16; i++) o[i] = a[i] + b[i]; }
static void gf_sub(gf o, const gf a, const gf b) { for (int i = 0; i < 16; i++) o[i] = a[i] - b[i]; }
static void gf_mul(gf o, const gf a, const gf b) {
    int64_t t[31];
    for (int i = 0; i < 31; i++) t[i] = 0;
    for (int i = 0; i < 16; i++) for (int j = 0; j < 16; j++) t[i + j] += a[i] * b[j];
    for (int i = 0; i < 15; i++) t[i] += 38 * t[i + 16];
    for (int i = 0; i < 16; i++) o[i] = t[i];
    gf_car(o); gf_car(o);
}
static void gf_inv(gf o, const gf in) {
    gf c; gf_set(c, in);
    for (int a = 253; a >= 0; a--) { gf_mul(c, c, c); if (a != 2 && a != 4) gf_mul(c, c, in); }
    gf_set(o, c);
}
static void gf_pow2523(gf o, const gf in) {
    gf c; gf_set(c, in);
    for (int a = 250; a >= 0; a--) { gf_mul(c, c, c); if (a != 1) gf_mul(c, c, in); }
    gf_set(o, c);
}
static void ed_add(gf p[4], gf q[4]) {
    gf a, b, c, d, t, e, f, g, h;
    gf_sub(a, p[1], p[0]); gf_sub(t, q[1], q[0]); gf_mul(a, a, t);
    gf_add(b, p[0], p[1]); gf_add(t, q[0], q[1]); gf_mul(b, b, t);
    gf_mul(c, p[3], q[3]); gf_mul(c, c, ed_D2);
    gf_mul(d, p[2], q[2]); gf_add(d, d, d);
    gf_sub(e, b, a); gf_sub(f, d, c); gf_add(g, d, c); gf_add(h, b, a);
    gf_mul(p[0], e, f); gf_mul(p[1], h, g); gf_mul(p[2], g, f); gf_mul(p[3], e, h);
}
static void ed_cswap(gf p[4], gf q[4], unsigned char b) { for (int i = 0; i < 4; i++) gf_sel(p[i], q[i], b); }
static void ed_pack(unsigned char *r, gf p[4]) {
    gf tx, ty, zi;
    gf_inv(zi, p[2]); gf_mul(tx, p[0], zi); gf_mul(ty, p[1], zi);
    gf_pack(r, ty);
    r[31] ^= (unsigned char)(gf_par(tx) << 7);
}
static void ed_scalarmult(gf p[4], gf q[4], const unsigned char *s) {
    gf_set(p[0], gf0); gf_set(p[1], gf1); gf_set(p[2], gf1); gf_set(p[3], gf0);
    for (int i = 255; i >= 0; --i) {
        unsigned char b = (s[i / 8] >> (i & 7)) & 1;
        ed_cswap(p, q, b); ed_add(q, p); ed_add(p, p); ed_cswap(p, q, b);
    }
}
static void ed_scalarbase(gf p[4], const unsigned char *s) {
    gf q[4];
    gf_set(q[0], ed_X); gf_set(q[1], ed_Y); gf_set(q[2], gf1); gf_mul(q[3], ed_X, ed_Y);
    ed_scalarmult(p, q, s);
}
static const int64_t ed_L[32] = { 0xed, 0xd3, 0xf5, 0x5c, 0x1a, 0x63, 0x12, 0x58, 0xd6, 0x9c, 0xf7, 0xa2, 0xde, 0xf9, 0xde, 0x14, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x10 };
static void ed_modL(unsigned char *r, int64_t x[64]) {
    int64_t carry;
    for (int i = 63; i >= 32; --i) {
        carry = 0;
        int j;
        for (j = i - 32; j < i - 12; ++j) {
            x[j] += carry - 16 * x[i] * ed_L[j - (i - 32)];
            carry = (x[j] + 128) >> 8;
            x[j] -= carry * 256;
        }
        x[j] += carry;
        x[i] = 0;
    }
    carry = 0;
    for (int j = 0; j < 32; j++) { x[j] += carry - (x[31] >> 4) * ed_L[j]; carry = x[j] >> 8; x[j] &= 255; }
    for (int j = 0; j < 32; j++) x[j] -= carry * ed_L[j];
    for (int i = 0; i < 32; i++) { x[i + 1] += x[i] >> 8; r[i] = (unsigned char)(x[i] & 255); }
}
static void ed_reduce(unsigned char *r) {
    int64_t x[64];
    for (int i = 0; i < 64; i++) x[i] = (int64_t)r[i];
    for (int i = 0; i < 64; i++) r[i] = 0;
    ed_modL(r, x);
}
static bool ed_unpackneg(gf r[4], const unsigned char p[32]) {
    gf t, chk, num, den, den2, den4, den6;
    gf_set(r[2], gf1);
    gf_unpack(r[1], p);
    gf_mul(num, r[1], r[1]); gf_mul(den, num, ed_D); gf_sub(num, num, r[2]); gf_add(den, r[2], den);
    gf_mul(den2, den, den); gf_mul(den4, den2, den2); gf_mul(den6, den4, den2);
    gf_mul(t, den6, num); gf_mul(t, t, den);
    gf_pow2523(t, t);
    gf_mul(t, t, num); gf_mul(t, t, den); gf_mul(t, t, den); gf_mul(r[0], t, den);
    gf_mul(chk, r[0], r[0]); gf_mul(chk, chk, den);
    if (gf_neq(chk, num)) gf_mul(r[0], r[0], ed_I);
    gf_mul(chk, r[0], r[0]); gf_mul(chk, chk, den);
    if (gf_neq(chk, num)) return false;
    if (gf_par(r[0]) == (p[31] >> 7)) gf_sub(r[0], gf0, r[0]);
    gf_mul(r[3], r[0], r[1]);
    return true;
}

/* True if sig (64 bytes) is the signature of m by the key pk (32 bytes), as RFC 8032 defines it. */
static bool ed25519_verify(const unsigned char *sig, const unsigned char *m, size_t n, const unsigned char *pk) {
    /* S must be below the order of the group: without this a signature has a second form that also passes. */
    for (int i = 31; i >= 0; i--) {
        if (sig[32 + i] < (unsigned char)ed_L[i]) break;
        if (sig[32 + i] > (unsigned char)ed_L[i] || i == 0) return false;
    }
    gf p[4], q[4];
    if (!ed_unpackneg(q, pk)) return false;
    unsigned char *buf = malloc(64 + n), h[64], t[32];
    memcpy(buf, sig, 32); memcpy(buf + 32, pk, 32); if (n) memcpy(buf + 64, m, n);
    sha512(buf, 64 + n, h);
    free(buf);
    ed_reduce(h);
    ed_scalarmult(p, q, h);
    ed_scalarbase(q, sig + 32);
    ed_add(p, q);
    ed_pack(t, p);
    return memcmp(sig, t, 32) == 0;
}

/* Base64 into out (at most cap bytes); the count, or -1 if s is not Base64 or is longer. */
static int64_t b64_bytes(NvStr *s, unsigned char *out, int64_t cap) {
    int64_t n = 0; uint32_t acc = 0; int bits = 0;
    for (int64_t i = 0; i < s->len; i++) {
        unsigned char c = (unsigned char)s->data[i];
        int v;
        if (c >= 'A' && c <= 'Z') v = c - 'A'; else if (c >= 'a' && c <= 'z') v = c - 'a' + 26; else if (c >= '0' && c <= '9') v = c - '0' + 52;
        else if (c == '+' || c == '-') v = 62; else if (c == '/' || c == '_') v = 63;
        else if (c == '=' || c == '\n' || c == '\r' || c == ' ') continue;
        else return -1;
        acc = acc << 6 | (uint32_t)v; bits += 6;
        if (bits >= 8) { bits -= 8; if (n >= cap) return -1; out[n++] = (unsigned char)(acc >> bits); }
    }
    return n;
}

/* ── keyed hashes, secrets and RSA signatures (std.crypto) ────────────────── */

/* Base64 with - and _ and no padding, as a cookie, an address and a token (RFC 7515) carry it. */
static NvStr *b64url(const unsigned char *d, int64_t n) {
    static const char T[] = "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789-_";
    char *out = malloc((size_t)(n / 3 + 1) * 4); int64_t k = 0;
    for (int64_t i = 0; i < n; i += 3) {
        uint32_t v = (uint32_t)d[i] << 16 | (i + 1 < n ? (uint32_t)d[i + 1] << 8 : 0) | (i + 2 < n ? d[i + 2] : 0);
        out[k++] = T[v >> 18]; out[k++] = T[v >> 12 & 63];
        if (i + 1 < n) out[k++] = T[v >> 6 & 63];
        if (i + 2 < n) out[k++] = T[v & 63];
    }
    NvStr *s = nv_str_new(out, k); free(out);
    return s;
}

/* HMAC-SHA256 (RFC 2104): the hash of the message under a key that both sides hold. */
static void hmac_raw(const unsigned char *key, size_t kn, const unsigned char *message, size_t n, unsigned char out[32]) {
    unsigned char k[64] = {0}, inner[32];
    if (kn > 64) sha256(key, kn, k); else if (kn) memcpy(k, key, kn);
    unsigned char *buf = malloc(64 + (n > 32 ? n : 32));
    for (int i = 0; i < 64; i++) buf[i] = k[i] ^ 0x36;
    if (n) memcpy(buf + 64, message, n);
    sha256(buf, 64 + n, inner);
    for (int i = 0; i < 64; i++) buf[i] = k[i] ^ 0x5c;
    memcpy(buf + 64, inner, 32);
    sha256(buf, 96, out);
    free(buf);
}
static void hmac_sha256(NvStr *key, NvStr *message, unsigned char out[32]) {
    hmac_raw((const unsigned char *)key->data, (size_t)key->len, (const unsigned char *)message->data, (size_t)message->len, out);
}
/* The same over bytes, giving the 32 bytes. */
NvBytes *nv_crypto_hmac_sha256_bytes(NvBytes *key, NvBytes *message) {
    unsigned char m[32]; hmac_raw(key->data, (size_t)key->len, message->data, (size_t)message->len, m);
    return nv_bytes_from(m, 32);
}
/* PBKDF2 with HMAC-SHA256 (RFC 8018): `length` bytes that follow from a password and a salt, and
   take `rounds` hashes for each 32 of them to find. */
NvBytes *nv_crypto_pbkdf2_sha256(NvBytes *password, NvBytes *salt, int64_t rounds, int64_t length) {
    if (rounds < 1 || rounds > 100000000) nv_panic_c("PBKDF2 takes between 1 and 100000000 rounds");
    if (length < 1 || length > 1 << 20) nv_panic_c("PBKDF2 gives between 1 and 1048576 bytes");
    NvBytes *out = nv_bytes_new();
    size_t sn = (size_t)salt->len;
    unsigned char *first = malloc(sn + 4);
    if (sn) memcpy(first, salt->data, sn);
    for (uint32_t block = 1; out->len < length; block++) {
        unsigned char u[32], t[32];
        first[sn] = (unsigned char)(block >> 24); first[sn + 1] = (unsigned char)(block >> 16);
        first[sn + 2] = (unsigned char)(block >> 8); first[sn + 3] = (unsigned char)block;
        hmac_raw(password->data, (size_t)password->len, first, sn + 4, u);
        memcpy(t, u, 32);
        for (int64_t r = 1; r < rounds; r++) {
            hmac_raw(password->data, (size_t)password->len, u, 32, u);
            for (int i = 0; i < 32; i++) t[i] ^= u[i];
        }
        int64_t left = length - out->len;
        nv_bytes_add(out, t, left < 32 ? left : 32);
    }
    free(first);
    return out;
}
/* SHA-256 of bytes, as its 32 bytes. */
NvBytes *nv_hash_sha256_bytes(NvBytes *b) {
    unsigned char out[32]; sha256(b->data, (size_t)b->len, out);
    return nv_bytes_from(out, 32);
}
NvStr *nv_crypto_hmac_sha256(NvStr *key, NvStr *message) { unsigned char m[32]; hmac_sha256(key, message, m); return hex(m, 32); }
NvStr *nv_crypto_hmac_sha256_url(NvStr *key, NvStr *message) { unsigned char m[32]; hmac_sha256(key, message, m); return b64url(m, 32); }

/* True if two strings are the same, in a time that depends on their lengths only: where they first
   differ is not told by how long the answer took. */
bool nv_crypto_same(NvStr *a, NvStr *b) {
    volatile unsigned char differ = (unsigned char)(a->len != b->len);
    int64_t n = a->len < b->len ? a->len : b->len;
    for (int64_t i = 0; i < n; i++) differ |= (unsigned char)(a->data[i] ^ b->data[i]);
    return differ == 0;
}

/* count bytes from the system's source, which a secret may be made of; the program stops where there is none. */
static unsigned char *random_bytes(int64_t count) {
    if (count < 0 || count > 1 << 20) nv_panic_c("a secret of between 0 and 1048576 bytes can be asked for");
    unsigned char *b = malloc((size_t)count + 1);
    if (!nv_plat_random(b, count)) { free(b); nv_panic_c("the system gave no random bytes for a secret"); }
    return b;
}
NvArray *nv_crypto_random_bytes(int64_t count) {
    unsigned char *b = random_bytes(count);
    NvArray *a = nv_array_new(count, &nv_desc_int);
    for (int64_t i = 0; i < count; i++) nv_array_push(a, b[i]);
    free(b);
    return a;
}
NvStr *nv_crypto_random_token(int64_t count) { unsigned char *b = random_bytes(count); NvStr *s = b64url(b, count); free(b); return s; }
NvStr *nv_crypto_random_hex(int64_t count) {
    unsigned char *b = random_bytes(count); char *h = malloc((size_t)count * 2 + 1);
    for (int64_t i = 0; i < count; i++) snprintf(h + 2 * i, 3, "%02x", b[i]);
    NvStr *s = nv_str_new(h, count * 2); free(b); free(h);
    return s;
}

/* RSA signatures are checked with numbers of up to 8192 bits: 32-bit limbs, the least first. The key and
   the signature are public, so nothing here needs to take the same time for every value. */
#define RSA_LIMBS 256
typedef struct { uint32_t v[RSA_LIMBS]; int n; } Big;       /* n limbs are in use, the same for every number of one check */

static void big_from(Big *x, const unsigned char *bytes, int64_t count, int limbs) {
    memset(x, 0, sizeof *x); x->n = limbs;
    for (int64_t i = 0; i < count; i++) x->v[i / 4] |= (uint32_t)bytes[count - 1 - i] << (8 * (i % 4));
}
static int big_cmp(const Big *a, const Big *b) {
    for (int i = a->n - 1; i >= 0; i--) if (a->v[i] != b->v[i]) return a->v[i] < b->v[i] ? -1 : 1;
    return 0;
}
static void big_sub(Big *a, const Big *b) {
    uint64_t borrow = 0;
    for (int i = 0; i < a->n; i++) { uint64_t d = (uint64_t)a->v[i] - b->v[i] - borrow; a->v[i] = (uint32_t)d; borrow = d >> 63; }
}
/* r = a * b mod m, for a and b below m: one bit of b at a time, doubling what there is and adding a. */
static void big_mulmod(Big *r, const Big *a, const Big *b, const Big *m) {
    Big acc; memset(&acc, 0, sizeof acc); acc.n = m->n;
    for (int bit = m->n * 32 - 1; bit >= 0; bit--) {
        uint32_t carry = 0;
        for (int i = 0; i < acc.n; i++) { uint32_t top = acc.v[i] >> 31; acc.v[i] = acc.v[i] << 1 | carry; carry = top; }
        if (carry || big_cmp(&acc, m) >= 0) big_sub(&acc, m);
        if (b->v[bit / 32] >> (bit % 32) & 1) {
            uint64_t c = 0;
            for (int i = 0; i < acc.n; i++) { c += (uint64_t)acc.v[i] + a->v[i]; acc.v[i] = (uint32_t)c; c >>= 32; }
            if (c || big_cmp(&acc, m) >= 0) big_sub(&acc, m);
        }
    }
    *r = acc;
}

/* All of a Base64 text as bytes (malloc'd), or NULL if it is not Base64. */
static unsigned char *b64_all(NvStr *s, int64_t *count) {
    unsigned char *out = malloc((size_t)s->len + 1);
    *count = b64_bytes(s, out, s->len);
    if (*count < 0) { free(out); return NULL; }
    return out;
}
unsigned char *nv_base64_all(NvStr *s, int64_t *count) { return b64_all(s, count); }

/* RS256, which is RSASSA-PKCS1-v1_5 with SHA-256 (RFC 8017, 8.2.2): the signature to the power of the
   exponent must be the whole padded hash, byte for byte, which is built here and compared; nothing of
   what the signature gives is read as a structure, which is where such checks have gone wrong. */
bool nv_crypto_rsa_verify_sha256(NvStr *modulus, NvStr *exponent, NvStr *message, NvStr *signature) {
    static const unsigned char INFO[19] = { 0x30,0x31,0x30,0x0d,0x06,0x09,0x60,0x86,0x48,0x01,0x65,0x03,0x04,0x02,0x01,0x05,0x00,0x04,0x20 };
    int64_t nn, en, sn; bool ok = false;
    unsigned char *nb = b64_all(modulus, &nn), *eb = b64_all(exponent, &en), *sb = b64_all(signature, &sn);
    const unsigned char *np = nb; const unsigned char *ep = eb;
    if (nb) while (nn > 0 && *np == 0) { np++; nn--; }          /* a number may be written with zeros in front */
    if (eb) while (en > 0 && *ep == 0) { ep++; en--; }
    /* A key of 2048 to 8192 bits, an odd exponent of at least 3 that fits 64 bits, a signature as long as the key. */
    if (nb && eb && sb && nn >= 256 && nn <= RSA_LIMBS * 4 && (np[0] & 0x80 || nn > 256) && (np[nn - 1] & 1)
        && en >= 1 && en <= 8 && (ep[en - 1] & 1) && !(en == 1 && ep[0] < 3) && sn == nn) {
        int limbs = (int)((nn + 3) / 4);
        Big *m = malloc(sizeof(Big)), *s = malloc(sizeof(Big)), *r = malloc(sizeof(Big));
        big_from(m, np, nn, limbs); big_from(s, sb, sn, limbs);
        if (big_cmp(s, m) < 0) {
            uint64_t e = 0; for (int64_t i = 0; i < en; i++) e = e << 8 | ep[i];
            int top = 63; while (!(e >> top & 1)) top--;
            *r = *s;
            for (int bit = top - 1; bit >= 0; bit--) {
                big_mulmod(r, r, r, m);
                if (e >> bit & 1) big_mulmod(r, r, s, m);
            }
            unsigned char *want = malloc((size_t)nn), *got = malloc((size_t)nn);
            memset(want, 0xff, (size_t)nn); want[0] = 0; want[1] = 1; want[nn - 52] = 0;
            memcpy(want + nn - 51, INFO, 19);
            sha256((const unsigned char *)message->data, (size_t)message->len, want + nn - 32);
            for (int64_t i = 0; i < nn; i++) got[nn - 1 - i] = (unsigned char)(r->v[i / 4] >> (8 * (i % 4)));
            ok = memcmp(want, got, (size_t)nn) == 0;
            free(want); free(got);
        }
        free(m); free(s); free(r);
    }
    free(nb); free(eb); free(sb);
    return ok;
}

bool nv_ed25519_verify(NvStr *key, NvStr *message, NvStr *signature) {
    unsigned char pk[32], sig[64];
    if (b64_bytes(key, pk, 32) != 32 || b64_bytes(signature, sig, 64) != 64) return false;
    return ed25519_verify(sig, (const unsigned char *)message->data, (size_t)message->len, pk);
}

bool nv_ed25519_verify_bytes(NvStr *key, NvArray *bytes, NvStr *signature) {
    unsigned char pk[32], sig[64];
    if (b64_bytes(key, pk, 32) != 32 || b64_bytes(signature, sig, 64) != 64) return false;
    unsigned char *m = malloc((size_t)bytes->len + 1);
    for (int64_t i = 0; i < bytes->len; i++) m[i] = (unsigned char)bytes->data[i];
    bool ok = ed25519_verify(sig, m, (size_t)bytes->len, pk);
    free(m);
    return ok;
}
