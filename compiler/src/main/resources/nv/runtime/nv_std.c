/* nv_std.c — the parts of the runtime behind built-in methods: strings,
 * higher-order array operations, map helpers, program start-up and the test
 * runner. Portable C11; system access goes through nv_platform.h. */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <ctype.h>
#include <inttypes.h>
#include <math.h>
#include <setjmp.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ── start-up ───────────────────────────────────────────────────────────── */

static int    g_argc;
static char **g_argv;

void nv_rt_init(int argc, char **argv) { g_argc = argc; g_argv = argv; nv_plat_world_init(); nv_gc_start(); }
void nv_rt_exit(void) { fflush(stdout); nv_gc_report(); }
_Noreturn void nv_exit(int64_t code) { fflush(stdout); exit((int)code); }

NvArray *nv_args(void) {
    NvArray *a = nv_array_new(g_argc, &nv_desc_ref);
    for (int i = 1; i < g_argc; i++) nv_array_push(a, NV_W(nv_str_from_c(g_argv[i])));
    return a;
}

/* main() returned a Result: report an error and choose the exit code. */
int nv_main_result(void *r) {
    if (r && ((NvHeader *)r)->type == &nv_type_result && ((NvResult *)r)->is_err) {
        fflush(stdout);
        fprintf(stderr, "error: %s\n", nv_error_message(NV_P(((NvResult *)r)->value))->data);
        return 1;
    }
    return 0;
}

bool nv_any_is(void *obj, const NvDesc *d) {
    return obj && ((NvHeader *)obj)->type == &nv_type_box && ((NvBox *)obj)->desc->tag == d->tag;
}

/* An `any` as the array it is, where it is one that holds words (objects, strings, boxes); NULL for anything else. */
NvArray *nv_any_array(void *obj) {
    if (!obj || ((NvHeader *)obj)->type != &nv_type_array) return NULL;
    const NvDesc *e = ((NvArray *)obj)->elem;
    return e == &nv_desc_int || e == &nv_desc_float || e == &nv_desc_bool || e == &nv_desc_char ? NULL : (NvArray *)obj;
}

void nv_sleep_ms(int64_t ms) { nv_plat_sleep_ms(ms); }

/* ── characters (ASCII classes; Unicode case mapping is in std.unicode) ─── */

bool nv_char_is_digit(int64_t c) { return c >= '0' && c <= '9'; }
bool nv_char_is_letter(int64_t c) { return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || c >= 0x80; }
bool nv_char_is_space(int64_t c) { return c == ' ' || (c >= 9 && c <= 13) || c == 0x85 || c == 0xA0 || c == 0x2028 || c == 0x2029; }
bool nv_char_is_upper(int64_t c) { return (c >= 'A' && c <= 'Z') || (c >= 0xC0 && c <= 0xDE && c != 0xD7); }
bool nv_char_is_lower(int64_t c) { return (c >= 'a' && c <= 'z') || (c >= 0xDF && c <= 0xFF && c != 0xF7); }
int64_t nv_char_to_upper(int64_t c) {
    if (c >= 'a' && c <= 'z') return c - 32;
    if ((c >= 0xE0 && c <= 0xFE && c != 0xF7) || (c >= 0x430 && c <= 0x44F) || (c >= 0x3B1 && c <= 0x3C9 && c != 0x3C2)) return c - 32;
    if (c >= 0x450 && c <= 0x45F) return c - 80;
    return c;
}
int64_t nv_char_to_lower(int64_t c) {
    if (c >= 'A' && c <= 'Z') return c + 32;
    if ((c >= 0xC0 && c <= 0xDE && c != 0xD7) || (c >= 0x410 && c <= 0x42F) || (c >= 0x391 && c <= 0x3A9 && c != 0x3A2)) return c + 32;
    if (c >= 0x400 && c <= 0x40F) return c + 80;
    return c;
}

/* ── UTF-8 helpers ──────────────────────────────────────────────────────── */

static int64_t decode(const char *s, int64_t len, int64_t *i) {
    unsigned char c = (unsigned char)s[*i];
    int n = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
    int64_t cp = n == 1 ? c : c & (0xFF >> (n + 1));
    for (int k = 1; k < n && *i + k < len; k++) cp = (cp << 6) | ((unsigned char)s[*i + k] & 0x3F);
    *i += n;
    return cp;
}
static int encode(int64_t c, char *out) {
    NvStr *s = nv_char_to_str(c);
    memcpy(out, s->data, (size_t)s->len);
    return (int)s->len;
}
/* Byte offset of code point index cp (clamped to the string). */
static int64_t offset_of(NvStr *s, int64_t cp) {
    int64_t i = 0, n = 0;
    while (i < s->len && n < cp) { decode(s->data, s->len, &i); n++; }
    return i > s->len ? s->len : i;
}

/* ── strings ────────────────────────────────────────────────────────────── */

int64_t nv_str_byte_len(NvStr *s) { return s->len; }
bool    nv_str_is_empty(NvStr *s) { return s->len == 0; }

static NvStr *map_chars(NvStr *s, int64_t (*f)(int64_t)) {
    char *buf = nv_alloc(s->len * 2 + 4); int64_t n = 0, i = 0;
    while (i < s->len) n += encode(f(decode(s->data, s->len, &i)), buf + n);
    NvStr *r = nv_str_new(buf, n); nv_free(buf); return r;
}
NvStr *nv_str_to_upper(NvStr *s) { return map_chars(s, nv_char_to_upper); }
NvStr *nv_str_to_lower(NvStr *s) { return map_chars(s, nv_char_to_lower); }
NvStr *nv_str_capitalize(NvStr *s) {
    if (!s->len) return s;
    int64_t i = 0; int64_t c = decode(s->data, s->len, &i);
    return nv_str_concat(nv_char_to_str(nv_char_to_upper(c)), nv_str_new(s->data + i, s->len - i));
}

static bool is_ws(char c) { return c == ' ' || (c >= 9 && c <= 13); }
NvStr *nv_str_trim_start(NvStr *s) { int64_t a = 0; while (a < s->len && is_ws(s->data[a])) a++; return nv_str_new(s->data + a, s->len - a); }
NvStr *nv_str_trim_end(NvStr *s) { int64_t b = s->len; while (b > 0 && is_ws(s->data[b - 1])) b--; return nv_str_new(s->data, b); }
NvStr *nv_str_trim(NvStr *s) {
    int64_t a = 0, b = s->len;
    while (a < b && is_ws(s->data[a])) a++;
    while (b > a && is_ws(s->data[b - 1])) b--;
    return nv_str_new(s->data + a, b - a);
}

