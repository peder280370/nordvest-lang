/* nv_core.c — object model, strings, arrays, maps, generic operations. */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <math.h>
#include <inttypes.h>

const NvType nv_type_str     = { "str",     NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_array   = { "Array",   NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_map     = { "Map",     NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_bytes   = { "ByteStore", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_box     = { "Box",     NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_result  = { "Result",  NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_tuple   = { "Tuple",   NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_closure = { "Closure", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };
const NvType nv_type_cell    = { "Cell",    NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };

const NvDesc nv_desc_int    = { NV_INT,    NULL, 0 };
/* A word of a type the compiler did not know: an int to everything that reads the tag, but it may be a reference. */
const NvDesc nv_desc_word   = { NV_INT,    NULL, 0 };
const NvDesc nv_desc_float  = { NV_FLOAT,  NULL, 0 };
const NvDesc nv_desc_bool   = { NV_BOOL,   NULL, 0 };
const NvDesc nv_desc_unit   = { NV_UNIT,   NULL, 0 };
const NvDesc nv_desc_ref    = { NV_REF,    NULL, 0 };
const NvDesc nv_desc_char   = { NV_CHAR,   NULL, 0 };
const NvDesc nv_desc_struct = { NV_STRUCT, NULL, 0 };
const NvDesc nv_desc_fn     = { NV_FN,     NULL, 0 };
const NvDesc nv_desc_opt    = { NV_REF,    NULL, 0 };

/* ── allocation ─────────────────────────────────────────────────────────── */

static void *alloc_obj(const NvType *type, int64_t bytes) {
    NvHeader *h = nv_alloc(bytes);
    h->rc = 1;
    h->type = type;
    return h;
}

NvObj *nv_new(const NvType *type) {
    return alloc_obj(type, (int64_t)sizeof(NvHeader) + type->nfields * (int64_t)sizeof(nv_word));
}

NvObj *nv_clone(const NvObj *src) {
    if (!src) return NULL;
    const NvType *t = src->h.type;
    NvObj *dst = nv_new(t);
    for (int64_t i = 0; i < t->nfields; i++) {
        nv_word v = src->fields[i];
        if (t->field_descs && v) {
            const NvDesc *d = t->field_descs[i];
            if (d->tag == NV_TPARAM) d = (const NvDesc *)NV_P(src->fields[d->count]);
            if (d->tag == NV_STRUCT) v = NV_W(nv_clone(NV_P(v)));
        }
        dst->fields[i] = v;
    }
    return dst;
}

/* ── panic ──────────────────────────────────────────────────────────────── */

bool nv_test_intercept(const char *msg);

_Thread_local NvFrame *nv_trace_top;

/* The calls in progress on this thread, innermost first: "  at name (file:line)". A run of
 * frames at one place, as recursion leaves, is one line with a count. */
static void print_trace(void) {
    enum { SHOWN = 24 };
    int lines = 0, hidden = 0;
    for (NvFrame *f = nv_trace_top; f; ) {
        int times = 1;
        NvFrame *next = f->up;
        while (next && next->where == f->where && next->line == f->line) { times++; next = next->up; }
        if (lines < SHOWN) {
            const char *name = f->where[0], *file = f->where[1];
            if (file[0]) fprintf(stderr, "  at %s (%s:%d)", name, file, (int)f->line);
            else         fprintf(stderr, "  at %s", name);
            if (times > 1) fprintf(stderr, ", %d times", times);
            fputc('\n', stderr);
            lines++;
        } else hidden += times;
        f = next;
    }
    if (hidden) fprintf(stderr, "  and %d more\n", hidden);
}

_Noreturn void nv_panic_c(const char *msg) {
    nv_test_intercept(msg);
    fflush(stdout);
    fprintf(stderr, "panic: %s\n", msg);
    print_trace();
    exit(101);
}
_Noreturn void nv_panic(NvStr *msg) { nv_panic_c(msg ? msg->data : "nil"); }

/* ── strings ────────────────────────────────────────────────────────────── */

NvStr *nv_str_new(const char *bytes, int64_t len) {
    NvStr *s = nv_alloc_atomic((int64_t)sizeof(NvStr) + len + 1);       /* a string holds no references */
    s->h.rc = 1; s->h.type = &nv_type_str;
    s->len = len;
    if (len && bytes) memcpy(s->data, bytes, (size_t)len);
    s->data[len] = 0;
    return s;
}
NvStr *nv_str_from_c(const char *c) { return c ? nv_str_new(c, (int64_t)strlen(c)) : nv_str_new("", 0); }

NvStr *nv_str_concat(NvStr *a, NvStr *b) {
    int64_t la = a ? a->len : 0, lb = b ? b->len : 0;
    NvStr *s = nv_str_new(NULL, la + lb);
    if (la) memcpy(s->data, a->data, (size_t)la);
    if (lb) memcpy(s->data + la, b->data, (size_t)lb);
    return s;
}
bool nv_str_eq(NvStr *a, NvStr *b) {
    if (a == b) return true;
    if (!a || !b) return false;
    return a->len == b->len && memcmp(a->data, b->data, (size_t)a->len) == 0;
}
int64_t nv_str_cmp(NvStr *a, NvStr *b) {
    int64_t n = a->len < b->len ? a->len : b->len;
    int c = memcmp(a->data, b->data, (size_t)n);
    if (c) return c < 0 ? -1 : 1;
    return a->len == b->len ? 0 : (a->len < b->len ? -1 : 1);
}
int64_t nv_str_len(NvStr *s) {            /* length in Unicode code points */
    int64_t n = 0;
    for (int64_t i = 0; i < s->len; i++) if (((unsigned char)s->data[i] & 0xC0) != 0x80) n++;
    return n;
}
/* The digits of v, written backwards from end; gives where they start. printf costs several times this, and every interpolation of an int comes here. */
static char *int_digits(char *end, int64_t v) {
    char *p = end;
    uint64_t u = v < 0 ? 0 - (uint64_t)v : (uint64_t)v;
    do { *--p = (char)('0' + u % 10); u /= 10; } while (u);
    if (v < 0) *--p = '-';
    return p;
}
NvStr *nv_int_to_str(int64_t v) { char b[24]; char *p = int_digits(b + sizeof b, v); return nv_str_new(p, (int64_t)(b + sizeof b - p)); }

/* Shortest decimal that round-trips, always with a decimal point or exponent. */
NvStr *nv_float_to_str(double v) {
    char b[40];
    if (isnan(v)) return nv_str_from_c("nan");
    if (isinf(v)) return nv_str_from_c(v < 0 ? "-∞" : "∞");
    int n = 0;
    /* 15 digits come back as the same double or none fewer do, and %g drops the zeros at the end: so the shortest is found in at most three tries. */
    for (int prec = 15; prec <= 17; prec++) {
        n = snprintf(b, sizeof b, "%.*g", prec, v);
        if (strtod(b, NULL) == v) {
            if (prec == 15) { prec = 0; for (char *c = b; *c && *c != 'e'; c++) if (*c >= '0' && *c <= '9' && (prec || *c != '0')) prec++; if (!prec) prec = 1; }
            /* %g switches to an exponent when the digits run out (30.0 as 3e+01); keep ordinary magnitudes positional. */
            double m = fabs(v);
            if (strchr(b, 'e') && m >= 1e-5 && m < 1e16) {
                int dec = prec - 1 - (int)floor(log10(m));
                n = snprintf(b, sizeof b, "%.*f", dec < 0 ? 0 : dec, v);
            }
            break;
        }
    }
    if (!strpbrk(b, ".e")) { b[n++] = '.'; b[n++] = '0'; b[n] = 0; }
    return nv_str_new(b, n);
}
NvStr *nv_bool_to_str(bool v) { return nv_str_from_c(v ? "true" : "false"); }

static int utf8_encode(int64_t c, char *out) {
    if (c < 0x80)    { out[0] = (char)c; return 1; }
    if (c < 0x800)   { out[0] = (char)(0xC0 | (c >> 6)); out[1] = (char)(0x80 | (c & 0x3F)); return 2; }
    if (c < 0x10000) { out[0] = (char)(0xE0 | (c >> 12)); out[1] = (char)(0x80 | ((c >> 6) & 0x3F)); out[2] = (char)(0x80 | (c & 0x3F)); return 3; }
    out[0] = (char)(0xF0 | (c >> 18)); out[1] = (char)(0x80 | ((c >> 12) & 0x3F));
    out[2] = (char)(0x80 | ((c >> 6) & 0x3F)); out[3] = (char)(0x80 | (c & 0x3F)); return 4;
}
NvStr *nv_char_to_str(int64_t c) { char b[4]; return nv_str_new(b, utf8_encode(c, b)); }

/* ── string builder (internal) ──────────────────────────────────────────── */

typedef struct { char *p; int64_t len, cap; } Buf;
static void buf_add(Buf *b, const char *s, int64_t n) {
    if (b->len + n + 1 > b->cap) {
        b->cap = (b->len + n + 1) * 2;
        b->p = realloc(b->p, (size_t)b->cap);
        if (!b->p) nv_panic_c("out of memory");
    }
    memcpy(b->p + b->len, s, (size_t)n);
    b->len += n;
}
static void buf_c(Buf *b, const char *s) { buf_add(b, s, (int64_t)strlen(s)); }
static void buf_s(Buf *b, NvStr *s) { if (s) buf_add(b, s->data, s->len); }
static NvStr *buf_done(Buf *b) { NvStr *s = nv_str_new(b->p, b->len); free(b->p); return s; }

/* ── objects ────────────────────────────────────────────────────────────── */

void *nv_find_method(const void *obj, const char *sel) {
    if (!obj) return NULL;
    for (const NvType *t = ((const NvHeader *)obj)->type; t; t = t->parent)
        for (int64_t i = 0; i < t->nmethods; i++)
            if (t->methods[i].sel == sel || strcmp(t->methods[i].sel, sel) == 0) return t->methods[i].fn;
    return NULL;
}
void *nv_method(const void *obj, const char *sel) {
    if (!obj) { char m[160]; snprintf(m, sizeof m, "method '%s' called on nil", sel); nv_panic_c(m); }
    void *f = nv_find_method(obj, sel);
    if (!f) { char m[200]; snprintf(m, sizeof m, "type '%s' has no method '%s'", ((const NvHeader *)obj)->type->name, sel); nv_panic_c(m); }
    return f;
}
bool nv_is_a(const void *obj, const NvType *type) {
    if (!obj) return false;
    for (const NvType *t = ((const NvHeader *)obj)->type; t; t = t->parent) {
        if (t == type) return true;
        if (t->interfaces) for (const NvType **i = t->interfaces; *i; i++) if (*i == type) return true;
    }
    return false;
}
NvStr *nv_type_name(const void *obj) { return nv_str_from_c(obj ? ((const NvHeader *)obj)->type->name : "nil"); }

/* ── bytes ──────────────────────────────────────────────────────────────── */

/* A Bytes of std.bytes keeps one of these: a byte to a byte, where an array of ints has a word. */
NvBytes *nv_bytes_new(void) { NvBytes *b = alloc_obj(&nv_type_bytes, sizeof(NvBytes)); b->len = 0; b->cap = 0; b->data = NULL; return b; }
static void bytes_room(NvBytes *b, int64_t more) {
    if (b->len + more <= b->cap) return;
    int64_t cap = b->cap < 16 ? 16 : b->cap * 2;
    while (cap < b->len + more) cap *= 2;
    unsigned char *data = nv_alloc_atomic(cap);
    if (b->len > 0) memcpy(data, b->data, (size_t)b->len);
    b->data = data; b->cap = cap;
}
void nv_bytes_add(NvBytes *b, const void *data, int64_t n) {
    if (n <= 0) return;
    bytes_room(b, n); memcpy(b->data + b->len, data, (size_t)n); b->len += n;
}
NvBytes *nv_bytes_from(const void *data, int64_t n) { NvBytes *b = nv_bytes_new(); nv_bytes_add(b, data, n); return b; }
NvBytes *nv_bytes_zeros(int64_t n) {
    NvBytes *b = nv_bytes_new();
    if (n > 0) { bytes_room(b, n); memset(b->data, 0, (size_t)n); b->len = n; }
    return b;
}
int64_t nv_bytes_len(NvBytes *b) { return b->len; }
int64_t nv_bytes_get(NvBytes *b, int64_t i) {
    if (i < 0 || i >= b->len) nv_panic_c("a byte was asked for outside the buffer");
    return b->data[i];
}
void nv_bytes_set(NvBytes *b, int64_t i, int64_t v) {
    if (i < 0 || i >= b->len) nv_panic_c("a byte was set outside the buffer");
    b->data[i] = (unsigned char)v;
}
void nv_bytes_push(NvBytes *b, int64_t v) { bytes_room(b, 1); b->data[b->len++] = (unsigned char)v; }
void nv_bytes_push_array(NvBytes *b, NvArray *a) {
    bytes_room(b, a->len);
    for (int64_t i = 0; i < a->len; i++) b->data[b->len + i] = (unsigned char)a->data[i];
    b->len += a->len;
}
void nv_bytes_push_bytes(NvBytes *b, NvBytes *o) { int64_t n = o->len; bytes_room(b, n); memmove(b->data + b->len, o->data, (size_t)n); b->len += n; }
void nv_bytes_push_str(NvBytes *b, NvStr *s) { nv_bytes_add(b, s->data, s->len); }
NvArray *nv_bytes_to_array(NvBytes *b) {
    NvArray *a = nv_array_new(b->len, &nv_desc_int);
    for (int64_t i = 0; i < b->len; i++) nv_array_push(a, b->data[i]);
    return a;
}
/* The bytes from start up to end, both held to the buffer. */
NvBytes *nv_bytes_slice(NvBytes *b, int64_t start, int64_t end) {
    if (start < 0) start = 0;
    if (end > b->len) end = b->len;
    return end > start ? nv_bytes_from(b->data + start, end - start) : nv_bytes_new();
}
/* Where the bytes of an array first are, at or after a place; -1 where they are not. */
int64_t nv_bytes_find(NvBytes *b, NvArray *pattern, int64_t from) {
    int64_t n = pattern->len;
    for (int64_t i = from < 0 ? 0 : from; i + n <= b->len; i++) {
        int64_t k = 0;
        while (k < n && b->data[i + k] == (unsigned char)pattern->data[k] && pattern->data[k] >= 0 && pattern->data[k] <= 255) k++;
        if (k == n) return i;
    }
    return -1;
}
/* `count` bits from bit `at` of the buffer as a number: the first bit is the top of the first byte and of the
   number, or with `low` the bottom of both. The caller has seen that the bits are there. */
int64_t nv_bytes_bits(NvBytes *b, int64_t at, int64_t count, bool low) {
    if (at < 0 || count < 0 || count > 64 || at + count > b->len * 8) nv_panic_c("bits were asked for outside the buffer");
    uint64_t v = 0;
    for (int64_t k = 0; k < count; k++, at++) {
        unsigned char byte = b->data[at >> 3];
        if (low) v |= (uint64_t)((byte >> (at & 7)) & 1) << k;
        else v = (v << 1) | ((byte >> (7 - (at & 7))) & 1);
    }
    return (int64_t)v;
}
/* Adds the low `count` bits of a value after bit `at`, which is how many bits the buffer holds: in the order `nv_bytes_bits` reads. */
void nv_bytes_put_bits(NvBytes *b, int64_t at, int64_t value, int64_t count, bool low) {
    if (at < 0 || count < 0 || count > 64 || at > b->len * 8) nv_panic_c("bits were written outside the buffer");
    for (int64_t k = 0; k < count; k++, at++) {
        if ((at >> 3) == b->len) nv_bytes_push(b, 0);
        int bit = (int)(((uint64_t)value >> (low ? k : count - 1 - k)) & 1);
        if (bit) b->data[at >> 3] |= (unsigned char)(1 << (low ? (at & 7) : 7 - (at & 7)));
    }
}
bool nv_bytes_same(NvBytes *a, NvBytes *b) { return a->len == b->len && (a->len == 0 || memcmp(a->data, b->data, (size_t)a->len) == 0); }
/* The bytes as the string they spell; NULL where they are not well-formed UTF-8 (the library then says where). */
/* The bytes as a string whether or not they are UTF-8: a body of std.http is a string of whatever bytes came. */
NvStr *nv_bytes_raw_text(NvBytes *b) { return nv_str_new((const char *)b->data, b->len); }
NvStr *nv_bytes_text(NvBytes *b) {
    const unsigned char *p = b->data; int64_t n = b->len, i = 0;
    while (i < n) {
        unsigned char c = p[i];
        if (c < 0x80) { i++; continue; }
        int more = c >= 0xF0 ? 3 : c >= 0xE0 ? 2 : c >= 0xC2 ? 1 : -1;
        if (more < 0 || c > 0xF4 || i + more >= n) return NULL;
        for (int k = 1; k <= more; k++) if ((p[i + k] & 0xC0) != 0x80) return NULL;
        if (c == 0xE0 && p[i + 1] < 0xA0) return NULL;      /* longer than the character needs */
        if (c == 0xED && p[i + 1] > 0x9F) return NULL;      /* half of a surrogate pair */
        if (c == 0xF0 && p[i + 1] < 0x90) return NULL;
        if (c == 0xF4 && p[i + 1] > 0x8F) return NULL;      /* past U+10FFFF */
        i += more + 1;
    }
    return nv_str_new((const char *)p, n);
}

/* ── boxes, results, tuples, closures, cells ────────────────────────────── */

NvBox *nv_box(nv_word v, const NvDesc *d) { NvBox *b = alloc_obj(&nv_type_box, sizeof(NvBox)); b->value = v; b->desc = d; return b; }
void *nv_some(nv_word v, const NvDesc *d) { return nv_opt_is_bare(d) ? NV_P(v) : (void *)nv_box(v, d); }
nv_word nv_opt_value(void *opt, const NvDesc *d) { return nv_opt_is_bare(d) ? NV_W(opt) : ((NvBox *)opt)->value; }
static NvResult *mk_result(int64_t e, nv_word v, const NvDesc *d) {
    NvResult *r = alloc_obj(&nv_type_result, sizeof(NvResult)); r->is_err = e; r->value = v; r->desc = d; return r;
}
NvResult *nv_ok(nv_word v, const NvDesc *d)  { return mk_result(0, v, d); }
NvResult *nv_err(nv_word v, const NvDesc *d) { return mk_result(1, v, d); }
NvTuple *nv_tuple_new(int64_t n, const NvDesc **descs) {
    NvTuple *t = alloc_obj(&nv_type_tuple, (int64_t)sizeof(NvTuple) + n * (int64_t)sizeof(nv_word)); t->n = n; t->descs = descs; return t;
}
NvClosure *nv_closure_new(void *fn, int64_t ncap) {
    NvClosure *c = alloc_obj(&nv_type_closure, (int64_t)sizeof(NvClosure) + ncap * (int64_t)sizeof(nv_word)); c->fn = fn; c->ncap = ncap; return c;
}
NvCell *nv_cell_new(nv_word v) { NvCell *c = alloc_obj(&nv_type_cell, sizeof(NvCell)); c->value = v; return c; }

NvStr *nv_error_message(void *err) {
    if (!err) return nv_str_from_c("nil");
    if (((NvHeader *)err)->type == &nv_type_str) return err;
    nv_word (*f)(void *) = (nv_word (*)(void *))nv_find_method(err, "message");
    if (f) return NV_P(f(err));
    return nv_to_str(NV_W(err), &nv_desc_ref);
}

/* Descriptor of field i; a field whose type is a type parameter finds it in the object's hidden fields. */
static const NvDesc *fdesc(const NvObj *o, int64_t i) {
    const NvDesc *d = o->h.type->field_descs[i];
    return d->tag == NV_TPARAM ? (const NvDesc *)NV_P(o->fields[d->count]) : d;
}
static bool hidden_field(const NvType *t, int64_t i) { return t->field_names[i][0] == '$'; }

/* ── generic to_str / eq / cmp / hash ───────────────────────────────────── */

static void str_into(Buf *b, nv_word v, const NvDesc *d, bool quote);

static void ref_into(Buf *b, void *p, bool quote) {
    if (!p) { buf_c(b, "nil"); return; }
    const NvType *t = ((NvHeader *)p)->type;
    if (t == &nv_type_str) {
        if (quote) buf_c(b, "\"");
        buf_s(b, p);
        if (quote) buf_c(b, "\"");
    } else if (t == &nv_type_array) {
        NvArray *a = p;
        buf_c(b, "[");
        for (int64_t i = 0; i < a->len; i++) { if (i) buf_c(b, ", "); str_into(b, a->data[i], a->elem, true); }
        buf_c(b, "]");
    } else if (t == &nv_type_buffer) {
        NvBuffer *f = p;
        buf_c(b, "[");
        for (int64_t i = 0; i < f->len; i++) {
            if (i) buf_c(b, ", ");
            if (f->kind == NV_B_F32) buf_s(b, nv_float_to_str((double)((float *)f->data)[i]));
            else if (f->kind == NV_B_F32X4) {
                buf_c(b, "(");
                for (int k = 0; k < 4; k++) { if (k) buf_c(b, ", "); buf_s(b, nv_float_to_str((double)((float *)f->data)[4 * i + k])); }
                buf_c(b, ")");
            } else { char t[32]; snprintf(t, sizeof t, "%" PRId64, f->kind == NV_B_I32 ? (int64_t)((int32_t *)f->data)[i] : ((int64_t *)f->data)[i]); buf_c(b, t); }
        }
        buf_c(b, "]");
    } else if (t == &nv_type_box) {
        str_into(b, ((NvBox *)p)->value, ((NvBox *)p)->desc, quote);
    } else if (t == &nv_type_result) {
        NvResult *r = p;
        buf_c(b, r->is_err ? "Err(" : "Ok(");
        str_into(b, r->value, r->is_err ? &nv_desc_ref : r->desc, true);
        buf_c(b, ")");
    } else if (t == &nv_type_tuple) {
        NvTuple *tu = p;
        buf_c(b, "(");
        for (int64_t i = 0; i < tu->n; i++) { if (i) buf_c(b, ", "); str_into(b, tu->items[i], tu->descs[i], true); }
        buf_c(b, ")");
    } else if (t == &nv_type_map) {
        NvArray *ks = nv_map_keys(p), *vs = nv_map_values(p);
        if (ks->len == 0) { buf_c(b, "[:]"); return; }
        buf_c(b, "[");
        for (int64_t i = 0; i < ks->len; i++) {
            if (i) buf_c(b, ", ");
            str_into(b, ks->data[i], ks->elem, true); buf_c(b, ": "); str_into(b, vs->data[i], vs->elem, true);
        }
        buf_c(b, "]");
    } else if (t == &nv_type_closure) {
        buf_c(b, "<fn>");
    } else {
        nv_word (*f)(void *) = (nv_word (*)(void *))nv_find_method(p, "toString");
        if (!f) f = (nv_word (*)(void *))nv_find_method(p, "str");
        if (f) { buf_s(b, NV_P(f(p))); return; }
        NvObj *o = p;
        buf_c(b, t->name);
        { int64_t shown = 0; for (int64_t i = 0; i < t->nfields; i++) if (!hidden_field(t, i)) shown++;
          if (shown == 0 && t->kind == NV_T_VARIANT) return; }
        buf_c(b, "(");
        bool first = true;
        for (int64_t i = 0; i < t->nfields; i++) {
            if (hidden_field(t, i)) continue;
            if (!first) buf_c(b, ", ");
            first = false;
            buf_c(b, t->field_names[i]); buf_c(b, ": ");
            str_into(b, o->fields[i], fdesc(o, i), true);
        }
        buf_c(b, ")");
    }
}

static void str_into(Buf *b, nv_word v, const NvDesc *d, bool quote) {
    switch (d ? d->tag : NV_INT) {
        case NV_INT:   { char t[24]; char *p = int_digits(t + sizeof t, v); buf_add(b, p, (int64_t)(t + sizeof t - p)); break; }
        case NV_FLOAT: buf_s(b, nv_float_to_str(nv_to_f(v))); break;
        case NV_BOOL:  buf_c(b, v ? "true" : "false"); break;
        case NV_UNIT:  buf_c(b, "()"); break;
        case NV_CHAR:  { char t[5]; t[utf8_encode(v, t)] = 0; buf_c(b, t); break; }
        case NV_ENUM:  buf_c(b, v >= 0 && v < d->count ? d->names[v] : "?"); break;
        case NV_FN:    buf_c(b, "<fn>"); break;
        default:       ref_into(b, NV_P(v), quote); break;
    }
}

NvStr *nv_to_str(nv_word v, const NvDesc *d) { Buf b = {0}; str_into(&b, v, d, false); return buf_done(&b); }

/* For a debugger to call in a stopped program: the text `print` would give, as a C string.
 * nv_debug_describe takes any heap object or NULL; nv_debug_describe_word a word and its descriptor. */
const char *nv_debug_describe_word(nv_word v, const NvDesc *d) { Buf b = {0}; str_into(&b, v, d, true); return buf_done(&b)->data; }
const char *nv_debug_describe(void *obj) { return nv_debug_describe_word(NV_W(obj), &nv_desc_ref); }

static bool map_eq(NvMap *x, NvMap *y);
bool nv_eq(nv_word a, nv_word b, const NvDesc *d) {
    int64_t tag = d ? d->tag : NV_INT;
    if (tag == NV_FLOAT) return nv_to_f(a) == nv_to_f(b);
    if (tag != NV_REF && tag != NV_STRUCT) return a == b;
    if (a == b) return true;
    void *pa = NV_P(a), *pb = NV_P(b);
    if (!pa || !pb) return false;
    const NvType *t = ((NvHeader *)pa)->type;
    if (t != ((NvHeader *)pb)->type) return false;
    if (t == &nv_type_str) return nv_str_eq(pa, pb);
    if (t == &nv_type_box) return nv_eq(((NvBox *)pa)->value, ((NvBox *)pb)->value, ((NvBox *)pa)->desc);
    if (t == &nv_type_array) {
        NvArray *x = pa, *y = pb;
        if (x->len != y->len) return false;
        for (int64_t i = 0; i < x->len; i++) if (!nv_eq(x->data[i], y->data[i], x->elem)) return false;
        return true;
    }
    if (t == &nv_type_tuple) {
        NvTuple *x = pa, *y = pb;
        if (x->n != y->n) return false;
        for (int64_t i = 0; i < x->n; i++) if (!nv_eq(x->items[i], y->items[i], x->descs[i])) return false;
        return true;
    }
    if (t == &nv_type_result) {
        NvResult *x = pa, *y = pb;
        return x->is_err == y->is_err && nv_eq(x->value, y->value, x->is_err ? &nv_desc_ref : x->desc);
    }
    if (t == &nv_type_map) return map_eq(pa, pb);
    if (t->kind == NV_T_BUILTIN) return false;
    nv_word (*f)(void *, nv_word) = (nv_word (*)(void *, nv_word))nv_find_method(pa, "==");
    if (f) return f(pa, b) != 0;
    if (t->kind == NV_T_CLASS) return false;           /* classes compare by identity */
    NvObj *x = pa, *y = pb;
    for (int64_t i = 0; i < t->nfields; i++) if (!hidden_field(t, i) && !nv_eq(x->fields[i], y->fields[i], fdesc(x, i))) return false;
    return true;
}

int64_t nv_cmp(nv_word a, nv_word b, const NvDesc *d) {
    int64_t tag = d ? d->tag : NV_INT;
    if (tag == NV_FLOAT) { double x = nv_to_f(a), y = nv_to_f(b); return x < y ? -1 : (x > y ? 1 : 0); }
    if (tag != NV_REF && tag != NV_STRUCT) return a < b ? -1 : (a > b ? 1 : 0);
    void *pa = NV_P(a), *pb = NV_P(b);
    if (!pa || !pb) return pa == pb ? 0 : (pa ? 1 : -1);
    const NvType *t = ((NvHeader *)pa)->type;
    if (t == &nv_type_str) return nv_str_cmp(pa, pb);
    if (t == &nv_type_box) return nv_cmp(((NvBox *)pa)->value, ((NvBox *)pb)->value, ((NvBox *)pa)->desc);
    if (t == &nv_type_array) {
        NvArray *x = pa, *y = pb;
        for (int64_t i = 0; i < x->len && i < y->len; i++) { int64_t c = nv_cmp(x->data[i], y->data[i], x->elem); if (c) return c; }
        return x->len < y->len ? -1 : (x->len > y->len ? 1 : 0);
    }
    if (t == &nv_type_tuple) {
        NvTuple *x = pa, *y = pb;
        for (int64_t i = 0; i < x->n; i++) { int64_t c = nv_cmp(x->items[i], y->items[i], x->descs[i]); if (c) return c; }
        return 0;
    }
    nv_word (*f)(void *, nv_word) = (nv_word (*)(void *, nv_word))nv_find_method(pa, "compare");
    if (f) return f(pa, b);
    if (t->kind == NV_T_BUILTIN) return 0;
    NvObj *x = pa, *y = pb;
    for (int64_t i = 0; i < t->nfields; i++) { if (hidden_field(t, i)) continue; int64_t c = nv_cmp(x->fields[i], y->fields[i], fdesc(x, i)); if (c) return c; }
    return 0;
}

static int64_t mix(int64_t h, int64_t v) { uint64_t x = (uint64_t)h ^ (uint64_t)v; x *= 0x9E3779B97F4A7C15ull; x ^= x >> 32; return (int64_t)x; }

int64_t nv_hash(nv_word v, const NvDesc *d) {
    int64_t tag = d ? d->tag : NV_INT;
    if (tag == NV_FLOAT) { double x = nv_to_f(v); if (x == 0) x = 0; return mix(0, nv_from_f(x)); }
    if (tag != NV_REF && tag != NV_STRUCT) return mix(0, v);
    void *p = NV_P(v);
    if (!p) return 0;
    const NvType *t = ((NvHeader *)p)->type;
    if (t == &nv_type_str) {
        NvStr *s = p; uint64_t h = 1469598103934665603ull;
        for (int64_t i = 0; i < s->len; i++) { h ^= (unsigned char)s->data[i]; h *= 1099511628211ull; }
        return (int64_t)h;
    }
    if (t == &nv_type_box) return nv_hash(((NvBox *)p)->value, ((NvBox *)p)->desc);
    if (t == &nv_type_array) { NvArray *a = p; int64_t h = 7; for (int64_t i = 0; i < a->len; i++) h = mix(h, nv_hash(a->data[i], a->elem)); return h; }
    if (t == &nv_type_tuple) { NvTuple *a = p; int64_t h = 11; for (int64_t i = 0; i < a->n; i++) h = mix(h, nv_hash(a->items[i], a->descs[i])); return h; }
    nv_word (*f)(void *) = (nv_word (*)(void *))nv_find_method(p, "hash");
    if (f) return f(p);
    if (t->kind == NV_T_CLASS || t->kind == NV_T_BUILTIN) return mix(0, v);
    NvObj *o = p; int64_t h = 13;
    for (int64_t i = 0; i < t->nfields; i++) if (!hidden_field(t, i)) h = mix(h, nv_hash(o->fields[i], fdesc(o, i)));
    return h;
}

/* Format specifier: [[fill]align][sign][0][width][,][.precision][type]
 * align < > ^   type d x X b o f e g s %                                   */
NvStr *nv_format(nv_word v, const NvDesc *d, NvStr *spec) {
    const char *p = spec ? spec->data : "";
    char fill = ' ', align = 0, sign = 0, type = 0;
    int width = 0, prec = -1; bool comma = false;
    if (p[0] && (p[1] == '<' || p[1] == '>' || p[1] == '^')) { fill = p[0]; align = p[1]; p += 2; }
    else if (*p == '<' || *p == '>' || *p == '^') align = *p++;
    if (*p == '+' || *p == ' ') sign = *p++;
    if (*p == '0') { if (!align) { fill = '0'; align = '='; } p++; }
    while (*p >= '0' && *p <= '9') width = width * 10 + (*p++ - '0');
    if (*p == ',') { comma = true; p++; }
    if (*p == '.') { p++; prec = 0; while (*p >= '0' && *p <= '9') prec = prec * 10 + (*p++ - '0'); }
    if (*p) type = *p;

    char body[400]; int n = 0;
    int64_t tag = d ? d->tag : NV_INT;
    bool numeric = tag == NV_INT || tag == NV_FLOAT;
    if (tag == NV_INT && (type == 'f' || type == 'e' || type == 'g' || type == '%')) { v = nv_from_f((double)v); tag = NV_FLOAT; }
    if (tag == NV_INT) {
        uint64_t u = (uint64_t)(v < 0 ? -v : v);
        char digits[80]; int k = 0;
        if (type == 'x' || type == 'X') k = snprintf(digits, sizeof digits, type == 'x' ? "%" PRIx64 : "%" PRIX64, u);
        else if (type == 'o') k = snprintf(digits, sizeof digits, "%" PRIo64, u);
        else if (type == 'b') { char t[65]; int j = 0; do { t[j++] = (char)('0' + (u & 1)); u >>= 1; } while (u); while (j) digits[k++] = t[--j]; digits[k] = 0; }
        else k = snprintf(digits, sizeof digits, "%" PRIu64, u);
        if (v < 0) body[n++] = '-'; else if (sign) body[n++] = sign;
        for (int i = 0; i < k; i++) { if (comma && i && (k - i) % 3 == 0) body[n++] = ','; body[n++] = digits[i]; }
    } else if (tag == NV_FLOAT) {
        double x = nv_to_f(v);
        if (type == '%') x *= 100.0;
        char num[340]; int k;
        if (type == 'e') k = snprintf(num, sizeof num, "%.*e", prec < 0 ? 6 : prec, fabs(x));
        else if (type == 'g') k = snprintf(num, sizeof num, "%.*g", prec < 0 ? 6 : prec, fabs(x));
        else if (prec >= 0 || type == 'f' || type == '%') k = snprintf(num, sizeof num, "%.*f", prec < 0 ? 6 : prec, fabs(x));
        else { NvStr *s = nv_float_to_str(fabs(x)); k = (int)s->len; memcpy(num, s->data, (size_t)k + 1); }
        if (signbit(x) && x != 0) body[n++] = '-'; else if (sign) body[n++] = sign;
        int intlen = 0; while (intlen < k && num[intlen] >= '0' && num[intlen] <= '9') intlen++;
        for (int i = 0; i < k; i++) { if (comma && i && i < intlen && (intlen - i) % 3 == 0) body[n++] = ','; body[n++] = num[i]; }
        if (type == '%') body[n++] = '%';
    } else {
        NvStr *s = nv_to_str(v, d);
        int64_t len = s->len;
        if (prec >= 0 && prec < len) len = prec;
        if (len > (int64_t)sizeof body - 1) len = sizeof body - 1;
        memcpy(body, s->data, (size_t)len); n = (int)len;
    }
    body[n] = 0;
    int cps = 0; for (int i = 0; i < n; i++) if (((unsigned char)body[i] & 0xC0) != 0x80) cps++;
    int pad = width > cps ? width - cps : 0;
    if (!align) align = numeric ? '>' : '<';
    Buf b = {0};
    int left = align == '<' ? 0 : align == '^' ? pad / 2 : pad, right = pad - left;
    int skip = 0;
    if (align == '=') { if (n && (body[0] == '-' || body[0] == '+' || body[0] == ' ')) { buf_add(&b, body, 1); skip = 1; } }
    for (int i = 0; i < left; i++) buf_add(&b, &fill, 1);
    buf_add(&b, body + skip, n - skip);
    for (int i = 0; i < right; i++) buf_add(&b, &fill, 1);
    return buf_done(&b);
}

/* ── arrays ─────────────────────────────────────────────────────────────── */

/* True for an array of numbers: its elements are memory the collector neither scans nor takes for
 * references. Only the four descriptors themselves say so; an unknown type is nv_desc_word. */
static bool numbers(const NvDesc *d) { return d == &nv_desc_int || d == &nv_desc_float || d == &nv_desc_bool || d == &nv_desc_char; }
NvArray *nv_array_new(int64_t cap, const NvDesc *elem) {
    NvArray *a = alloc_obj(&nv_type_array, sizeof(NvArray));
    a->cap = cap > 0 ? cap : 0;
    a->elem = elem ? elem : &nv_desc_word;
    /* One spare word: a pointer just past the last element still points into the block. */
    int64_t bytes = (a->cap + 1) * (int64_t)sizeof(nv_word);
    a->data = !a->cap ? NULL : numbers(a->elem) ? nv_alloc_atomic(bytes) : nv_alloc(bytes);
    return a;
}
/* An array of n elements, each zero: what `xs.map(f)` stores into, element by element. */
NvArray *nv_array_sized(int64_t n, const NvDesc *elem) { NvArray *a = nv_array_new(n, elem); a->len = a->cap; return a; }
static void array_reserve(NvArray *a, int64_t need) {
    if (need <= a->cap) return;
    int64_t cap = a->cap ? a->cap * 2 : 4;
    if (cap < need) cap = need;
    int64_t bytes = (cap + 1) * (int64_t)sizeof(nv_word);
    a->data = numbers(a->elem) ? nv_realloc_atomic(a->data, bytes) : nv_realloc(a->data, bytes);
    a->cap = cap;
}
void nv_array_push(NvArray *a, nv_word v) { array_reserve(a, a->len + 1); a->data[a->len++] = v; }
static _Noreturn void bounds(int64_t i, int64_t len) {
    char m[96]; snprintf(m, sizeof m, "index %" PRId64 " out of bounds for length %" PRId64, i, len); nv_panic_c(m);
}
void nv_array_bounds(int64_t i, int64_t len) { bounds(i, len); }
nv_word nv_array_get(NvArray *a, int64_t i) { if (i < 0 || i >= a->len) bounds(i, a->len); return a->data[i]; }
void nv_array_set(NvArray *a, int64_t i, nv_word v) { if (i < 0 || i >= a->len) bounds(i, a->len); a->data[i] = v; }
int64_t nv_array_len(NvArray *a) { return a ? a->len : 0; }
NvArray *nv_array_slice(NvArray *a, int64_t from, int64_t to) {
    if (from < 0) from = 0;
    if (to > a->len) to = a->len;
    NvArray *r = nv_array_new(to > from ? to - from : 0, a->elem);
    for (int64_t i = from; i < to; i++) r->data[r->len++] = a->data[i];
    return r;
}
NvArray *nv_array_copy(NvArray *a) { return nv_array_slice(a, 0, a->len); }
NvArray *nv_array_concat(NvArray *a, NvArray *b) {
    NvArray *r = nv_array_new(a->len + b->len, a->elem);
    for (int64_t i = 0; i < a->len; i++) r->data[r->len++] = a->data[i];
    for (int64_t i = 0; i < b->len; i++) r->data[r->len++] = b->data[i];
    return r;
}
NvArray *nv_range(int64_t from, int64_t to) {
    NvArray *r = nv_array_new(to > from ? to - from : 0, &nv_desc_int);
    for (int64_t i = from; i < to; i++) r->data[r->len++] = i;
    return r;
}
int64_t nv_array_index_of(NvArray *a, nv_word v) {
    int64_t tag = a->elem ? a->elem->tag : NV_INT;
    /* A string among strings, as in `tag ∈ NAMES`: most elements differ in length or in their first byte. */
    NvStr *want = tag == NV_REF ? NV_P(v) : NULL;
    if (want && ((NvHeader *)want)->type == &nv_type_str) {
        for (int64_t i = 0; i < a->len; i++) {
            NvStr *x = NV_P(a->data[i]);
            if (x == want) return i;
            if (!x || ((NvHeader *)x)->type != &nv_type_str) { if (nv_eq(a->data[i], v, a->elem)) return i; continue; }
            if (x->len == want->len && (x->len == 0 || (x->data[0] == want->data[0] && memcmp(x->data, want->data, (size_t)x->len) == 0))) return i;
        }
        return -1;
    }
    for (int64_t i = 0; i < a->len; i++) if (nv_eq(a->data[i], v, a->elem)) return i;
    return -1;
}
bool nv_array_contains(NvArray *a, nv_word v) { return nv_array_index_of(a, v) >= 0; }
static void sort_range(nv_word *d, nv_word *tmp, int64_t lo, int64_t hi, const NvDesc *e) {   /* stable merge sort */
    if (hi - lo < 2) return;
    int64_t mid = lo + (hi - lo) / 2;
    sort_range(d, tmp, lo, mid, e); sort_range(d, tmp, mid, hi, e);
    int64_t i = lo, j = mid, k = lo;
    while (i < mid && j < hi) tmp[k++] = nv_cmp(d[j], d[i], e) < 0 ? d[j++] : d[i++];
    while (i < mid) tmp[k++] = d[i++];
    while (j < hi) tmp[k++] = d[j++];
    for (k = lo; k < hi; k++) d[k] = tmp[k];
}
/* Sorting words that compare as signed integers (int, char, bool, enum): an in-place radix sort,
   most significant byte first (American flag sort). It allocates nothing. Equal words are
   indistinguishable, so that it is not stable cannot be observed. */
#define RADIX_KEY(v, shift) ((int)((((uint64_t)(v) ^ 0x8000000000000000ull) >> (shift)) & 255))
static void radix_sort(nv_word *d, int64_t n, int shift) {
    if (n < 48) {                                              /* insertion sort */
        for (int64_t i = 1; i < n; i++) {
            nv_word v = d[i]; int64_t j = i;
            while (j > 0 && d[j - 1] > v) { d[j] = d[j - 1]; j--; }
            d[j] = v;
        }
        return;
    }
    int64_t count[256] = {0}, head[256], tail[256];
    for (int64_t i = 0; i < n; i++) count[RADIX_KEY(d[i], shift)]++;
    int64_t at = 0;
    for (int b = 0; b < 256; b++) { head[b] = at; at += count[b]; tail[b] = at; }
    for (int b = 0; b < 256; b++) {                            /* move each word to its bucket */
        while (head[b] < tail[b]) {
            nv_word v = d[head[b]];
            int k;
            while ((k = RADIX_KEY(v, shift)) != b) { nv_word t = d[head[k]]; d[head[k]++] = v; v = t; }
            d[head[b]++] = v;
        }
    }
    if (shift == 0) return;
    for (int b = 0; b < 256; b++) if (count[b] > 1) radix_sort(d + tail[b] - count[b], count[b], shift - 8);
}
static void sort_words(nv_word *d, int64_t n) {
    uint64_t differ = 0;                                       /* the bits that are not the same in every word */
    for (int64_t i = 1; i < n; i++) differ |= (uint64_t)(d[i] ^ d[0]);
    if (!differ) return;
    int shift = 56;
    while (!(differ >> shift)) shift -= 8;                     /* start at the first byte that tells two words apart */
    radix_sort(d, n, shift);
}
void nv_array_sort_in_place(NvArray *a) {
    if (a->len < 2) return;
    int64_t tag = a->elem ? a->elem->tag : NV_INT;
    if (tag != NV_FLOAT && tag != NV_REF && tag != NV_STRUCT) { sort_words(a->data, a->len); return; }   /* as nv_cmp compares them */
    nv_word *tmp = nv_alloc(a->len * (int64_t)sizeof(nv_word));
    sort_range(a->data, tmp, 0, a->len, a->elem);
    nv_free(tmp);
}
NvArray *nv_array_sorted(NvArray *a) {
    NvArray *r = nv_array_copy(a);
    nv_array_sort_in_place(r);
    return r;
}
NvArray *nv_array_reversed(NvArray *a) {
    NvArray *r = nv_array_new(a->len, a->elem);
    for (int64_t i = a->len - 1; i >= 0; i--) r->data[r->len++] = a->data[i];
    return r;
}
NvStr *nv_array_join(NvArray *a, NvStr *sep) {
    Buf b = {0};
    for (int64_t i = 0; i < a->len; i++) { if (i) buf_s(&b, sep); str_into(&b, a->data[i], a->elem, false); }
    return buf_done(&b);
}
nv_word nv_array_pop(NvArray *a) { if (a->len == 0) nv_panic_c("pop from empty array (popLast() gives nil for one)"); return a->data[--a->len]; }
void nv_array_insert(NvArray *a, int64_t i, nv_word v) {
    if (i < 0 || i > a->len) bounds(i, a->len);
    array_reserve(a, a->len + 1);
    memmove(a->data + i + 1, a->data + i, (size_t)(a->len - i) * sizeof(nv_word));
    a->data[i] = v; a->len++;
}
nv_word nv_array_remove_at(NvArray *a, int64_t i) {
    if (i < 0 || i >= a->len) bounds(i, a->len);
    nv_word v = a->data[i];
    memmove(a->data + i, a->data + i + 1, (size_t)(a->len - i - 1) * sizeof(nv_word));
    a->len--; return v;
}
void nv_array_clear(NvArray *a) { a->len = 0; }

/* ── maps: insertion-ordered hash table ─────────────────────────────────── */

struct NvMap {
    NvHeader h;
    int64_t count;            /* live entries */
    int64_t used, cap;        /* entry slots used (including removed), capacity */
    nv_word *keys, *vals; bool *live;
    int64_t *hashes;          /* of each key: a probe compares these before it follows a key, and a rebuild hashes nothing */
    int64_t *index; int64_t nindex;   /* open addressing: entry number + 1, 0 = empty */
    const NvDesc *kd, *vd;
};

NvMap *nv_map_make(const NvDesc *key, const NvDesc *val) {
    NvMap *m = alloc_obj(&nv_type_map, sizeof(NvMap));
    m->kd = key ? key : &nv_desc_ref; m->vd = val ? val : &nv_desc_ref;
    return m;
}
static int64_t map_slot_h(NvMap *m, nv_word k, int64_t h, bool *found) {
    *found = false;
    if (!m->nindex) return -1;
    uint64_t mask = (uint64_t)m->nindex - 1, i = (uint64_t)h & mask;
    for (;;) {
        int64_t e = m->index[i];
        if (e == 0) return (int64_t)i;
        if (m->hashes[e - 1] == h && m->live[e - 1] && nv_eq(m->keys[e - 1], k, m->kd)) { *found = true; return (int64_t)i; }
        i = (i + 1) & mask;
    }
}
static int64_t map_slot(NvMap *m, nv_word k, bool *found) {
    *found = false;
    return m->nindex ? map_slot_h(m, k, nv_hash(k, m->kd), found) : -1;
}
static void map_put(NvMap *m, nv_word k, int64_t h, nv_word v);
static void map_rebuild(NvMap *m, int64_t ncap) {
    nv_word *ok = m->keys, *ov = m->vals; bool *ol = m->live; int64_t *oh = m->hashes; int64_t oused = m->used;
    m->cap = ncap; m->used = 0; m->count = 0;
    m->keys = nv_alloc(ncap * 8); m->vals = nv_alloc(ncap * 8); m->live = nv_alloc(ncap); m->hashes = nv_alloc_atomic(ncap * 8);
    nv_free(m->index);
    m->nindex = 8; while (m->nindex < ncap * 2) m->nindex *= 2;
    m->index = nv_alloc(m->nindex * 8);
    for (int64_t e = 0; e < oused; e++) if (ol[e]) map_put(m, ok[e], oh[e], ov[e]);
    nv_free(ok); nv_free(ov); nv_free(ol); nv_free(oh);
}
static void map_put(NvMap *m, nv_word k, int64_t h, nv_word v) {
    if (m->used == m->cap) map_rebuild(m, m->count * 2 < 8 ? 8 : m->count * 2);
    bool found; int64_t s = map_slot_h(m, k, h, &found);
    if (found) { m->vals[m->index[s] - 1] = v; return; }
    int64_t e = m->used++;
    m->keys[e] = k; m->vals[e] = v; m->live[e] = true; m->hashes[e] = h;
    m->index[s] = e + 1; m->count++;
}
void nv_map_set(NvMap *m, nv_word k, nv_word v) { map_put(m, k, nv_hash(k, m->kd), v); }
bool nv_map_find(NvMap *m, nv_word k, nv_word *out) {
    bool found; int64_t s = map_slot(m, k, &found);
    if (!found) return false;
    if (out) *out = m->vals[m->index[s] - 1];
    return true;
}
bool nv_map_has(NvMap *m, nv_word k) { return nv_map_find(m, k, NULL); }
/* Two maps are equal when they hold the same keys with equal values, in whatever order. */
static bool map_eq(NvMap *x, NvMap *y) {
    if (x->count != y->count) return false;
    for (int64_t i = 0; i < x->used; i++) {
        nv_word v;
        if (x->live[i] && !(nv_map_find(y, x->keys[i], &v) && nv_eq(x->vals[i], v, x->vd))) return false;
    }
    return true;
}
nv_word nv_map_get(NvMap *m, nv_word k) {
    nv_word v;
    if (!nv_map_find(m, k, &v)) { Buf b = {0}; buf_c(&b, "key not found: "); str_into(&b, k, m->kd, true); nv_panic(buf_done(&b)); }
    return v;
}
bool nv_map_remove(NvMap *m, nv_word k) {
    bool found; int64_t s = map_slot(m, k, &found);
    if (!found) return false;
    m->live[m->index[s] - 1] = false; m->count--;
    map_rebuild(m, m->cap);                  /* simple and correct; removal is rare */
    return true;
}
int64_t nv_map_len(NvMap *m) { return m ? m->count : 0; }
const NvDesc *nv_map_value_desc(NvMap *m) { return m->vd; }
NvArray *nv_map_keys(NvMap *m) {
    NvArray *a = nv_array_new(m->count, m->kd);
    for (int64_t e = 0; e < m->used; e++) if (m->live[e]) a->data[a->len++] = m->keys[e];
    return a;
}
NvArray *nv_map_values(NvMap *m) {
    NvArray *a = nv_array_new(m->count, m->vd);
    for (int64_t e = 0; e < m->used; e++) if (m->live[e]) a->data[a->len++] = m->vals[e];
    return a;
}

/* ── numbers ────────────────────────────────────────────────────────────── */

int64_t nv_ipow(int64_t base, int64_t exp) {
    if (exp < 0) nv_panic_c("negative exponent for integer power");
    int64_t r = 1;
    while (exp) { if (exp & 1) r *= base; base *= base; exp >>= 1; }
    return r;
}
/* What a program built with --checked calls when + - * or negation on an int does not fit. */
_Noreturn void nv_overflow(void) { nv_panic_c("integer overflow"); }
int64_t nv_ipow_checked(int64_t base, int64_t exp) {
    if (exp < 0) nv_panic_c("negative exponent for integer power");
    int64_t r = 1;
    for (;;) {
        if ((exp & 1) && __builtin_mul_overflow(r, base, &r)) nv_overflow();
        exp >>= 1;
        if (!exp) return r;
        if (__builtin_mul_overflow(base, base, &base)) nv_overflow();
    }
}
int64_t nv_idiv(int64_t a, int64_t b) {
    if (b == 0) nv_panic_c("integer division by zero");
    int64_t q = a / b;
    if ((a % b != 0) && ((a < 0) != (b < 0))) q--;
    return q;
}
int64_t nv_imod(int64_t a, int64_t b) {
    if (b == 0) nv_panic_c("integer modulo by zero");
    if (b == -1) return 0;
    int64_t r = a % b;                                  /* of the division that rounds down: the sign of b */
    return (r != 0 && ((r < 0) != (b < 0))) ? r + b : r;
}

/* ── output ─────────────────────────────────────────────────────────────── */

/* What is printed is in the C library's buffer, and nv_plat_out_written sees that it leaves the
 * process soon: a flush for each line was measured at 5 times the time into a pipe and 16 times
 * into a file, so it is by the clock and not by the line. */
void nv_print(NvStr *s)    { if (s) fwrite(s->data, 1, (size_t)s->len, stdout); nv_plat_out_written(); }
void nv_println(NvStr *s)  { if (s) fwrite(s->data, 1, (size_t)s->len, stdout); fputc('\n', stdout); nv_plat_out_written(); }
void nv_eprintln(NvStr *s) { fflush(stdout); if (s) fwrite(s->data, 1, (size_t)s->len, stderr); fputc('\n', stderr); }

/* ── the @extern boundary ───────────────────────────────────────────────── */

const char *nv_str_cstr(NvStr *s) { return s->data; }
/* The elements of an array, for C code that works on them in place. */
void *nv_array_raw(NvArray *a) { return a->data; }
const char *nv_opt_cstr(NvStr *s) { return s ? s->data : NULL; }
NvStr *nv_opt_str(const char *c) { return c ? nv_str_from_c(c) : NULL; }

/* ── checks for SIMD loads, stores and lane access ──────────────────────── */

void nv_array_check_span(NvArray *a, int64_t from, int64_t n) {
    if (from < 0 || from + n > a->len) {
        char b[96]; snprintf(b, sizeof b, "elements %" PRId64 " to %" PRId64 " are out of range for length %" PRId64, from, from + n - 1, a->len);
        nv_panic_c(b);
    }
}
void nv_check_index(int64_t i, int64_t n) {
    if (i < 0 || i >= n) { char b[80]; snprintf(b, sizeof b, "index %" PRId64 " is out of range for length %" PRId64, i, n); nv_panic_c(b); }
}
