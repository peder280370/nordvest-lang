/*
 * std.unicode: normalisation (UAX #15), extended grapheme clusters (UAX #29), general categories and case
 * folding, over the tables of nv_unicode_tables.h, which tests/unicode/tables.py writes from the Unicode
 * Character Database.
 *
 * A text is read as UTF-8. A byte that is no part of a code point is read as U+FFFD, so what is written
 * is always UTF-8; the graphemes of a text are slices of its bytes, and keep them as they were.
 * The working memory is malloc's and holds no object.
 */
#include "nv_runtime.h"
#include <stdlib.h>
#include <string.h>
#include "nv_unicode_tables.h"

enum { B_OTHER, B_CR, B_LF, B_CONTROL, B_EXTEND, B_ZWJ, B_REGIONAL, B_PREPEND, B_SPACING, B_L, B_V, B_T, B_LV, B_LVT };
enum { F_PICTURE = 1, F_CONSONANT = 2, F_EXTENDS = 4, F_LINKER = 8 };

static const NvUniRecord *record(uint32_t c) {
    if (c > 0x10FFFF) c = 0xFFFD;
    return &nv_uni_records[nv_uni_blocks[nv_uni_stage[c >> 8]][c & 255]];
}

/* ── UTF-8 ───────────────────────────────────────────────────────────────────── */

/* The code point at p, which has n bytes left (n ≥ 1), and how many bytes it is. What is not UTF-8 is U+FFFD, one byte long. */
static uint32_t decode(const unsigned char *p, int64_t n, int *size) {
    uint32_t c = p[0];
    int need = c < 0x80 ? 0 : (c & 0xE0) == 0xC0 ? 1 : (c & 0xF0) == 0xE0 ? 2 : (c & 0xF8) == 0xF0 ? 3 : -1;
    *size = 1;
    if (need == 0) return c;
    if (need < 0 || need >= n) return 0xFFFD;
    uint32_t v = c & (0x3F >> need);
    for (int i = 1; i <= need; i++) {
        if ((p[i] & 0xC0) != 0x80) return 0xFFFD;
        v = (v << 6) | (p[i] & 0x3F);
    }
    static const uint32_t least[] = { 0, 0x80, 0x800, 0x10000 };
    if (v < least[need] || v > 0x10FFFF || (v >= 0xD800 && v <= 0xDFFF)) return 0xFFFD;
    *size = need + 1;
    return v;
}

static int encode(uint32_t c, char *out) {
    if (c < 0x80) { out[0] = (char)c; return 1; }
    if (c < 0x800) { out[0] = (char)(0xC0 | (c >> 6)); out[1] = (char)(0x80 | (c & 0x3F)); return 2; }
    if (c < 0x10000) { out[0] = (char)(0xE0 | (c >> 12)); out[1] = (char)(0x80 | ((c >> 6) & 0x3F)); out[2] = (char)(0x80 | (c & 0x3F)); return 3; }
    out[0] = (char)(0xF0 | (c >> 18)); out[1] = (char)(0x80 | ((c >> 12) & 0x3F)); out[2] = (char)(0x80 | ((c >> 6) & 0x3F)); out[3] = (char)(0x80 | (c & 0x3F));
    return 4;
}

/* Code points, in memory that grows. */
typedef struct { uint32_t *v; size_t n, cap; } Points;

static void add(Points *b, uint32_t c) {
    if (b->n == b->cap) {
        b->cap = b->cap ? b->cap * 2 : 64;
        b->v = realloc(b->v, b->cap * sizeof *b->v);
        if (!b->v) nv_panic_c("out of memory");
    }
    b->v[b->n++] = c;
}

static NvStr *text_of(Points *b) {
    char *out = malloc(b->n * 4 + 1);
    if (!out) nv_panic_c("out of memory");
    size_t len = 0;
    for (size_t i = 0; i < b->n; i++) len += (size_t)encode(b->v[i], out + len);
    NvStr *s = nv_str_new(out, (int64_t)len);
    free(out);
    free(b->v);
    return s;
}

static bool ascii(NvStr *s) {
    for (int64_t i = 0; i < s->len; i++) if ((unsigned char)s->data[i] >= 0x80) return false;
    return true;
}

/* ── Normalisation ───────────────────────────────────────────────────────────── */

enum { S_BASE = 0xAC00, L_BASE = 0x1100, V_BASE = 0x1161, T_BASE = 0x11A7, L_COUNT = 19, V_COUNT = 21, T_COUNT = 28, S_COUNT = L_COUNT * V_COUNT * T_COUNT };

