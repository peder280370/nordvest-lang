/* nv_regex.c — regular expressions for std.regex.
 *
 * A small backtracking matcher, written here so that the same patterns work
 * on every platform. Supported: literals, `.`, classes `[a-z]` `[^…]`
 * `[[:alpha:]]`, escapes `\d \w \s \D \W \S \b \B`, groups `(…)` `(?:…)`
 * `(?P<name>…)` `(?<name>…)`, alternation, `* + ? {m,n}` and their lazy forms,
 * `^` and `$`. Matching is by byte; `.` and negated classes consume a whole
 * UTF-8 code point. Reported positions are code point indices.
 */
#include "nv_runtime.h"
#include <stdlib.h>
#include <string.h>

enum { R_CHAR, R_ANY, R_SET, R_SPLIT, R_JMP, R_SAVE, R_BOL, R_EOL, R_WORDB, R_NWORDB, R_MARK, R_CHECK, R_MATCH };
#define MAX_GROUPS 32

typedef struct { int op, x, y; unsigned char set[32]; bool neg; } RInst;
typedef struct {
    RInst *code; int n, cap;
    int ngroups, nmarks;
    char *names[MAX_GROUPS];
    const char *src, *err;
} RProg;

typedef struct { const RProg *p; const char *start, *end; const char *caps[2 * MAX_GROUPS]; const char **marks; long steps; } RRun;

/* ── compiler: recursive descent straight to instructions ───────────────── */

static int emit(RProg *p, int op, int x, int y) {
    if (p->n == p->cap) p->code = realloc(p->code, (size_t)(p->cap = p->cap ? p->cap * 2 : 64) * sizeof(RInst));
    RInst *i = &p->code[p->n]; memset(i, 0, sizeof *i); i->op = op; i->x = x; i->y = y;
    return p->n++;
}
static void set_add(unsigned char *set, int c) { set[c >> 3] |= (unsigned char)(1 << (c & 7)); }
static void set_range(unsigned char *set, int a, int b) { for (int c = a; c <= b; c++) set_add(set, c); }
static void set_class(unsigned char *set, char c) {
    switch (c) {
        case 'd': set_range(set, '0', '9'); break;
        case 'w': set_range(set, '0', '9'); set_range(set, 'a', 'z'); set_range(set, 'A', 'Z'); set_add(set, '_'); break;
        case 's': set_add(set, ' '); set_range(set, 9, 13); break;
    }
}
static bool set_posix(unsigned char *set, const char *name, size_t n) {
    #define IS(s) (n == strlen(s) && !strncmp(name, s, n))
    if (IS("alpha")) { set_range(set, 'a', 'z'); set_range(set, 'A', 'Z'); }
    else if (IS("digit")) set_range(set, '0', '9');
    else if (IS("alnum")) { set_range(set, '0', '9'); set_range(set, 'a', 'z'); set_range(set, 'A', 'Z'); }
    else if (IS("space")) { set_add(set, ' '); set_range(set, 9, 13); }
    else if (IS("upper")) set_range(set, 'A', 'Z');
    else if (IS("lower")) set_range(set, 'a', 'z');
    else if (IS("punct")) { set_range(set, 33, 47); set_range(set, 58, 64); set_range(set, 91, 96); set_range(set, 123, 126); }
    else if (IS("xdigit")) { set_range(set, '0', '9'); set_range(set, 'a', 'f'); set_range(set, 'A', 'F'); }
    else if (IS("blank")) { set_add(set, ' '); set_add(set, '\t'); }
    else return false;
    #undef IS
    return true;
}
static int escape_char(char c) { switch (c) { case 'n': return '\n'; case 't': return '\t'; case 'r': return '\r'; case 'f': return '\f'; case 'v': return '\v'; case '0': return 0; default: return (unsigned char)c; } }

static void alt(RProg *p);