/* Byte offset of the first occurrence of needle at or after from, or -1. */
static int64_t find_bytes(NvStr *s, NvStr *needle, int64_t from) {
    if (needle->len == 0) return from <= s->len ? from : -1;
    for (int64_t i = from; i + needle->len <= s->len; i++)
        if (s->data[i] == needle->data[0] && memcmp(s->data + i, needle->data, (size_t)needle->len) == 0) return i;
    return -1;
}
static int64_t cp_index(NvStr *s, int64_t byte) {
    int64_t n = 0;
    for (int64_t i = 0; i < byte; i++) if (((unsigned char)s->data[i] & 0xC0) != 0x80) n++;
    return n;
}
bool nv_str_contains(NvStr *s, NvStr *n) { return find_bytes(s, n, 0) >= 0; }
bool nv_str_starts_with(NvStr *s, NvStr *p) { return p->len <= s->len && memcmp(s->data, p->data, (size_t)p->len) == 0; }
bool nv_str_ends_with(NvStr *s, NvStr *p) { return p->len <= s->len && memcmp(s->data + s->len - p->len, p->data, (size_t)p->len) == 0; }
/* The string without what it starts (ends) with, once; the string itself where it does not start (end) so. */
NvStr *nv_str_remove_prefix(NvStr *s, NvStr *p) { return p->len > 0 && nv_str_starts_with(s, p) ? nv_str_new(s->data + p->len, s->len - p->len) : s; }
NvStr *nv_str_remove_suffix(NvStr *s, NvStr *p) { return p->len > 0 && nv_str_ends_with(s, p) ? nv_str_new(s->data, s->len - p->len) : s; }
int64_t nv_str_index_of(NvStr *s, NvStr *n) { int64_t b = find_bytes(s, n, 0); return b < 0 ? -1 : cp_index(s, b); }
int64_t nv_str_last_index_of(NvStr *s, NvStr *n) {
    int64_t last = -1;
    for (int64_t b = find_bytes(s, n, 0); b >= 0; b = find_bytes(s, n, b + 1)) last = b;
    return last < 0 ? -1 : cp_index(s, last);
}
int64_t nv_str_count(NvStr *s, NvStr *n) {
    if (!n->len) return 0;
    int64_t c = 0;
    for (int64_t b = find_bytes(s, n, 0); b >= 0; b = find_bytes(s, n, b + n->len)) c++;
    return c;
}
NvStr *nv_str_slice(NvStr *s, int64_t from, int64_t to) {
    int64_t len = nv_str_len(s);
    if (from < 0) from += len;
    if (to < 0) to += len;
    if (from < 0) from = 0;
    if (to > len) to = len;
    if (to <= from) return nv_str_new("", 0);
    int64_t a = offset_of(s, from), b = offset_of(s, to);
    return nv_str_new(s->data + a, b - a);
}
int64_t nv_str_char_at(NvStr *s, int64_t i) {
    int64_t len = nv_str_len(s);
    if (i < 0 || i >= len) { char m[96]; snprintf(m, sizeof m, "string index %" PRId64 " out of bounds for length %" PRId64, i, len); nv_panic_c(m); }
    int64_t o = offset_of(s, i);
    return decode(s->data, s->len, &o);
}
/* ── scanning ───────────────────────────────────────────────────────────────
 * What a parser written in Nordvest reads text with (Scanner in std.string). A position is a
 * byte offset, so nothing here walks the string from its start: looking is one load, a search
 * is memchr (which the C library vectorises) and taking text out is one copy. Every set is of
 * ASCII characters; a byte of a longer character is in none of them, so a search never stops
 * inside a character. */
typedef struct { uint64_t bits[4]; } ScanSet;
static ScanSet scan_set(NvStr *set) {
    ScanSet b = {{0, 0, 0, 0}};
    for (int64_t i = 0; i < set->len; i++) { unsigned char c = (unsigned char)set->data[i]; b.bits[c >> 6] |= (uint64_t)1 << (c & 63); }
    return b;
}
static inline bool scan_in(const ScanSet *b, unsigned char c) { return (b->bits[c >> 6] >> (c & 63)) & 1; }
static inline int64_t scan_clamp(NvStr *s, int64_t at) { return at < 0 ? 0 : at > s->len ? s->len : at; }