static const NvUniStep *step_of(uint32_t c) {
    size_t lo = 0, hi = sizeof nv_uni_steps / sizeof nv_uni_steps[0];
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        if (nv_uni_steps[mid].from == c) return &nv_uni_steps[mid];
        if (nv_uni_steps[mid].from < c) lo = mid + 1; else hi = mid;
    }
    return NULL;
}

/* A code point taken apart all the way; a Hangul syllable by arithmetic. */
static void apart(Points *out, uint32_t c, bool compat) {
    if (c < 0xA0) { add(out, c); return; }
    if (c >= S_BASE && c < S_BASE + S_COUNT) {
        uint32_t s = c - S_BASE;
        add(out, L_BASE + s / (V_COUNT * T_COUNT));
        add(out, V_BASE + (s % (V_COUNT * T_COUNT)) / T_COUNT);
        if (s % T_COUNT) add(out, T_BASE + s % T_COUNT);
        return;
    }
    const NvUniStep *step = step_of(c);
    if (!step || (step->compat && !compat)) { add(out, c); return; }
    for (int i = 0; i < step->count; i++) apart(out, nv_uni_pool[step->at + i], compat);
}

/* The marks after each base put in the order of their combining classes, those of one class as they were. */
static void ordered(Points *b) {
    for (size_t i = 1; i < b->n; i++) {
        uint32_t c = b->v[i];
        int cc = record(c)->combining;
        if (!cc) continue;
        size_t j = i;
        while (j > 0 && record(b->v[j - 1])->combining > cc) { b->v[j] = b->v[j - 1]; j--; }
        b->v[j] = c;
    }
}

/* What two code points compose to, or 0. */
static uint32_t together(uint32_t a, uint32_t b) {
    if (a >= L_BASE && a < L_BASE + L_COUNT && b >= V_BASE && b < V_BASE + V_COUNT)
        return S_BASE + ((a - L_BASE) * V_COUNT + (b - V_BASE)) * T_COUNT;
    if (a >= S_BASE && a < S_BASE + S_COUNT && (a - S_BASE) % T_COUNT == 0 && b > T_BASE && b < T_BASE + T_COUNT)
        return a + (b - T_BASE);
    size_t lo = 0, hi = sizeof nv_uni_pairs / sizeof nv_uni_pairs[0];
    while (lo < hi) {
        size_t mid = (lo + hi) / 2;
        const NvUniPair *p = &nv_uni_pairs[mid];
        if (p->first == a && p->second == b) return p->both;
        if (p->first < a || (p->first == a && p->second < b)) lo = mid + 1; else hi = mid;
    }
    return 0;
}

/* Composes in place: a mark joins the last base unless one of its class or a higher, or another base, stands between. */
static void composed(Points *b) {
    size_t out = 0, base = (size_t)-1;
    int between = -1;                      /* the class of the last one kept after the base; -1 when there is none */
    for (size_t i = 0; i < b->n; i++) {
        uint32_t c = b->v[i];
        int cc = record(c)->combining;
        if (base != (size_t)-1 && (between < 0 || between < cc)) {
            uint32_t both = together(b->v[base], c);
            if (both) { b->v[base] = both; continue; }
        }
        if (cc == 0) { base = out; between = -1; } else between = cc;
        b->v[out++] = c;
    }
    b->n = out;
}

/* form: 0 NFC, 1 NFD, 2 NFKC, 3 NFKD. */
NvStr *nv_unicode_normalize(NvStr *s, int64_t form) {
    if (ascii(s)) return s;
    Points b = { 0 };
    for (int64_t i = 0; i < s->len; ) {
        int size;
        uint32_t c = decode((const unsigned char *)s->data + i, s->len - i, &size);
        apart(&b, c, form >= 2);
        i += size;
    }
    ordered(&b);
    if (form == 0 || form == 2) composed(&b);
    return text_of(&b);
}

/* ── Case folding ────────────────────────────────────────────────────────────── */

NvStr *nv_unicode_fold(NvStr *s) {
    Points b = { 0 };
    for (int64_t i = 0; i < s->len; ) {
        int size;
        uint32_t c = decode((const unsigned char *)s->data + i, s->len - i, &size);
        i += size;
        size_t lo = 0, hi = sizeof nv_uni_folds / sizeof nv_uni_folds[0];
        const NvUniFold *found = NULL;
        while (lo < hi && !found) {
            size_t mid = (lo + hi) / 2;
            if (nv_uni_folds[mid].from == c) found = &nv_uni_folds[mid];
            else if (nv_uni_folds[mid].from < c) lo = mid + 1; else hi = mid;
        }
        if (!found) { add(&b, c); continue; }
        for (int k = 0; k < found->count; k++) add(&b, nv_uni_fold_pool[found->at + k]);
    }
    return text_of(&b);
}