static void insert_at(RProg *p, int at, int op) {       /* opens a slot at `at`, fixing jumps over it */
    emit(p, 0, 0, 0);
    memmove(&p->code[at + 1], &p->code[at], (size_t)(p->n - 1 - at) * sizeof(RInst));
    for (int i = at + 1; i < p->n; i++) {
        RInst *c = &p->code[i];
        if (c->op == R_SPLIT) { if (c->x >= at) c->x++; if (c->y >= at) c->y++; } else if (c->op == R_JMP && c->x >= at) c->x++;
    }
    memset(&p->code[at], 0, sizeof(RInst)); p->code[at].op = op;
}
/* e* over the atom at [start, n): L: SPLIT body,out; MARK; e; CHECK; JMP L */
static void star(RProg *p, int start, bool lazy) {
    int mark = p->nmarks++;
    insert_at(p, start, R_SPLIT); insert_at(p, start + 1, R_MARK); p->code[start + 1].x = mark;
    emit(p, R_CHECK, mark, 0); emit(p, R_JMP, start, 0);
    p->code[start].x = lazy ? p->n : start + 1; p->code[start].y = lazy ? start + 1 : p->n;
}
static void quest(RProg *p, int start, bool lazy) {
    insert_at(p, start, R_SPLIT);
    p->code[start].x = lazy ? p->n : start + 1; p->code[start].y = lazy ? start + 1 : p->n;
}

static void atom(RProg *p) {
    char c = *p->src;
    if (c == '(') {
        p->src++;
        int group = -1;
        if (p->src[0] == '?' && p->src[1] == ':') p->src += 2;
        else {
            if (p->ngroups >= MAX_GROUPS - 1) { p->err = "too many groups"; return; }
            group = ++p->ngroups;
            if (p->src[0] == '?' && (p->src[1] == 'P' || p->src[1] == '<')) {
                p->src += p->src[1] == 'P' ? 2 : 1;
                if (*p->src != '<') { p->err = "malformed group name"; return; }
                const char *s = ++p->src;
                while (*p->src && *p->src != '>') p->src++;
                if (!*p->src) { p->err = "unterminated group name"; return; }
                size_t n = (size_t)(p->src - s);
                p->names[group] = malloc(n + 1); memcpy(p->names[group], s, n); p->names[group][n] = 0;
                p->src++;
            } else if (p->src[0] == '?') { p->err = "unsupported group syntax"; return; }
        }
        if (group >= 0) emit(p, R_SAVE, 2 * group, 0);
        alt(p);
        if (p->err) return;
        if (*p->src != ')') { p->err = "missing ')'"; return; }
        p->src++;
        if (group >= 0) emit(p, R_SAVE, 2 * group + 1, 0);
    } else if (c == '[') {
        int k = emit(p, R_SET, 0, 0); unsigned char *set = p->code[k].set;
        p->src++;
        if (*p->src == '^') { p->code[k].neg = true; p->src++; }
        bool first = true;
        while (*p->src && (*p->src != ']' || first)) {
            first = false;
            if (p->src[0] == '[' && p->src[1] == ':') {
                const char *s = p->src + 2, *e = strstr(s, ":]");
                if (!e || !set_posix(set, s, (size_t)(e - s))) { p->err = "unknown character class"; return; }
                p->src = e + 2; continue;
            }
            int lo;
            if (*p->src == '\\' && p->src[1]) {
                p->src++;
                if (strchr("dws", *p->src)) { set_class(set, *p->src++); continue; }
                lo = escape_char(*p->src++);
            } else lo = (unsigned char)*p->src++;
            if (p->src[0] == '-' && p->src[1] && p->src[1] != ']') {
                p->src++;
                int hi = *p->src == '\\' && p->src[1] ? escape_char(*++p->src) : (unsigned char)*p->src;
                p->src++;
                if (hi < lo) { p->err = "invalid range in character class"; return; }
                set_range(set, lo, hi);
            } else set_add(set, lo);
        }
        if (*p->src != ']') { p->err = "missing ']'"; return; }
        p->src++;
    } else if (c == '.') { emit(p, R_ANY, 0, 0); p->src++; }
    else if (c == '^') { emit(p, R_BOL, 0, 0); p->src++; }
    else if (c == '$') { emit(p, R_EOL, 0, 0); p->src++; }
    else if (c == '\\') {
        p->src++;
        char e = *p->src;
        if (!e) { p->err = "trailing backslash"; return; }
        p->src++;
        if (e == 'b') emit(p, R_WORDB, 0, 0);
        else if (e == 'B') emit(p, R_NWORDB, 0, 0);
        else if (strchr("dwsDWS", e)) {
            int k = emit(p, R_SET, 0, 0);
            set_class(p->code[k].set, (char)(e | 32)); p->code[k].neg = e < 'a';
        } else emit(p, R_CHAR, escape_char(e), 0);
    } else if (c == '*' || c == '+' || c == '?') { p->err = "nothing to repeat"; }
    else { emit(p, R_CHAR, (unsigned char)c, 0); p->src++; }
}