/* The character at a position, or 0 at the end; *next is where the one after it starts. */
int64_t nv_scan_char(NvStr *s, int64_t at) {
    if (at < 0 || at >= s->len) return 0;
    unsigned char c = (unsigned char)s->data[at];
    if (c < 0x80) return c;
    int64_t i = at; return decode(s->data, s->len, &i);
}
int64_t nv_scan_after(NvStr *s, int64_t at) {
    if (at < 0) return 0;
    if (at >= s->len) return s->len;
    unsigned char c = (unsigned char)s->data[at];
    int64_t n = at + (c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4);
    return n > s->len ? s->len : n;
}
bool nv_scan_has(NvStr *s, int64_t at, NvStr *p) {
    return at >= 0 && p->len <= s->len - at && memcmp(s->data + at, p->data, (size_t)p->len) == 0;
}
/* Where needle next starts at or after a position, or -1. */
int64_t nv_scan_find(NvStr *s, int64_t at, NvStr *needle) {
    at = scan_clamp(s, at);
    if (needle->len == 0) return at;
    const char *p = s->data + at, *end = s->data + s->len;
    while (end - p >= needle->len) {
        p = memchr(p, needle->data[0], (size_t)(end - p - needle->len + 1));
        if (!p) return -1;
        if (memcmp(p, needle->data, (size_t)needle->len) == 0) return p - s->data;
        p++;
    }
    return -1;
}
/* The first position at or after one whose character is in the set (stop) or is not (span); the end if there is none. */
int64_t nv_scan_stop(NvStr *s, int64_t at, NvStr *set) {
    at = scan_clamp(s, at);
    if (set->len == 1) { const char *p = memchr(s->data + at, set->data[0], (size_t)(s->len - at)); return p ? p - s->data : s->len; }
    ScanSet b = scan_set(set);
    while (at < s->len && !scan_in(&b, (unsigned char)s->data[at])) at++;
    return at;
}
int64_t nv_scan_span(NvStr *s, int64_t at, NvStr *set) {
    at = scan_clamp(s, at);
    ScanSet b = scan_set(set);
    while (at < s->len && scan_in(&b, (unsigned char)s->data[at])) at++;
    return at;
}
/* Past the letters, digits and characters beyond ASCII, and those of the set: a name. */
int64_t nv_scan_word(NvStr *s, int64_t at, NvStr *extra) {
    at = scan_clamp(s, at);
    ScanSet b = scan_set(extra);
    for (; at < s->len; at++) {
        unsigned char c = (unsigned char)s->data[at];
        if (!((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9') || c >= 0x80 || scan_in(&b, c))) break;
    }
    return at;
}
int64_t nv_scan_space(NvStr *s, int64_t at) {
    at = scan_clamp(s, at);
    while (at < s->len && is_ws(s->data[at])) at++;
    return at;
}
NvStr *nv_scan_text(NvStr *s, int64_t from, int64_t to) {
    from = scan_clamp(s, from); to = scan_clamp(s, to);
    return to <= from ? nv_str_new("", 0) : nv_str_new(s->data + from, to - from);
}
/* True if the bytes are well-formed UTF-8: no stray or missing continuation byte, no overlong form, no surrogate, nothing past U+10FFFF. */
bool nv_scan_valid(NvStr *s) {
    const unsigned char *p = (const unsigned char *)s->data, *end = p + s->len;
    while (p < end) {
        unsigned char c = *p;
        if (c < 0x80) { p++; continue; }
        int n = c >= 0xC2 && c <= 0xDF ? 1 : (c & 0xF0) == 0xE0 ? 2 : c >= 0xF0 && c <= 0xF4 ? 3 : 0;
        if (!n || end - p <= n) return false;
        for (int k = 1; k <= n; k++) if ((p[k] & 0xC0) != 0x80) return false;
        if ((c == 0xE0 && p[1] < 0xA0) || (c == 0xED && p[1] > 0x9F) || (c == 0xF0 && p[1] < 0x90) || (c == 0xF4 && p[1] > 0x8F)) return false;
        p += n + 1;
    }
    return true;
}
/* The line of a position, counted from 1, and its column in characters. */
/* The line breaks in [from, to): a Scanner adds them to what it counted before, so asking for the line at each step of a
   long text costs one pass over it and not one pass each time. */
int64_t nv_scan_lines(NvStr *s, int64_t from, int64_t to) {
    from = scan_clamp(s, from);
    to = scan_clamp(s, to);
    int64_t n = 0;
    for (const char *p = s->data + from, *end = s->data + to; p < end && (p = memchr(p, '\n', (size_t)(end - p))) != NULL; p++) n++;
    return n;
}
int64_t nv_scan_column(NvStr *s, int64_t at) {
    at = scan_clamp(s, at);
    int64_t start = at;
    while (start > 0 && s->data[start - 1] != '\n') start--;
    int64_t n = 1;
    for (int64_t i = start; i < at; i++) if (((unsigned char)s->data[i] & 0xC0) != 0x80) n++;
    return n;
}

NvBox *nv_str_first(NvStr *s) { return s->len ? nv_box(nv_str_char_at(s, 0), &nv_desc_char) : NULL; }
NvBox *nv_str_last(NvStr *s)  { return s->len ? nv_box(nv_str_char_at(s, nv_str_len(s) - 1), &nv_desc_char) : NULL; }
NvArray *nv_str_chars(NvStr *s) {
    NvArray *a = nv_array_new(s->len, &nv_desc_char);
    for (int64_t i = 0; i < s->len; ) nv_array_push(a, decode(s->data, s->len, &i));
    return a;
}
NvArray *nv_str_bytes(NvStr *s) {
    NvArray *a = nv_array_new(s->len, &nv_desc_int);
    for (int64_t i = 0; i < s->len; i++) nv_array_push(a, (unsigned char)s->data[i]);
    return a;
}
NvArray *nv_str_split(NvStr *s, NvStr *sep) {
    NvArray *a = nv_array_new(4, &nv_desc_ref);
    if (sep->len == 0) {
        for (int64_t i = 0; i < s->len; ) { int64_t st = i; decode(s->data, s->len, &i); nv_array_push(a, NV_W(nv_str_new(s->data + st, i - st))); }
        return a;
    }
    int64_t start = 0;
    for (int64_t b = find_bytes(s, sep, 0); b >= 0; b = find_bytes(s, sep, start)) {
        nv_array_push(a, NV_W(nv_str_new(s->data + start, b - start)));
        start = b + sep->len;
    }
    nv_array_push(a, NV_W(nv_str_new(s->data + start, s->len - start)));
    return a;
}
NvArray *nv_str_lines(NvStr *s) {
    NvArray *a = nv_array_new(4, &nv_desc_ref);
    int64_t start = 0;
    for (int64_t i = 0; i <= s->len; i++) {
        if (i == s->len || s->data[i] == '\n') {
            if (i == s->len && start == i) break;
            int64_t end = i;
            if (end > start && s->data[end - 1] == '\r') end--;
            nv_array_push(a, NV_W(nv_str_new(s->data + start, end - start)));
            start = i + 1;
        }
    }
    return a;
}
NvStr *nv_str_replace(NvStr *s, NvStr *from, NvStr *to) {
    if (from->len == 0) return s;
    NvStr *out = nv_str_new("", 0);
    int64_t start = 0;
    for (int64_t b = find_bytes(s, from, 0); b >= 0; b = find_bytes(s, from, start)) {
        out = nv_str_concat(nv_str_concat(out, nv_str_new(s->data + start, b - start)), to);
        start = b + from->len;
    }
    return nv_str_concat(out, nv_str_new(s->data + start, s->len - start));
}
NvStr *nv_str_repeat(NvStr *s, int64_t n) {
    if (n <= 0 || s->len == 0) return nv_str_new("", 0);
    NvStr *r = nv_str_new(NULL, s->len * n);
    for (int64_t i = 0; i < n; i++) memcpy(r->data + i * s->len, s->data, (size_t)s->len);
    return r;
}
NvStr *nv_str_reverse(NvStr *s) {
    NvStr *r = nv_str_new(NULL, s->len);
    int64_t out = s->len;
    for (int64_t i = 0; i < s->len; ) { int64_t st = i; decode(s->data, s->len, &i); out -= i - st; memcpy(r->data + out, s->data + st, (size_t)(i - st)); }
    return r;
}
static NvStr *pad(NvStr *s, int64_t width, NvStr *fill, bool left) {
    int64_t len = nv_str_len(s);
    if (len >= width || fill->len == 0) return s;
    NvStr *p = nv_str_slice(nv_str_repeat(fill, width - len), 0, width - len);
    return left ? nv_str_concat(p, s) : nv_str_concat(s, p);
}
NvStr *nv_str_pad_left(NvStr *s, int64_t w, NvStr *f)  { return pad(s, w, f, true); }
NvStr *nv_str_pad_right(NvStr *s, int64_t w, NvStr *f) { return pad(s, w, f, false); }

/* nil for what is no integer, and for one that an int cannot hold: never the nearest one that it can. */
/* The whole number a text is, or null. `radix` 0 is as a program writes one: ten, or what `0x` and `0b`
   say. Any other radix takes its own digits (letters of either case from ten up), and in front of them
   the prefix that says that radix (`0x`, `0o`, `0b`) or none. */
static NvBox *whole_number(NvStr *s, int64_t radix) {
    NvStr *t = nv_str_trim(s);
    if (!t->len) return NULL;
    const char *p = t->data;
    int neg = *p == '-';
    const char *digits = (*p == '-' || *p == '+') ? p + 1 : p;
    int base = radix ? (int)radix : 10;
    int said = digits[0] != '0' ? 0 : (digits[1] | 32) == 'x' ? 16 : (digits[1] | 32) == 'b' ? 2 : (digits[1] | 32) == 'o' ? 8 : 0;
    /* `0b1` in radix 16 is three digits and no prefix; "0x" and "0o" are no digits of any radix. */
    if (said && (radix ? said == base && digits[2] : said != 8)) { base = said; digits += 2; }
    uint64_t v = 0, top = neg ? (uint64_t)1 << 63 : ((uint64_t)1 << 63) - 1;
    const char *q = digits;
    for (; *q; q++) {
        int d = *q >= '0' && *q <= '9' ? *q - '0' : *q >= 'a' && *q <= 'z' ? *q - 'a' + 10 : *q >= 'A' && *q <= 'Z' ? *q - 'A' + 10 : 99;
        if (d >= base || v > (top - (uint64_t)d) / (uint64_t)base) return NULL;
        v = v * (uint64_t)base + (uint64_t)d;
    }
    if (q == digits) return NULL;
    return nv_box(neg ? (int64_t)(0 - v) : (int64_t)v, &nv_desc_int);
}
NvBox *nv_str_to_int(NvStr *s) { return whole_number(s, 0); }
NvBox *nv_str_to_int_radix(NvStr *s, int64_t radix) {
    if (radix < 2 || radix > 36) nv_panic_c("toInt: a radix is from 2 to 36");
    return whole_number(s, radix);
}
/* A whole number in a radix, in lower case, with `-` in front of a negative one. */
/* n.remainder(d): what is left of the division that rounds towards zero, where `%` goes with the one that rounds down. */
int64_t nv_int_remainder(int64_t n, int64_t d) {
    if (d == 0) nv_panic_c("integer division by zero");
    return d == -1 ? 0 : n % d;
}

NvStr *nv_int_in_radix(int64_t n, int64_t radix) {
    if (radix < 2 || radix > 36) nv_panic_c("inRadix: a radix is from 2 to 36");
    char buf[66]; int at = 66;
    uint64_t v = n < 0 ? 0 - (uint64_t)n : (uint64_t)n;
    do { buf[--at] = "0123456789abcdefghijklmnopqrstuvwxyz"[v % (uint64_t)radix]; v /= (uint64_t)radix; } while (v);
    if (n < 0) buf[--at] = '-';
    return nv_str_new(buf + at, 66 - at);
}
NvBox *nv_str_to_float(NvStr *s) {
    NvStr *t = nv_str_trim(s);
    if (!t->len) return NULL;
    char *end; double v = strtod(t->data, &end);
    if (end == t->data || *end != 0) return NULL;
    return nv_box(nv_from_f(v), &nv_desc_float);
}

NvStr *nv_read_line(void) {
    fflush(stdout);
    size_t cap = 128, len = 0; char *buf = malloc(cap); int c;
    while ((c = fgetc(stdin)) != EOF && c != '\n') { if (len + 1 >= cap) buf = realloc(buf, cap *= 2); buf[len++] = (char)c; }
    if (c == EOF && len == 0) { free(buf); return NULL; }
    if (len && buf[len - 1] == '\r') len--;
    NvStr *s = nv_str_new(buf, (int64_t)len);
    free(buf);
    return s;
}
NvStr *nv_read_all(void) {
    size_t cap = 4096, len = 0, n; char *buf = malloc(cap);
    while ((n = fread(buf + len, 1, cap - len, stdin)) > 0) { len += n; if (len == cap) buf = realloc(buf, cap *= 2); }
    NvStr *s = nv_str_new(buf, (int64_t)len); free(buf); return s;
}

/* ── arrays: optional access and higher-order operations ────────────────── */

typedef nv_word (*Fn1)(void *, nv_word);
typedef nv_word (*Fn2)(void *, nv_word, nv_word);
#define CALL1(c, a)    (((Fn1)((NvClosure *)(c))->fn)((c), (a)))
#define CALL2(c, a, b) (((Fn2)((NvClosure *)(c))->fn)((c), (a), (b)))

void *nv_array_first(NvArray *a) { return a->len ? nv_some(a->data[0], a->elem) : NULL; }
void *nv_array_last(NvArray *a)  { return a->len ? nv_some(a->data[a->len - 1], a->elem) : NULL; }
/* The last element taken off, or nil for an array that has none: `popLast`, beside `pop`, which panics. */
void *nv_array_pop_last(NvArray *a) { if (!a->len) return NULL; nv_word v = nv_array_pop(a); return nv_some(v, a->elem); }
void *nv_array_at(NvArray *a, int64_t i) { return i >= 0 && i < a->len ? nv_some(a->data[i], a->elem) : NULL; }
bool nv_array_remove(NvArray *a, nv_word v) { int64_t i = nv_array_index_of(a, v); if (i < 0) return false; nv_array_remove_at(a, i); return true; }

NvArray *nv_array_map(NvArray *a, void *f, const NvDesc *d) {
    NvArray *r = nv_array_new(a->len, d);
    for (int64_t i = 0; i < a->len; i++) nv_array_push(r, CALL1(f, a->data[i]));
    return r;
}
NvArray *nv_array_flat_map(NvArray *a, void *f, const NvDesc *d) {
    NvArray *r = nv_array_new(a->len, d);
    for (int64_t i = 0; i < a->len; i++) { NvArray *x = NV_P(CALL1(f, a->data[i])); for (int64_t j = 0; j < x->len; j++) nv_array_push(r, x->data[j]); }
    return r;
}
NvArray *nv_array_filter(NvArray *a, void *f) {
    NvArray *r = nv_array_new(0, a->elem);
    for (int64_t i = 0; i < a->len; i++) if (CALL1(f, a->data[i]) & 1) nv_array_push(r, a->data[i]);
    return r;
}
void nv_array_each(NvArray *a, void *f) { for (int64_t i = 0; i < a->len; i++) CALL1(f, a->data[i]); }
nv_word nv_array_reduce(NvArray *a, nv_word init, void *f) { for (int64_t i = 0; i < a->len; i++) init = CALL2(f, init, a->data[i]); return init; }
bool nv_array_any(NvArray *a, void *f) { for (int64_t i = 0; i < a->len; i++) if (CALL1(f, a->data[i]) & 1) return true; return false; }
bool nv_array_all(NvArray *a, void *f) { for (int64_t i = 0; i < a->len; i++) if (!(CALL1(f, a->data[i]) & 1)) return false; return true; }
bool nv_array_any_true(NvArray *a) { for (int64_t i = 0; i < a->len; i++) if (a->data[i] & 1) return true; return false; }
bool nv_array_all_true(NvArray *a) { for (int64_t i = 0; i < a->len; i++) if (!(a->data[i] & 1)) return false; return true; }
int64_t nv_array_count_where(NvArray *a, void *f) { int64_t n = 0; for (int64_t i = 0; i < a->len; i++) if (CALL1(f, a->data[i]) & 1) n++; return n; }
int64_t nv_array_find_index(NvArray *a, void *f) { for (int64_t i = 0; i < a->len; i++) if (CALL1(f, a->data[i]) & 1) return i; return -1; }
void *nv_array_find(NvArray *a, void *f) { int64_t i = nv_array_find_index(a, f); return i < 0 ? NULL : nv_some(a->data[i], a->elem); }

nv_word nv_array_sum(NvArray *a) {
    if (a->elem->tag == NV_FLOAT) { double s = 0; for (int64_t i = 0; i < a->len; i++) s += nv_to_f(a->data[i]); return nv_from_f(s); }
    int64_t s = 0; for (int64_t i = 0; i < a->len; i++) s += a->data[i]; return s;
}
nv_word nv_array_product(NvArray *a) {
    if (a->elem->tag == NV_FLOAT) { double s = 1; for (int64_t i = 0; i < a->len; i++) s *= nv_to_f(a->data[i]); return nv_from_f(s); }
    int64_t s = 1; for (int64_t i = 0; i < a->len; i++) s *= a->data[i]; return s;
}
double nv_array_mean(NvArray *a) {
    if (!a->len) return 0.0 / 0.0;
    double s = 0;
    for (int64_t i = 0; i < a->len; i++) s += a->elem->tag == NV_FLOAT ? nv_to_f(a->data[i]) : (double)a->data[i];
    return s / (double)a->len;
}
static nv_word extreme(NvArray *a, int sign, const char *what) {
    if (!a->len) { char m[64]; snprintf(m, sizeof m, "%s of an empty array", what); nv_panic_c(m); }
    nv_word best = a->data[0];
    for (int64_t i = 1; i < a->len; i++) if (nv_cmp(a->data[i], best, a->elem) * sign > 0) best = a->data[i];
    return best;
}
nv_word nv_array_min(NvArray *a) { return extreme(a, -1, "min"); }
nv_word nv_array_max(NvArray *a) { return extreme(a, 1, "max"); }

static void sort_with(nv_word *d, nv_word *tmp, int64_t lo, int64_t hi, void *less) {
    if (hi - lo < 2) return;
    int64_t mid = lo + (hi - lo) / 2;
    sort_with(d, tmp, lo, mid, less); sort_with(d, tmp, mid, hi, less);
    int64_t i = lo, j = mid, k = lo;
    while (i < mid && j < hi) tmp[k++] = (CALL2(less, d[j], d[i]) & 1) ? d[j++] : d[i++];
    while (i < mid) tmp[k++] = d[i++];
    while (j < hi) tmp[k++] = d[j++];
    for (k = lo; k < hi; k++) d[k] = tmp[k];
}
NvArray *nv_array_sorted_with(NvArray *a, void *less) {
    NvArray *r = nv_array_copy(a);
    if (r->len > 1) { nv_word *tmp = nv_alloc(r->len * 8); sort_with(r->data, tmp, 0, r->len, less); nv_free(tmp); }
    return r;
}
NvArray *nv_array_sorted_by(NvArray *a, void *key, const NvDesc *kd) {
    int64_t n = a->len;
    NvArray *keys = nv_array_map(a, key, kd);
    int64_t *idx = nv_alloc(n * 8), *tmp = nv_alloc(n * 8);
    for (int64_t i = 0; i < n; i++) idx[i] = i;
    for (int64_t width = 1; width < n; width *= 2) {          /* bottom-up stable merge sort on indices */
        for (int64_t lo = 0; lo < n; lo += 2 * width) {
            int64_t mid = lo + width < n ? lo + width : n, hi = lo + 2 * width < n ? lo + 2 * width : n;
            int64_t i = lo, j = mid, k = lo;
            while (i < mid && j < hi) tmp[k++] = nv_cmp(keys->data[idx[j]], keys->data[idx[i]], kd) < 0 ? idx[j++] : idx[i++];
            while (i < mid) tmp[k++] = idx[i++];
            while (j < hi) tmp[k++] = idx[j++];
        }
        memcpy(idx, tmp, (size_t)n * 8);
    }
    NvArray *r = nv_array_new(n, a->elem);
    for (int64_t i = 0; i < n; i++) nv_array_push(r, a->data[idx[i]]);
    nv_free(idx); nv_free(tmp);
    return r;
}
void nv_array_push_all(NvArray *a, NvArray *b) {
    int64_t n = b->len;                                       /* b may be a itself */
    for (int64_t i = 0; i < n; i++) nv_array_push(a, b->data[i]);
}
NvArray *nv_array_chunked(NvArray *a, int64_t size) {
    if (size < 1) nv_panic_c("chunked needs a size of at least 1");
    NvArray *r = nv_array_new(a->len / size + 1, &nv_desc_ref);
    for (int64_t i = 0; i < a->len; i += size) {
        NvArray *c = nv_array_new(size, a->elem);
        for (int64_t j = i; j < i + size && j < a->len; j++) nv_array_push(c, a->data[j]);
        nv_array_push(r, NV_W(c));
    }
    return r;
}
/* The elements by the key f gives each, in the order the keys first appear and, under a key, the order of the array. */
NvMap *nv_array_group_by(NvArray *a, void *f, const NvDesc *kd, const NvDesc *vd) {
    NvMap *m = nv_map_make(kd, vd);
    for (int64_t i = 0; i < a->len; i++) {
        nv_word k = CALL1(f, a->data[i]), g;
        if (!nv_map_find(m, k, &g)) { g = NV_W(nv_array_new(0, a->elem)); nv_map_set(m, k, g); }
        nv_array_push(NV_P(g), a->data[i]);
    }
    return m;
}
/* The element whose key is smallest (sign -1) or largest (sign 1); the first of several. */
void *nv_array_extreme_by(NvArray *a, void *f, const NvDesc *kd, int64_t sign) {
    if (a->len == 0) return NULL;
    int64_t at = 0;
    nv_word best = CALL1(f, a->data[0]);
    for (int64_t i = 1; i < a->len; i++) {
        nv_word k = CALL1(f, a->data[i]);
        if (nv_cmp(k, best, kd) * sign > 0) { best = k; at = i; }
    }
    return nv_some(a->data[at], a->elem);
}
NvArray *nv_array_distinct(NvArray *a) {
    NvArray *r = nv_array_new(0, a->elem);
    NvMap *seen = nv_map_make(a->elem, &nv_desc_bool);
    for (int64_t i = 0; i < a->len; i++) if (!nv_map_has(seen, a->data[i])) { nv_map_set(seen, a->data[i], 1); nv_array_push(r, a->data[i]); }
    return r;
}
static NvTuple *pair(nv_word a, const NvDesc *da, nv_word b, const NvDesc *db) {
    const NvDesc **descs = nv_alloc(16); descs[0] = da; descs[1] = db;
    NvTuple *t = nv_tuple_new(2, descs); t->items[0] = a; t->items[1] = b; return t;
}
NvArray *nv_array_zip(NvArray *a, NvArray *b) {
    int64_t n = a->len < b->len ? a->len : b->len;
    NvArray *r = nv_array_new(n, &nv_desc_ref);
    for (int64_t i = 0; i < n; i++) nv_array_push(r, NV_W(pair(a->data[i], a->elem, b->data[i], b->elem)));
    return r;
}
NvArray *nv_array_enumerate(NvArray *a) {
    NvArray *r = nv_array_new(a->len, &nv_desc_ref);
    for (int64_t i = 0; i < a->len; i++) nv_array_push(r, NV_W(pair(i, &nv_desc_int, a->data[i], a->elem)));
    return r;
}

/* ── maps ───────────────────────────────────────────────────────────────── */

bool nv_map_lookup_into(NvMap *m, nv_word k, nv_word *out) { return nv_map_find(m, k, out); }
void *nv_map_lookup(NvMap *m, nv_word k) {
    nv_word v;
    if (!nv_map_find(m, k, &v)) return NULL;
    return nv_some(v, nv_map_value_desc(m));
}
nv_word nv_map_get_or(NvMap *m, nv_word k, nv_word d) { nv_word v; return nv_map_find(m, k, &v) ? v : d; }
NvArray *nv_map_entries(NvMap *m) {
    NvArray *ks = nv_map_keys(m), *vs = nv_map_values(m);
    return nv_array_zip(ks, vs);
}
void nv_map_set_all(NvMap *m, NvMap *other) {
    NvArray *ks = nv_map_keys(other), *vs = nv_map_values(other);
    for (int64_t i = 0; i < ks->len; i++) nv_map_set(m, ks->data[i], vs->data[i]);
}
NvMap *nv_map_copy(NvMap *m, const NvDesc *kd, const NvDesc *vd) { NvMap *r = nv_map_make(kd, vd); nv_map_set_all(r, m); return r; }
NvMap *nv_map_map_values(NvMap *m, void *f, const NvDesc *kd, const NvDesc *vd) {
    NvMap *r = nv_map_make(kd, vd);
    NvArray *ks = nv_map_keys(m), *vs = nv_map_values(m);
    for (int64_t i = 0; i < ks->len; i++) nv_map_set(r, ks->data[i], CALL1(f, vs->data[i]));
    return r;
}
void nv_map_each(NvMap *m, void *f) {
    NvArray *ks = nv_map_keys(m), *vs = nv_map_values(m);
    for (int64_t i = 0; i < ks->len; i++) CALL2(f, ks->data[i], vs->data[i]);
}

/* ── test runner (TAP) ──────────────────────────────────────────────────── */

static _Thread_local jmp_buf *t_test_jmp;
static _Thread_local char     t_test_msg[512];
static int64_t g_test_no, g_test_failed;

/* State of the generator behind arbitrary values. Every test starts from the same seed, so a
 * failure repeats and adding a test does not change the values another one sees. */
#define NV_GEN_SEED 0x9E3779B97F4A7C15ULL
static _Thread_local uint64_t t_gen_state = NV_GEN_SEED;

/* Called by nv_panic: inside a test, a panic fails the test instead of ending the process. */
bool nv_test_intercept(const char *msg) {
    if (!t_test_jmp) return false;
    snprintf(t_test_msg, sizeof t_test_msg, "%s", msg);
    longjmp(*t_test_jmp, 1);
}
/* Ends the running test and reports it as skipped. Outside a test it does nothing. */
void nv_test_skip(NvStr *reason) {
    if (!t_test_jmp) return;
    snprintf(t_test_msg, sizeof t_test_msg, "%s", reason->data);
    longjmp(*t_test_jmp, 2);
}
void nv_test_begin(int64_t count) { printf("TAP version 13\n1..%" PRId64 "\n", count); g_test_no = 0; g_test_failed = 0; }
void nv_test_run(NvStr *name, void *thunk) {
    jmp_buf jb;
    NvFrame *volatile frame = nv_trace_top;     /* a panic leaves the frames of what it cut short */
    g_test_no++;
    t_gen_state = NV_GEN_SEED;
    t_test_jmp = &jb;
    int how = setjmp(jb);
    nv_trace_top = frame;
    if (how == 0) {
        ((nv_word (*)(void *))thunk)(NULL);
        t_test_jmp = NULL;
        printf("ok %" PRId64 " - %s\n", g_test_no, name->data);
    } else if (how == 2) {
        t_test_jmp = NULL;
        printf("ok %" PRId64 " - %s # SKIP %s\n", g_test_no, name->data, t_test_msg);
    } else {
        t_test_jmp = NULL;
        g_test_failed++;
        printf("not ok %" PRId64 " - %s\n  ---\n  message: \"%s\"\n  ...\n", g_test_no, name->data, t_test_msg);
    }
    fflush(stdout);
}
int nv_test_finish(void) {
    printf("# %" PRId64 " passed, %" PRId64 " failed\n", g_test_no - g_test_failed, g_test_failed);
    fflush(stdout);
    return g_test_failed ? 1 : 0;
}

/* ── caught panics ──────────────────────────────────────────────────────── */

typedef nv_word (*Fn0)(void *);
#define CALL0(c) (((Fn0)((NvClosure *)(c))->fn)((c)))

/* Calls a closure of no arguments (nargs 0) or one. Returns false if it panicked, with the
 * message in t_test_msg. A skip belongs to the test that is running and is passed on to it. */
static bool call_caught(void *f, int nargs, nv_word arg, nv_word *out) {
    jmp_buf jb;
    jmp_buf *volatile outer = t_test_jmp;
    NvFrame *volatile frame = nv_trace_top;
    t_test_jmp = &jb;
    int how = setjmp(jb);
    nv_trace_top = frame;
    if (how == 0) {
        nv_word r = nargs ? CALL1(f, arg) : CALL0(f);
        t_test_jmp = outer;
        if (out) *out = r;
        return true;
    }
    t_test_jmp = outer;
    if (how == 2 && outer) longjmp(*outer, 2);
    return false;
}

/* std.test panicMessage: what the body panicked with, or nil if it returned. */
NvStr *nv_panic_message(void *body) {
    if (call_caught(body, 0, 0, NULL)) return NULL;
    return nv_str_from_c(t_test_msg);
}

/* ── arbitrary values and claims ────────────────────────────────────────── */

/* How to make values of one type and how to make a value smaller. The compiler builds the
 * tree from the type argument of arbitrary<T>(). */
enum { G_INT = 0, G_FLOAT = 1, G_BOOL = 2, G_CHAR = 3, G_STR = 4, G_ENUM = 5, G_ARRAY = 6, G_NULLABLE = 7, G_TUPLE = 8 };
typedef struct NvGen { int64_t kind; const NvDesc *desc; int64_t n; struct NvGen **parts; const NvDesc **descs; } NvGen;

/* Kinds 9 and 10 are int and float with the edges among them (`edges: true`): [n] says so. */
NvGen *nv_gen(int64_t kind, const NvDesc *desc) {
    NvGen *g = nv_alloc(sizeof(NvGen));
    g->kind = kind == 9 ? G_INT : kind == 10 ? G_FLOAT : kind; g->desc = desc; g->n = kind == 9 || kind == 10;
    return g;
}
NvGen *nv_gen_of(int64_t kind, int64_t n) {
    NvGen *g = nv_gen(kind, kind == G_NULLABLE ? &nv_desc_opt : &nv_desc_ref);
    g->n = n;
    g->parts = nv_alloc(n * (int64_t)sizeof(NvGen *));
    g->descs = nv_alloc(n * (int64_t)sizeof(NvDesc *));
    return g;
}
NvGen *nv_gen_part(NvGen *g, int64_t i, NvGen *part) { g->parts[i] = part; g->descs[i] = part->desc; return g; }

void nv_arbitrary_seed(int64_t seed) { t_gen_state = (uint64_t)seed; }

static uint64_t gen_next(void) {                    /* splitmix64 */
    uint64_t z = (t_gen_state += 0x9E3779B97F4A7C15ULL);
    z = (z ^ (z >> 30)) * 0xBF58476D1CE4E5B9ULL;
    z = (z ^ (z >> 27)) * 0x94D049BB133111EBULL;
    return z ^ (z >> 31);
}
/* An int in [lo, hi]. */
static int64_t gen_range(int64_t lo, int64_t hi) { return hi <= lo ? lo : lo + (int64_t)(gen_next() % (uint64_t)(hi - lo + 1)); }

/* Characters strings and chars are drawn from: mostly ASCII, some of two and three bytes. */
static const int64_t GEN_CHARS[] = {
    'a', 'b', 'c', 'x', 'y', 'z', 'A', 'Z', '0', '9', ' ', '_', '-', '.', ',', '/', '\n', '\t', '"', '\\',
    0xE9 /* é */, 0xDF /* ß */, 0x3BB /* λ */, 0x2211 /* ∑ */, 0x2192 /* → */, 0x65E5 /* 日 */,
};
#define GEN_NCHARS ((int64_t)(sizeof GEN_CHARS / sizeof GEN_CHARS[0]))

static NvStr *str_of_chars(const int64_t *cs, int64_t n) {
    NvStr *s = nv_str_new("", 0);
    for (int64_t i = 0; i < n; i++) s = nv_str_concat(s, nv_char_to_str(cs[i]));
    return s;
}
static int64_t *chars_of_str(NvStr *s, int64_t *n) {
    int64_t *cs = nv_alloc((s->len + 1) * (int64_t)sizeof(int64_t));
    int64_t k = 0;
    for (int64_t i = 0; i < s->len; ) {
        unsigned char b = (unsigned char)s->data[i];
        int w = b < 0x80 ? 1 : b < 0xE0 ? 2 : b < 0xF0 ? 3 : 4;
        int64_t c = w == 1 ? b : b & (0xFF >> (w + 1));
        for (int j = 1; j < w && i + j < s->len; j++) c = (c << 6) | ((unsigned char)s->data[i + j] & 0x3F);
        cs[k++] = c;
        i += w;
    }
    *n = k;
    return cs;
}

/* Where arithmetic goes wrong: the ends of int, and the widths a value is often cut to. Where they are
 * asked for, one case in sixteen is one of these once the small values have had their turn. */
static const int64_t GEN_EDGES[] = {
    INT64_MAX, INT64_MIN, INT64_MAX - 1, INT64_MIN + 1, 2147483647LL, -2147483648LL, 2147483648LL, 4294967296LL,
    9007199254740992LL, 255, 256, 65535, 65536,
};
/* The far ends of float: large, small, and where a whole number no longer has a neighbour. No NaN and no
 * infinity: nothing a program computes with equals them, and a claim would have to except them every time. */
static const double GEN_FAR[] = { 1e300, -1e300, 1e-300, -1e-300, 9007199254740992.0, 0.1, -0.0 };
enum { GEN_SMALL_FIRST = 24 };

/* Values grow with [size]: the first cases are zero, empty and nil, later ones larger. */
static nv_word gen_value(const NvGen *g, int64_t size) {
    switch (g->kind) {
        case G_INT:
            if (g->n && size >= GEN_SMALL_FIRST && gen_range(0, 15) == 0) return GEN_EDGES[gen_range(0, (int64_t)(sizeof GEN_EDGES / sizeof GEN_EDGES[0]) - 1)];
            return gen_range(-size, size);
        case G_FLOAT:
            if (g->n && size >= GEN_SMALL_FIRST && gen_range(0, 15) == 0) return nv_from_f(GEN_FAR[gen_range(0, (int64_t)(sizeof GEN_FAR / sizeof GEN_FAR[0]) - 1)]);
            return nv_from_f((double)gen_range(-size * 8, size * 8) / 8.0);   /* eighths: exact, and short to print */
        case G_BOOL:  return (nv_word)(gen_next() & 1);
        case G_CHAR:  return GEN_CHARS[gen_range(0, size < GEN_NCHARS ? size : GEN_NCHARS - 1)];
        case G_ENUM:  return gen_range(0, (g->desc->count < size + 1 ? g->desc->count : size + 1) - 1);
        case G_STR: {
            int64_t n = gen_range(0, size < 24 ? size : 24);
            int64_t *cs = nv_alloc((n + 1) * (int64_t)sizeof(int64_t));
            for (int64_t i = 0; i < n; i++) cs[i] = GEN_CHARS[gen_range(0, GEN_NCHARS - 1)];
            return NV_W(str_of_chars(cs, n));
        }
        case G_ARRAY: {
            int64_t n = gen_range(0, size < 32 ? size : 32);
            NvArray *a = nv_array_new(n, g->descs[0]);
            for (int64_t i = 0; i < n; i++) nv_array_push(a, gen_value(g->parts[0], size));
            return NV_W(a);
        }
        case G_NULLABLE:
            if (size == 0 || gen_range(0, 4) == 0) return 0;
            return NV_W(nv_some(gen_value(g->parts[0], size), g->descs[0]));
        case G_TUPLE: {
            NvTuple *t = nv_tuple_new(g->n, g->descs);
            for (int64_t i = 0; i < g->n; i++) t->items[i] = gen_value(g->parts[i], size);
            return NV_W(t);
        }
    }
    return 0;
}
static int64_t gen_size(int64_t i) { return i < 100 ? i : 100; }

/* arbitrary<T>(count): the values a claim over it would be tried on, as an array. */
NvArray *nv_arbitrary(NvGen *g, int64_t count) {
    NvArray *a = nv_array_new(count, g->desc);
    for (int64_t i = 0; i < count; i++) nv_array_push(a, gen_value(g, gen_size(i)));
    return a;
}

static NvArray *array_without(NvArray *a, int64_t from, int64_t to) {     /* drops [from, to[ */
    NvArray *r = nv_array_new(a->len, a->elem);
    for (int64_t i = 0; i < a->len; i++) if (i < from || i >= to) nv_array_push(r, a->data[i]);
    return r;
}
static NvStr *str_without(const int64_t *cs, int64_t n, int64_t from, int64_t to) {
    int64_t *r = nv_alloc((n + 1) * (int64_t)sizeof(int64_t));
    int64_t k = 0;
    for (int64_t i = 0; i < n; i++) if (i < from || i >= to) r[k++] = cs[i];
    return str_of_chars(r, k);
}

/* Appends to [out] the values to try in place of [v], simplest first. Each is smaller than [v]
 * in a sense that cannot go on for ever: closer to zero, shorter, or made of smaller parts. */
static void gen_shrinks(const NvGen *g, nv_word v, NvArray *out) {
    enum { WIDE = 64 };                     /* positions tried one by one in a long array or string */
    switch (g->kind) {
        case G_INT:
            if (v == 0) break;
            nv_array_push(out, 0);
            if (v < 0 && v != INT64_MIN) nv_array_push(out, -v);
            if (v / 2 != 0) nv_array_push(out, v / 2);
            if (v > 1 || v < -1) nv_array_push(out, v > 0 ? v - 1 : v + 1);
            break;
        case G_FLOAT: {
            double d = nv_to_f(v);
            if (d == 0.0 || d != d) break;
            nv_array_push(out, nv_from_f(0.0));
            if (d < 0) nv_array_push(out, nv_from_f(-d));
            if (trunc(d) != d) nv_array_push(out, nv_from_f(trunc(d)));
            else if (fabs(d) > 1) { nv_array_push(out, nv_from_f(trunc(d / 2))); nv_array_push(out, nv_from_f(d > 0 ? d - 1 : d + 1)); }
            break;
        }
        case G_BOOL: if (v) nv_array_push(out, 0); break;
        case G_CHAR: if (v != 'a') nv_array_push(out, 'a'); break;
        case G_ENUM: if (v) { nv_array_push(out, 0); if (v > 1) nv_array_push(out, v - 1); } break;
        case G_STR: {
            int64_t n; int64_t *cs = chars_of_str(NV_P(v), &n);
            if (n == 0) break;
            nv_array_push(out, NV_W(nv_str_new("", 0)));
            if (n > 1) { nv_array_push(out, NV_W(str_without(cs, n, n / 2, n))); nv_array_push(out, NV_W(str_without(cs, n, 0, n / 2))); }
            for (int64_t i = 0; i < n && i < WIDE; i++) nv_array_push(out, NV_W(str_without(cs, n, i, i + 1)));
            for (int64_t i = 0; i < n && i < WIDE; i++) if (cs[i] != 'a') {
                int64_t was = cs[i]; cs[i] = 'a';
                nv_array_push(out, NV_W(str_of_chars(cs, n)));
                cs[i] = was;
            }
            break;
        }
        case G_ARRAY: {
            NvArray *a = NV_P(v);
            if (a->len == 0) break;
            nv_array_push(out, NV_W(nv_array_new(0, a->elem)));
            if (a->len > 1) { nv_array_push(out, NV_W(array_without(a, a->len / 2, a->len))); nv_array_push(out, NV_W(array_without(a, 0, a->len / 2))); }
            for (int64_t i = 0; i < a->len && i < WIDE; i++) nv_array_push(out, NV_W(array_without(a, i, i + 1)));
            for (int64_t i = 0; i < a->len && i < WIDE; i++) {
                NvArray *smaller = nv_array_new(0, g->descs[0]);
                gen_shrinks(g->parts[0], a->data[i], smaller);
                for (int64_t k = 0; k < smaller->len; k++) { NvArray *c = nv_array_copy(a); c->data[i] = smaller->data[k]; nv_array_push(out, NV_W(c)); }
            }
            break;
        }
        case G_NULLABLE: {
            if (!v) break;
            nv_array_push(out, 0);
            NvArray *smaller = nv_array_new(0, g->descs[0]);
            gen_shrinks(g->parts[0], nv_opt_value(NV_P(v), g->descs[0]), smaller);
            for (int64_t k = 0; k < smaller->len; k++) nv_array_push(out, NV_W(nv_some(smaller->data[k], g->descs[0])));
            break;
        }
        case G_TUPLE: {
            NvTuple *t = NV_P(v);
            for (int64_t i = 0; i < g->n; i++) {
                NvArray *smaller = nv_array_new(0, g->descs[i]);
                gen_shrinks(g->parts[i], t->items[i], smaller);
                for (int64_t k = 0; k < smaller->len; k++) {
                    NvTuple *c = nv_tuple_new(g->n, g->descs);
                    memcpy(c->items, t->items, (size_t)g->n * sizeof(nv_word));
                    c->items[i] = smaller->data[k];
                    nv_array_push(out, NV_W(c));
                }
            }
            break;
        }
    }
}

/* True if the condition is false for [v] or panics on it; *panicked says which. */
static bool claim_fails(void *holds, nv_word v, bool *panicked) {
    nv_word r = 0;
    *panicked = !call_caught(holds, 1, v, &r);
    return *panicked || !(r & 1);
}

static NvStr *claim_show(const NvGen *g, nv_word v) {
    NvStr *s = nv_to_str(v, g->desc);
    if (g->kind == G_STR)  return nv_str_concat(nv_str_concat(nv_str_from_c("\""), s), nv_str_from_c("\""));
    if (g->kind == G_CHAR) return nv_str_concat(nv_str_concat(nv_str_from_c("'"), s), nv_str_from_c("'"));
    return s;
}

/* `∀ name ∈ arbitrary<T>(count): condition` as a statement. Tries [count] values; on the first
 * for which the condition is false or panics, looks for a simpler one that also fails, then
 * panics with it. [text] is the claim as written. */
void nv_claim(NvGen *g, int64_t count, void *holds, NvStr *text, NvStr *name) {
    for (int64_t i = 0; i < count; i++) {
        nv_word v = gen_value(g, gen_size(i));
        bool panicked;
        if (!claim_fails(holds, v, &panicked)) continue;
        int64_t budget = 2000;              /* evaluations of the condition spent on shrinking */
        for (bool moved = true; moved; ) {
            moved = false;
            NvArray *smaller = nv_array_new(0, g->desc);
            gen_shrinks(g, v, smaller);
            for (int64_t k = 0; k < smaller->len && budget > 0; k++, budget--) {
                if (claim_fails(holds, smaller->data[k], &panicked)) { v = smaller->data[k]; moved = true; break; }
            }
        }
        claim_fails(holds, v, &panicked);   /* for the message of the value reported */
        NvStr *m = nv_str_concat(text, nv_str_from_c(" fails for "));
        m = nv_str_concat(nv_str_concat(m, name), nv_str_from_c(" = "));
        m = nv_str_concat(m, claim_show(g, v));
        if (panicked) m = nv_str_concat(nv_str_concat(m, nv_str_from_c(": ")), nv_str_from_c(t_test_msg));
        nv_panic(m);
    }
}