/* ── Categories ──────────────────────────────────────────────────────────────── */

NvStr *nv_unicode_category(int64_t c) {
    int at = c < 0 || c > 0x10FFFF ? 0 : record((uint32_t)c)->category;
    return nv_str_new(nv_uni_categories + at * 2, 2);
}

int64_t nv_unicode_combining(int64_t c) {
    return c < 0 || c > 0x10FFFF ? 0 : record((uint32_t)c)->combining;
}

NvStr *nv_unicode_version(void) { return nv_str_new(NV_UNICODE_VERSION, (int64_t)strlen(NV_UNICODE_VERSION)); }

/* ── Graphemes ───────────────────────────────────────────────────────────────── */

/* What must be known of the code points before a place to say whether a grapheme ends there. */
typedef struct {
    int before;         /* how the last code point breaks; -1 at the start */
    int regional;       /* how many regional indicators end here */
    int picture;        /* 1: a pictograph and marks; 2: those and a joiner */
    int conjunct;       /* 1: a consonant and marks; 2: those with a linker among them */
} Seen;

/* True if a grapheme ends between what was seen and a code point (UAX #29, GB3 to GB999). */
static bool ends(const Seen *s, const NvUniRecord *r) {
    int a = s->before, b = r->breaking;
    if (a == B_CR && b == B_LF) return false;                                             /* GB3 */
    if (a == B_CONTROL || a == B_CR || a == B_LF) return true;                            /* GB4 */
    if (b == B_CONTROL || b == B_CR || b == B_LF) return true;                            /* GB5 */
    if (a == B_L && (b == B_L || b == B_V || b == B_LV || b == B_LVT)) return false;      /* GB6 */
    if ((a == B_LV || a == B_V) && (b == B_V || b == B_T)) return false;                  /* GB7 */
    if ((a == B_LVT || a == B_T) && b == B_T) return false;                               /* GB8 */
    if (b == B_EXTEND || b == B_ZWJ || b == B_SPACING) return false;                      /* GB9, GB9a */
    if (a == B_PREPEND) return false;                                                     /* GB9b */
    if (s->conjunct == 2 && (r->flags & F_CONSONANT)) return false;                       /* GB9c */
    if (s->picture == 2 && (r->flags & F_PICTURE)) return false;                          /* GB11 */
    if (a == B_REGIONAL && b == B_REGIONAL && s->regional % 2 == 1) return false;         /* GB12, GB13 */
    return true;
}

static void see(Seen *s, const NvUniRecord *r) {
    int b = r->breaking;
    s->regional = b == B_REGIONAL ? s->regional + 1 : 0;
    s->picture = (r->flags & F_PICTURE) ? 1 : b == B_EXTEND && s->picture == 1 ? 1 : b == B_ZWJ && s->picture == 1 ? 2 : 0;
    s->conjunct = (r->flags & F_CONSONANT) ? 1 : (r->flags & F_LINKER) && s->conjunct ? 2 : (r->flags & F_EXTENDS) && s->conjunct ? s->conjunct : 0;
    s->before = b;
}

/* Where the grapheme that begins at `from` ends. */
static int64_t grapheme_end(NvStr *s, int64_t from) {
    Seen seen = { -1, 0, 0, 0 };
    int64_t i = from;
    while (i < s->len) {
        int size;
        const NvUniRecord *r = record(decode((const unsigned char *)s->data + i, s->len - i, &size));
        if (i > from && ends(&seen, r)) break;
        see(&seen, r);
        i += size;
    }
    return i;
}

NvArray *nv_unicode_graphemes(NvStr *s) {
    NvArray *out = nv_array_new(s->len < 16 ? s->len : 16, &nv_desc_ref);
    for (int64_t i = 0; i < s->len; ) {
        int64_t end = grapheme_end(s, i);
        nv_array_push(out, NV_W(nv_str_new(s->data + i, end - i)));
        i = end;
    }
    return out;
}

int64_t nv_unicode_grapheme_count(NvStr *s) {
    int64_t n = 0;
    for (int64_t i = 0; i < s->len; n++) i = grapheme_end(s, i);
    return n;
}

/* Where the grapheme at a byte ends: for one who walks a text without making an array of it. */
int64_t nv_unicode_grapheme_end(NvStr *s, int64_t from) {
    return from < 0 || from >= s->len ? s->len : grapheme_end(s, from);
}