static bool parse_count(RProg *p, int *min, int *max) {    /* at '{'; false if it is a literal brace */
    const char *s = p->src + 1; int a = 0, b; bool digits = false;
    while (*s >= '0' && *s <= '9') { a = a * 10 + (*s++ - '0'); digits = true; }
    if (!digits) return false;
    b = a;
    if (*s == ',') { s++; if (*s == '}') b = -1; else { b = 0; while (*s >= '0' && *s <= '9') b = b * 10 + (*s++ - '0'); } }
    if (*s != '}') return false;
    p->src = s + 1; *min = a; *max = b;
    return true;
}
static void piece(RProg *p) {
    int start = p->n;
    atom(p);
    while (!p->err) {
        char c = *p->src; int min, max;
        if (c == '*') { min = 0; max = -1; p->src++; }
        else if (c == '+') { min = 1; max = -1; p->src++; }
        else if (c == '?') { min = 0; max = 1; p->src++; }
        else if (c == '{' && parse_count(p, &min, &max)) { }
        else break;
        bool lazy = *p->src == '?'; if (lazy) p->src++;
        if (max >= 0 && max < min) { p->err = "invalid repeat count"; return; }
        if (min > 1000 || max > 1000) { p->err = "repeat count too large"; return; }
        int end = p->n, len = end - start;
        /* Lay out min copies, then either a star or (max - min) optional copies. */
        RInst *one = malloc((size_t)len * sizeof(RInst)); memcpy(one, &p->code[start], (size_t)len * sizeof(RInst));
        p->n = start;
        #define COPY() do { int at = p->n; for (int i = 0; i < len; i++) { int k = emit(p, 0, 0, 0); p->code[k] = one[i]; \
            if (one[i].op == R_SPLIT) { p->code[k].x += at - start; p->code[k].y += at - start; } else if (one[i].op == R_JMP) p->code[k].x += at - start; } } while (0)
        for (int i = 0; i < min; i++) COPY();
        if (max < 0) { int at = p->n; COPY(); star(p, at, lazy); }
        else for (int i = min; i < max; i++) { int at = p->n; COPY(); quest(p, at, lazy); }
        #undef COPY
        free(one);
        /* A further quantifier applies to the whole repeated piece. */
    }
}
static void seq(RProg *p) { while (!p->err && *p->src && *p->src != '|' && *p->src != ')') piece(p); }
static void alt(RProg *p) {
    int start = p->n, njmps = 0, cap = 0, *jmps = NULL;
    seq(p);
    while (!p->err && *p->src == '|') {
        p->src++;
        insert_at(p, start, R_SPLIT);
        if (njmps == cap) jmps = realloc(jmps, (size_t)(cap = cap ? cap * 2 : 8) * sizeof(int));
        jmps[njmps++] = emit(p, R_JMP, 0, 0);
        p->code[start].x = start + 1; p->code[start].y = p->n;
        start = p->n;
        seq(p);
    }
    /* Every branch but the last jumps to the end, which is only known now. */
    for (int i = 0; i < njmps; i++) p->code[jmps[i]].x = p->n;
    free(jmps);
}

static RProg *regex_build(const char *pattern, const char **err) {
    RProg *p = calloc(1, sizeof *p);
    p->src = pattern;
    emit(p, R_SAVE, 0, 0);
    alt(p);
    if (!p->err && *p->src == ')') p->err = "unmatched ')'";
    if (p->err) { *err = p->err; free(p->code); for (int i = 0; i < MAX_GROUPS; i++) free(p->names[i]); free(p); return NULL; }
    emit(p, R_SAVE, 1, 0);
    emit(p, R_MATCH, 0, 0);
    return p;
}

/* ── matcher ────────────────────────────────────────────────────────────── */

static bool is_word(const RRun *r, const char *s) { return s >= r->start && s < r->end && (((*s | 32) >= 'a' && (*s | 32) <= 'z') || (*s >= '0' && *s <= '9') || *s == '_'); }
static int cp_len(const char *s, const char *end) {
    unsigned char c = (unsigned char)*s; int n = c < 0x80 ? 1 : c < 0xE0 ? 2 : c < 0xF0 ? 3 : 4;
    return s + n > end ? (int)(end - s) : n;
}
static bool run(RRun *r, int pc, const char *s) {
    for (;;) {
        if (++r->steps > 20000000) return false;       /* gives up on pathological backtracking */
        const RInst *i = &r->p->code[pc];
        switch (i->op) {
            case R_CHAR: if (s >= r->end || (unsigned char)*s != i->x) return false; s++; pc++; break;
            case R_ANY: if (s >= r->end || *s == '\n') return false; s += cp_len(s, r->end); pc++; break;
            case R_SET: {
                if (s >= r->end) return false;
                unsigned char c = (unsigned char)*s; bool in = (i->set[c >> 3] >> (c & 7)) & 1;
                if (in == i->neg) return false;
                s += i->neg ? cp_len(s, r->end) : 1; pc++; break;
            }
            case R_BOL: if (s != r->start && s[-1] != '\n') return false; pc++; break;
            case R_EOL: if (s != r->end && *s != '\n') return false; pc++; break;
            case R_WORDB: if (is_word(r, s - 1) == is_word(r, s)) return false; pc++; break;
            case R_NWORDB: if (is_word(r, s - 1) != is_word(r, s)) return false; pc++; break;
            case R_JMP: pc = i->x; break;
            case R_SPLIT: if (run(r, i->x, s)) return true; pc = i->y; break;
            case R_SAVE: { const char *old = r->caps[i->x]; r->caps[i->x] = s; if (run(r, pc + 1, s)) return true; r->caps[i->x] = old; return false; }
            case R_MARK: { const char *old = r->marks[i->x]; r->marks[i->x] = s; if (run(r, pc + 1, s)) return true; r->marks[i->x] = old; return false; }
            case R_CHECK: if (r->marks[i->x] == s) return false; pc++; break;
            case R_MATCH: return true;
            default: return false;
        }
    }
}
/* Searches text[from..]; fills caps and returns true on a match. */
static bool regex_search(const RProg *p, NvStr *text, int64_t from, bool anchored, const char **caps) {
    RRun r; r.p = p; r.start = text->data; r.end = text->data + text->len; r.steps = 0;
    r.marks = calloc((size_t)p->nmarks + 1, sizeof(char *));
    bool ok = false;
    for (const char *s = text->data + from; s <= r.end; s++) {
        memset(r.caps, 0, sizeof r.caps);
        if (run(&r, 0, s) && (!anchored || r.caps[1] == r.end)) { ok = true; break; }
        if (anchored) break;
    }
    if (ok) memcpy(caps, r.caps, sizeof r.caps);
    free(r.marks);
    return ok;
}

/* ── the std.regex functions ────────────────────────────────────────────── */

typedef struct { int64_t start, end; int ngroups; NvStr *groups[MAX_GROUPS]; const RProg *prog; } RMatch;

static const RProg *prog_of(NvStr *regex) {
    RProg *p = nv_handle_get(regex);
    if (p) return p;
    const char *err = NULL;
    p = regex_build(regex->data, &err);
    if (p) nv_handle_put(regex, p);
    return p;
}
static int64_t cp_count(const char *a, const char *b) { int64_t n = 0; for (; a < b; a++) if (((unsigned char)*a & 0xC0) != 0x80) n++; return n; }
static NvStr *make_match(const RProg *p, NvStr *text, const char **caps) {
    NvStr *m = nv_str_new(caps[0], (int64_t)(caps[1] - caps[0]));
    RMatch *d = nv_alloc(sizeof *d);               /* holds strings: it must be seen by the collector */
    d->start = cp_count(text->data, caps[0]); d->end = cp_count(text->data, caps[1]);
    d->ngroups = p->ngroups; d->prog = p;
    d->groups[0] = m;
    for (int g = 1; g <= p->ngroups; g++) if (caps[2 * g] && caps[2 * g + 1]) d->groups[g] = nv_str_new(caps[2 * g], (int64_t)(caps[2 * g + 1] - caps[2 * g]));
    nv_handle_put(m, d);
    return m;
}

NvResult *nv_regex_compile(NvStr *pattern) {
    const char *err = NULL;
    RProg *p = regex_build(pattern->data, &err);
    if (!p) return nv_err(NV_W(nv_str_concat(nv_str_from_c("invalid regex: "), nv_str_from_c(err))), &nv_desc_ref);
    NvStr *h = nv_str_new(pattern->data, pattern->len);
    nv_handle_put(h, p);
    return nv_ok(NV_W(h), &nv_desc_ref);
}
NvStr *nv_regex_new(NvStr *pattern) {
    const char *err = NULL;
    RProg *p = regex_build(pattern->data, &err);
    if (!p) nv_panic(nv_str_concat(nv_str_from_c("invalid regex: "), nv_str_from_c(err)));
    NvStr *h = nv_str_new(pattern->data, pattern->len);
    nv_handle_put(h, p);
    return h;
}
void nv_regex_free(NvStr *regex) { (void)regex; }   /* patterns live as long as the program; matches refer to them */

bool nv_regex_matches(NvStr *regex, NvStr *s) { const RProg *p = prog_of(regex); const char *caps[2 * MAX_GROUPS]; return p && regex_search(p, s, 0, true, caps); }
bool nv_regex_contains(NvStr *regex, NvStr *s) { const RProg *p = prog_of(regex); const char *caps[2 * MAX_GROUPS]; return p && regex_search(p, s, 0, false, caps); }
NvStr *nv_regex_find(NvStr *regex, NvStr *s) {
    const RProg *p = prog_of(regex); const char *caps[2 * MAX_GROUPS];
    return p && regex_search(p, s, 0, false, caps) ? make_match(p, s, caps) : NULL;
}
/* Calls `each` for every non-overlapping match, left to right; stops after `limit` matches when limit > 0. */
typedef void (*MatchFn)(void *ctx, const RProg *p, NvStr *s, const char **caps);
static void for_matches(NvStr *regex, NvStr *s, int limit, MatchFn each, void *ctx) {
    const RProg *p = prog_of(regex); const char *caps[2 * MAX_GROUPS];
    if (!p) return;
    int64_t at = 0; int n = 0;
    while (at <= s->len && regex_search(p, s, at, false, caps)) {
        each(ctx, p, s, caps);
        at = caps[1] - s->data;
        if (caps[1] == caps[0]) at += at < s->len ? cp_len(s->data + at, s->data + s->len) : 1;   /* step past an empty match */
        if (limit > 0 && ++n >= limit) break;
    }
}
static void collect_match(void *ctx, const RProg *p, NvStr *s, const char **caps) { nv_array_push(ctx, NV_W(make_match(p, s, caps))); }
NvArray *nv_regex_find_all(NvStr *regex, NvStr *s) {
    NvArray *out = nv_array_new(0, &nv_desc_ref);
    for_matches(regex, s, 0, collect_match, out);
    return out;
}

typedef struct { char *buf; size_t len, cap; const char *last; NvStr *repl; NvArray *parts; } Build;
static void put(Build *b, const char *s, size_t n) {
    if (b->len + n + 1 > b->cap) b->buf = realloc(b->buf, b->cap = (b->len + n + 1) * 2);
    memcpy(b->buf + b->len, s, n); b->len += n;
}
static void put_group(Build *b, const RProg *p, const char **caps, int g) {
    if (g >= 0 && g <= p->ngroups && caps[2 * g] && caps[2 * g + 1]) put(b, caps[2 * g], (size_t)(caps[2 * g + 1] - caps[2 * g]));
}
static void replace_match(void *ctx, const RProg *p, NvStr *s, const char **caps) {
    Build *b = ctx; (void)s;
    put(b, b->last, (size_t)(caps[0] - b->last));
    for (const char *r = b->repl->data; *r; r++) {
        if ((*r == '$' || *r == '\\') && r[1] >= '0' && r[1] <= '9') { put_group(b, p, caps, r[1] - '0'); r++; }
        else if (*r == '$' && r[1] == '{') {
            const char *e = strchr(r, '}');
            if (!e) { put(b, r, 1); continue; }
            size_t n = (size_t)(e - r - 2); int g = -1;
            if (n && r[2] >= '0' && r[2] <= '9') g = atoi(r + 2);
            else for (int i = 1; i <= p->ngroups; i++) if (p->names[i] && strlen(p->names[i]) == n && !strncmp(p->names[i], r + 2, n)) g = i;
            put_group(b, p, caps, g); r = e;
        } else put(b, r, 1);
    }
    b->last = caps[1];
}
static NvStr *replace(NvStr *regex, NvStr *s, NvStr *repl, int limit) {
    Build b = { NULL, 0, 0, s->data, repl, NULL };
    for_matches(regex, s, limit, replace_match, &b);
    put(&b, b.last, (size_t)(s->data + s->len - b.last));
    NvStr *out = nv_str_new(b.buf, (int64_t)b.len); free(b.buf);
    return out;
}
NvStr *nv_regex_replace(NvStr *regex, NvStr *s, NvStr *repl) { return replace(regex, s, repl, 1); }
NvStr *nv_regex_replace_all(NvStr *regex, NvStr *s, NvStr *repl) { return replace(regex, s, repl, 0); }
static void split_match(void *ctx, const RProg *p, NvStr *s, const char **caps) {
    Build *b = ctx; (void)p; (void)s;
    if (caps[1] == caps[0]) return;
    nv_array_push(b->parts, NV_W(nv_str_new(b->last, (int64_t)(caps[0] - b->last))));
    b->last = caps[1];
}
NvArray *nv_regex_split(NvStr *regex, NvStr *s) {
    Build b = { NULL, 0, 0, s->data, NULL, nv_array_new(0, &nv_desc_ref) };
    for_matches(regex, s, 0, split_match, &b);
    nv_array_push(b.parts, NV_W(nv_str_new(b.last, (int64_t)(s->data + s->len - b.last))));
    return b.parts;
}

NvStr  *nv_match_value(NvStr *m) { return m; }
int64_t nv_match_start(NvStr *m) { RMatch *d = nv_handle_get(m); return d ? d->start : -1; }
int64_t nv_match_end(NvStr *m)   { RMatch *d = nv_handle_get(m); return d ? d->end : -1; }
NvStr  *nv_match_group_idx(NvStr *m, int64_t i) { RMatch *d = nv_handle_get(m); return d && i >= 0 && i <= d->ngroups ? d->groups[i] : NULL; }
NvStr  *nv_match_group_name(NvStr *m, NvStr *name) {
    RMatch *d = nv_handle_get(m);
    if (!d) return NULL;
    for (int i = 1; i <= d->ngroups; i++) if (d->prog->names[i] && !strcmp(d->prog->names[i], name->data)) return d->groups[i];
    return NULL;
}
