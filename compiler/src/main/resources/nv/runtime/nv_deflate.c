/* nv_deflate.c — DEFLATE (RFC 1951), both ways, for std.archive.
 *
 * Portable C11: the C standard library and nv_runtime.h only.
 *
 * nv_deflate_expand reads a stream of blocks and nv_deflate_compress writes one. What is around
 * the stream (the headers and checksums of gzip, zlib and zip) is Nordvest, in archive.nv.
 * Work space is malloc's: it holds bytes and numbers, and no object.
 *
 * The two `_through` functions do the same a piece at a time, for what is larger than memory: they ask
 * a closure for the next bytes when they need them and give another what they have made, so the
 * state between two pieces is this file's own stack and nothing has to be put down and taken up.
 */
#include "nv_runtime.h"
#include <stdlib.h>
#include <string.h>

/* A length is written as one of 29 codes and some further bits, and a distance as one of 30. */
static const uint16_t LEN_BASE[29] = { 3, 4, 5, 6, 7, 8, 9, 10, 11, 13, 15, 17, 19, 23, 27, 31, 35, 43, 51, 59, 67, 83, 99, 115, 131, 163, 195, 227, 258 };
static const uint8_t  LEN_MORE[29] = { 0, 0, 0, 0, 0, 0, 0, 0, 1, 1, 1, 1, 2, 2, 2, 2, 3, 3, 3, 3, 4, 4, 4, 4, 5, 5, 5, 5, 0 };
static const uint16_t DIST_BASE[30] = { 1, 2, 3, 4, 5, 7, 9, 13, 17, 25, 33, 49, 65, 97, 129, 193, 257, 385, 513, 769, 1025, 1537, 2049, 3073, 4097, 6145, 8193, 12289, 16385, 24577 };
static const uint8_t  DIST_MORE[30] = { 0, 0, 0, 0, 1, 1, 2, 2, 3, 3, 4, 4, 5, 5, 6, 6, 7, 7, 8, 8, 9, 9, 10, 10, 11, 11, 12, 12, 13, 13 };
/* The order in which the lengths of the code for code lengths are sent. */
static const uint8_t CL_ORDER[19] = { 16, 17, 18, 0, 8, 7, 9, 6, 10, 5, 11, 4, 12, 3, 13, 2, 14, 1, 15 };

enum { MAX_BITS = 15, LITERALS = 288, DISTANCES = 30, END = 256, WINDOW = 32768 };

static void *room(size_t bytes) {
    void *p = malloc(bytes ? bytes : 1);
    if (!p) nv_panic_c("out of memory while compressing");
    return p;
}

/* ── expanding ──────────────────────────────────────────────────────────── */

enum { FAST = 10 };
/* A code, canonical: how many symbols have each length, the symbols in the order of their codes,
   and for the short codes a table from the next FAST bits to the symbol and its length. */
typedef struct { uint16_t count[MAX_BITS + 1], symbol[LITERALS], fast[1 << FAST]; } Code;

typedef struct {
    const unsigned char *in; int64_t n, at;
    uint64_t bits; int cnt;                     /* bits taken from the input and not yet used, the next one lowest */
    unsigned char *out; int64_t on, cap, limit;
    /* A piece at a time: where the input comes from and the piece now read, which the stack keeps alive;
       where the output goes, how much of it has gone, and how much of `out` from its start has gone already
       and is kept only to be copied from. */
    void *source; NvBytes *held;
    void *sink; int64_t total, sent;
} Reader;

enum { BAD = -1, TOO_LARGE = -2, SHORT = -3, REFUSED = -4 };

typedef nv_word (*Give)(void *);
typedef nv_word (*Take)(void *, nv_word);

/* The next piece of the input that has a byte in it. False when there is none. */
static int more(Reader *r) {
    while (r->source) {
        NvBytes *b = (NvBytes *)((Give)((NvClosure *)r->source)->fn)(r->source);
        if (!b) { r->source = NULL; break; }
        if (b->len == 0) continue;
        r->held = b; r->in = b->data; r->n = b->len; r->at = 0;
        return 1;
    }
    return 0;
}
static void fill(Reader *r) {
    do {
        while (r->cnt <= 56 && r->at < r->n) { r->bits |= (uint64_t)r->in[r->at++] << r->cnt; r->cnt += 8; }
    } while (r->cnt <= 56 && more(r));
}
/* Give the sink what it has not had. Unless that is all there will be, the last WINDOW bytes stay, at the front. */
static int pour(Reader *r, int all) {
    if (r->on > r->sent) {
        NvBytes *b = nv_bytes_from(r->out + r->sent, r->on - r->sent);
        r->total += r->on - r->sent;
        if (!((Take)((NvClosure *)r->sink)->fn)(r->sink, NV_W(b))) return REFUSED;
    }
    int64_t keep = all ? 0 : r->on < WINDOW ? r->on : WINDOW;
    memmove(r->out, r->out + r->on - keep, (size_t)keep);
    r->on = r->sent = keep;
    return 0;
}
/* The next k bits as a number, or SHORT. k is at most 16. */
static int take(Reader *r, int k) {
    if (r->cnt < k) { fill(r); if (r->cnt < k) return SHORT; }
    int v = (int)(r->bits & ((1u << k) - 1));
    r->bits >>= k; r->cnt -= k;
    return v;
}
static unsigned reversed(unsigned code, int len) {
    unsigned r = 0;
    for (int i = 0; i < len; i++) { r = r << 1 | (code & 1); code >>= 1; }
    return r;
}
/* Make the code that n lengths describe. Gives 0 for a code that uses every pattern, above 0 for one
   that leaves some unused, and below 0 for lengths that no code has. */
static int code_of(Code *c, const uint8_t *len, int n) {
    memset(c, 0, sizeof *c);
    for (int i = 0; i < n; i++) c->count[len[i]]++;
    c->count[0] = 0;
    int left = 1;
    for (int k = 1; k <= MAX_BITS; k++) { left = (left << 1) - c->count[k]; if (left < 0) return left; }
    uint16_t offs[MAX_BITS + 2], next[MAX_BITS + 2];
    offs[1] = 0; next[1] = 0;
    for (int k = 1; k < MAX_BITS; k++) { offs[k + 1] = (uint16_t)(offs[k] + c->count[k]); next[k + 1] = (uint16_t)((next[k] + c->count[k]) << 1); }
    for (int i = 0; i < n; i++) if (len[i]) c->symbol[offs[len[i]]++] = (uint16_t)i;
    for (int i = 0; i < n; i++) {
        int k = len[i];
        if (k == 0) continue;
        unsigned code = next[k]++;
        if (k > FAST) continue;
        for (unsigned at = reversed(code, k); at < 1u << FAST; at += 1u << k) c->fast[at] = (uint16_t)(k << 12 | i);
    }
    return left;
}
/* The next symbol of a code, or BAD or SHORT. */
static int symbol(Reader *r, const Code *c) {
    if (r->cnt < MAX_BITS) fill(r);
    unsigned e = c->fast[r->bits & ((1u << FAST) - 1)];
    if (e) {
        int k = (int)(e >> 12);
        if (k > r->cnt) return SHORT;
        r->bits >>= k; r->cnt -= k;
        return (int)(e & 0xFFF);
    }
    int code = 0, first = 0, index = 0;
    for (int k = 1; k <= MAX_BITS; k++) {
        if (k > r->cnt) return SHORT;
        code |= (int)(r->bits >> (k - 1) & 1);
        int count = c->count[k];
        if (code - count < first) { r->bits >>= k; r->cnt -= k; return c->symbol[index + (code - first)]; }
        index += count; first += count; first <<= 1; code <<= 1;
    }
    return BAD;
}
static int grow(Reader *r, int64_t more) {
    if (r->limit >= 0 && r->total + r->on - r->sent + more > r->limit) return TOO_LARGE;
    if (r->on + more <= r->cap) return 0;
    if (r->sink) return pour(r, 0);                         /* its room is fixed, and enough once it is poured */
    int64_t cap = r->cap < 4096 ? 4096 : r->cap * 2;
    while (cap < r->on + more) cap *= 2;
    unsigned char *p = realloc(r->out, (size_t)cap);
    if (!p) nv_panic_c("out of memory while expanding");
    r->out = p; r->cap = cap;
    return 0;
}
/* A block that is the bytes themselves: a length, the same with every bit turned, and the bytes. */
static int stored(Reader *r) {
    r->bits >>= r->cnt & 7; r->cnt -= r->cnt & 7;          /* it starts at a whole byte */
    int len = take(r, 16), not = take(r, 16);
    if (len < 0 || not < 0) return SHORT;
    if ((len ^ 0xFFFF) != not) return BAD;
    int e = grow(r, len);
    if (e) return e;
    while (len > 0 && r->cnt > 0) { r->out[r->on++] = (unsigned char)take(r, 8); len--; }
    while (len > 0) {
        if (r->at == r->n && !more(r)) return SHORT;
        int64_t k = len < r->n - r->at ? len : r->n - r->at;
        memcpy(r->out + r->on, r->in + r->at, (size_t)k);
        r->on += k; r->at += k; len -= (int)k;
    }
    return 0;
}
/* The symbols of a block: bytes, and copies of what was written so many bytes back. */
static int coded(Reader *r, const Code *lit, const Code *dist) {
    for (;;) {
        int s = symbol(r, lit);
        if (s < 0) return s;
        if (s < END) {
            if (r->on >= r->cap || r->limit >= 0) { int e = grow(r, 1); if (e) return e; }
            r->out[r->on++] = (unsigned char)s;
            continue;
        }
        if (s == END) return 0;
        s -= 257;
        if (s >= 29) return BAD;
        int more = take(r, LEN_MORE[s]);
        if (more < 0) return SHORT;
        int len = LEN_BASE[s] + more;
        int d = symbol(r, dist);
        if (d < 0) return d;
        if (d >= 30) return BAD;
        more = take(r, DIST_MORE[d]);
        if (more < 0) return SHORT;
        int64_t back = DIST_BASE[d] + more;
        if (back > r->on) return BAD;
        int e = grow(r, len);
        if (e) return e;
        unsigned char *to = r->out + r->on; const unsigned char *from = to - back;
        for (int i = 0; i < len; i++) to[i] = from[i];      /* byte by byte: the copy may reach into itself */
        r->on += len;
    }
}
static void fixed_codes(Code *lit, Code *dist) {
    uint8_t len[LITERALS];
    for (int i = 0; i < LITERALS; i++) len[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
    code_of(lit, len, LITERALS);
    for (int i = 0; i < DISTANCES; i++) len[i] = 5;
    code_of(dist, len, DISTANCES);
}
static int used(const Code *c) { int n = 0; for (int k = 1; k <= MAX_BITS; k++) n += c->count[k]; return n; }
/* A block that brings its own codes: their lengths, themselves written in a code of 19 symbols. */
static int dynamic(Reader *r, Code *lit, Code *dist) {
    int a = take(r, 5), b = take(r, 5), c = take(r, 4);
    if (a < 0 || b < 0 || c < 0) return SHORT;
    int nlit = a + 257, ndist = b + 1, ncl = c + 4;
    if (nlit > 286 || ndist > 30) return BAD;
    uint8_t len[LITERALS + DISTANCES];
    memset(len, 0, sizeof len);
    for (int i = 0; i < ncl; i++) { int v = take(r, 3); if (v < 0) return SHORT; len[CL_ORDER[i]] = (uint8_t)v; }
    Code cl;
    if (code_of(&cl, len, 19) != 0) return BAD;
    memset(len, 0, sizeof len);
    for (int i = 0; i < nlit + ndist; ) {
        int s = symbol(r, &cl);
        if (s < 0) return s;
        if (s < 16) { len[i++] = (uint8_t)s; continue; }
        int prev = 0, times;
        if (s == 16) { if (i == 0) return BAD; prev = len[i - 1]; times = take(r, 2); if (times < 0) return SHORT; times += 3; }
        else if (s == 17) { times = take(r, 3); if (times < 0) return SHORT; times += 3; }
        else { times = take(r, 7); if (times < 0) return SHORT; times += 11; }
        if (i + times > nlit + ndist) return BAD;
        while (times--) len[i++] = (uint8_t)prev;
    }
    if (len[END] == 0) return BAD;
    /* a code that leaves patterns unused is taken only where it is a single symbol */
    int e = code_of(lit, len, nlit);
    if (e < 0 || (e > 0 && used(lit) != 1)) return BAD;
    e = code_of(dist, len + nlit, ndist);
    if (e < 0 || (e > 0 && used(dist) > 1)) return BAD;
    return 0;
}
/* Expand the stream that begins at `start` of `in` onto the end of `out`, which grows by no more than
   `limit` bytes (below 0: by as many as there are). Gives how many bytes of `in` the stream was, or
   -1 for what is no stream, -2 for one that holds more than the limit, -3 for one that is cut short. */
/* The blocks of a stream, to its last. */
static int blocks(Reader *r) {
    Code *lit = room(2 * sizeof(Code)), *dist = lit + 1;
    int e = 0;
    for (int last = 0; !last && !e; ) {
        last = take(r, 1);
        int kind = take(r, 2);
        if (last < 0 || kind < 0) { e = SHORT; break; }
        if (kind == 0) e = stored(r);
        else if (kind == 1) { fixed_codes(lit, dist); e = coded(r, lit, dist); }
        else if (kind == 2) { e = dynamic(r, lit, dist); if (!e) e = coded(r, lit, dist); }
        else e = BAD;
    }
    free(lit);
    return e;
}
int64_t nv_deflate_expand(NvBytes *in, int64_t start, int64_t limit, NvBytes *out) {
    if (start < 0 || start > in->len) return BAD;
    Reader r = { in->data, in->len, start, 0, 0, NULL, 0, 0, limit };
    int e = blocks(&r);
    if (!e) nv_bytes_add(out, r.out, r.on);
    free(r.out);
    return e ? e : r.at - r.cnt / 8 - start;                /* whole bytes that were taken and not used are given back */
}
/* Expand a stream that comes a piece at a time: `source` is a closure that gives the next NvBytes, or null
   when there is no more, and `sink` one that takes what was made, a piece at a time, and says whether to go
   on. No more than `limit` bytes are made (below 0: as many as there are). Gives how many were made, or -1,
   -2, -3 as nv_deflate_expand does, or -4 where the sink said to stop. What was asked of the source and is
   after the stream (a checksum, the next file) is put onto `rest`. */
int64_t nv_deflate_expand_through(void *source, void *sink, int64_t limit, NvBytes *rest) {
    enum { ROOM = 8 * WINDOW };                             /* the window, a stored block, and then some */
    Reader r;
    memset(&r, 0, sizeof r);
    r.limit = limit; r.source = source; r.sink = sink;
    r.out = room(ROOM); r.cap = ROOM;
    int e = blocks(&r);
    if (!e) e = pour(&r, 1);
    free(r.out);
    if (e) return e;
    r.bits >>= r.cnt & 7; r.cnt -= r.cnt & 7;
    for (; r.cnt > 0; r.cnt -= 8, r.bits >>= 8) { unsigned char b = (unsigned char)r.bits; nv_bytes_add(rest, &b, 1); }
    nv_bytes_add(rest, r.in + r.at, r.n - r.at);
    return r.total;
}

/* ── compressing ────────────────────────────────────────────────────────── */

typedef struct { unsigned char *o; int64_t n, cap; uint64_t bits; int cnt; } Writer;

static void put(Writer *w, uint32_t v, int k) {
    w->bits |= (uint64_t)v << w->cnt; w->cnt += k;
    while (w->cnt >= 8) {
        if (w->n == w->cap) { w->cap = w->cap ? w->cap * 2 : 4096; w->o = realloc(w->o, (size_t)w->cap); if (!w->o) nv_panic_c("out of memory while compressing"); }
        w->o[w->n++] = (unsigned char)w->bits; w->bits >>= 8; w->cnt -= 8;
    }
}
static void to_byte(Writer *w) { if (w->cnt) put(w, 0, 8 - w->cnt); }

typedef struct { uint32_t freq; int sym; } Leaf;
static int by_freq(const void *a, const void *b) {
    const Leaf *x = a, *y = b;
    return x->freq != y->freq ? (x->freq < y->freq ? -1 : 1) : x->sym - y->sym;
}
/* The lengths of the best code for n symbols that are used freq[i] times, none longer than `limit`.
   At least two symbols are given a length, so the code uses every pattern. */
static void lengths_of(const uint32_t *freq, int n, int limit, uint8_t *len) {
    Leaf leaf[LITERALS]; int used = 0;
    memset(len, 0, (size_t)n);
    for (int i = 0; i < n; i++) if (freq[i]) { leaf[used].freq = freq[i]; leaf[used].sym = i; used++; }
    if (used < 2) {
        int one = used ? leaf[0].sym : 0;
        len[one] = 1; len[one == 0 ? 1 : 0] = 1;
        return;
    }
    qsort(leaf, (size_t)used, sizeof(Leaf), by_freq);
    /* Huffman's tree: the two rarest become one, again and again. Leaves and the nodes made of them are
       each in rising order, so the two rarest are at the fronts of two queues. */
    uint32_t weight[2 * LITERALS]; int parent[2 * LITERALS], depth[2 * LITERALS];
    for (int i = 0; i < used; i++) weight[i] = leaf[i].freq;
    int a = 0, b = used, made = used;
    while (made < 2 * used - 1) {
        int pick[2];
        for (int k = 0; k < 2; k++) pick[k] = (a < used && (b >= made || weight[a] <= weight[b])) ? a++ : b++;
        weight[made] = weight[pick[0]] + weight[pick[1]];
        parent[pick[0]] = parent[pick[1]] = made++;
    }
    depth[made - 1] = 0;
    for (int i = made - 2; i >= 0; i--) depth[i] = depth[parent[i]] + 1;
    /* Too long is cut to the limit, which claims more patterns than there are; lengthen the rarest of the
       longest that can be, until the claim is met, and give back what that overshot. */
    int64_t all = (int64_t)1 << limit, claim = 0;
    for (int i = 0; i < used; i++) { if (depth[i] > limit) depth[i] = limit; claim += all >> depth[i]; }
    while (claim > all) {
        int best = -1;
        for (int i = 0; i < used; i++) if (depth[i] < limit && (best < 0 || depth[i] > depth[best])) best = i;
        depth[best]++; claim -= all >> depth[best];
    }
    while (claim < all) {
        int best = -1;
        for (int i = 0; i < used; i++) if (best < 0 || depth[i] > depth[best] || (depth[i] == depth[best] && weight[i] > weight[best])) best = i;
        claim += all >> depth[best]; depth[best]--;
    }
    for (int i = 0; i < used; i++) len[leaf[i].sym] = (uint8_t)depth[i];
}
/* The codes that go with lengths, each already turned to the order its bits are written in. */
static void codes_of(const uint8_t *len, int n, uint16_t *code) {
    int count[MAX_BITS + 1] = { 0 }; unsigned next[MAX_BITS + 2];
    for (int i = 0; i < n; i++) count[len[i]]++;
    count[0] = 0; next[1] = 0;
    for (int k = 1; k < MAX_BITS; k++) next[k + 1] = (next[k] + (unsigned)count[k]) << 1;
    for (int i = 0; i < n; i++) code[i] = len[i] ? (uint16_t)reversed(next[len[i]]++, len[i]) : 0;
}

enum { SYMBOLS = 32768, HASH_BITS = 15 };

typedef struct {
    const unsigned char *in; int64_t n;
    Writer w;
    uint16_t *lit, *dist; int count;            /* what the block so far is: a byte, or a length with its distance (0 for a byte) */
    int64_t from;                               /* where in the input the block began */
    int64_t *head, *prev;                       /* the last place each hash was seen, and from each place the one before */
    int depth, lazy;
} Packer;

static int len_code(int len) { int c = 28; while (LEN_BASE[c] > len) c--; return c; }
static int dist_code(int d) { int c = 29; while (DIST_BASE[c] > d) c--; return c; }

/* The input from `at` up to `upto` as blocks of the bytes themselves, each of at most 65535. */
static void as_it_is(Writer *w, const unsigned char *in, int64_t at, int64_t upto, int last) {
    do {
        int64_t k = upto - at < 65535 ? upto - at : 65535;
        put(w, (uint32_t)(last && at + k == upto), 1); put(w, 0, 2); to_byte(w);
        put(w, (uint32_t)k, 16); put(w, (uint32_t)k ^ 0xFFFF, 16);
        for (int64_t i = 0; i < k; i++) put(w, in[at + i], 8);
        at += k;
    } while (at < upto);
}
static void send(Packer *p, const uint8_t *llen, const uint16_t *lcode, const uint8_t *dlen, const uint16_t *dcode) {
    Writer *w = &p->w;
    for (int i = 0; i < p->count; i++) {
        if (p->dist[i] == 0) { put(w, lcode[p->lit[i]], llen[p->lit[i]]); continue; }
        int c = len_code(p->lit[i]);
        put(w, lcode[257 + c], llen[257 + c]);
        put(w, (uint32_t)(p->lit[i] - LEN_BASE[c]), LEN_MORE[c]);
        int d = dist_code(p->dist[i]);
        put(w, dcode[d], dlen[d]);
        put(w, (uint32_t)(p->dist[i] - DIST_BASE[d]), DIST_MORE[d]);
    }
    put(w, lcode[END], llen[END]);
}
/* Write the block gathered so far, the input from p->from up to `upto`, in whichever of the three
   forms is the shortest: the bytes themselves, the code every reader knows, or a code of its own. */
static void block(Packer *p, int64_t upto, int last) {
    uint32_t lf[LITERALS] = { 0 }, df[DISTANCES] = { 0 };
    for (int i = 0; i < p->count; i++) {
        if (p->dist[i] == 0) lf[p->lit[i]]++;
        else { lf[257 + len_code(p->lit[i])]++; df[dist_code(p->dist[i])]++; }
    }
    lf[END] = 1;
    uint8_t llen[LITERALS], dlen[DISTANCES], flen[LITERALS], fdlen[DISTANCES];
    lengths_of(lf, 286, MAX_BITS, llen); llen[286] = llen[287] = 0;
    lengths_of(df, DISTANCES, MAX_BITS, dlen);
    for (int i = 0; i < LITERALS; i++) flen[i] = i < 144 ? 8 : i < 256 ? 9 : i < 280 ? 7 : 8;
    for (int i = 0; i < DISTANCES; i++) fdlen[i] = 5;
    int nlit = 286, ndist = DISTANCES;
    while (nlit > 257 && llen[nlit - 1] == 0) nlit--;
    while (ndist > 1 && dlen[ndist - 1] == 0) ndist--;
    /* the lengths of both codes as one row, with runs written short */
    uint8_t row[LITERALS + DISTANCES], csym[LITERALS + DISTANCES], cmore[LITERALS + DISTANCES]; int nrow = nlit + ndist, nc = 0;
    memcpy(row, llen, (size_t)nlit); memcpy(row + nlit, dlen, (size_t)ndist);
    for (int i = 0; i < nrow; ) {
        int v = row[i], run = 1;
        while (i + run < nrow && row[i + run] == v) run++;
        i += run;
        if (v != 0) { csym[nc] = (uint8_t)v; cmore[nc++] = 0; run--; }
        while (v == 0 && run >= 11) { int k = run < 138 ? run : 138; csym[nc] = 18; cmore[nc++] = (uint8_t)(k - 11); run -= k; }
        while (v == 0 && run >= 3) { csym[nc] = 17; cmore[nc++] = (uint8_t)(run - 3); run = 0; }
        while (v != 0 && run >= 3) { int k = run < 6 ? run : 6; csym[nc] = 16; cmore[nc++] = (uint8_t)(k - 3); run -= k; }
        while (run-- > 0) { csym[nc] = (uint8_t)v; cmore[nc++] = 0; }
    }
    uint32_t cf[19] = { 0 }; uint8_t clen[19]; uint16_t ccode[19];
    for (int i = 0; i < nc; i++) cf[csym[i]]++;
    lengths_of(cf, 19, 7, clen);
    int ncl = 19;
    while (ncl > 4 && clen[CL_ORDER[ncl - 1]] == 0) ncl--;
    int64_t own = 3 + 14 + 3 * ncl, known = 3, plain;
    for (int i = 0; i < nc; i++) own += clen[csym[i]] + (csym[i] == 16 ? 2 : csym[i] == 17 ? 3 : csym[i] == 18 ? 7 : 0);
    for (int i = 0; i < 286; i++) { int more = i > 256 ? LEN_MORE[i - 257] : 0; own += (int64_t)lf[i] * (llen[i] + more); known += (int64_t)lf[i] * (flen[i] + more); }
    for (int i = 0; i < DISTANCES; i++) { own += (int64_t)df[i] * (dlen[i] + DIST_MORE[i]); known += (int64_t)df[i] * (5 + DIST_MORE[i]); }
    int64_t bytes = upto - p->from;
    plain = bytes * 8 + (bytes / 65535 + 1) * 40;
    Writer *w = &p->w;
    if (plain <= own && plain <= known) {
        as_it_is(w, p->in, p->from, upto, last);
    } else if (known <= own) {
        uint16_t lcode[LITERALS], dcode[DISTANCES];
        codes_of(flen, LITERALS, lcode); codes_of(fdlen, DISTANCES, dcode);
        put(w, (uint32_t)last, 1); put(w, 1, 2);
        send(p, flen, lcode, fdlen, dcode);
    } else {
        uint16_t lcode[LITERALS], dcode[DISTANCES];
        codes_of(llen, LITERALS, lcode); codes_of(dlen, DISTANCES, dcode); codes_of(clen, 19, ccode);
        put(w, (uint32_t)last, 1); put(w, 2, 2);
        put(w, (uint32_t)(nlit - 257), 5); put(w, (uint32_t)(ndist - 1), 5); put(w, (uint32_t)(ncl - 4), 4);
        for (int i = 0; i < ncl; i++) put(w, clen[CL_ORDER[i]], 3);
        for (int i = 0; i < nc; i++) {
            put(w, ccode[csym[i]], clen[csym[i]]);
            if (csym[i] >= 16) put(w, cmore[i], csym[i] == 16 ? 2 : csym[i] == 17 ? 3 : 7);
        }
        send(p, llen, lcode, dlen, dcode);
    }
    p->count = 0; p->from = upto;
}

static uint32_t hash3(const unsigned char *s) {
    return (((uint32_t)s[0] << 16 | (uint32_t)s[1] << 8 | s[2]) * 0x9E3779B1u) >> (32 - HASH_BITS);
}
static void remember(Packer *p, int64_t i) {
    if (i + 3 > p->n) return;
    uint32_t h = hash3(p->in + i);
    p->prev[i & (WINDOW - 1)] = p->head[h]; p->head[h] = i;
}
/* The longest stretch that begins at i and was also seen within the window before it: its length (below
   3 for none worth having) and how far back. */
static int longest(Packer *p, int64_t i, int *back) {
    if (i + 3 > p->n) return 0;
    int most = p->n - i < 258 ? (int)(p->n - i) : 258, best = 2;
    const unsigned char *s = p->in + i;
    int64_t at = p->head[hash3(s)];
    for (int tries = p->depth; tries > 0 && at >= 0 && i - at <= WINDOW; tries--) {
        const unsigned char *t = p->in + at;
        if (t[best] == s[best] && t[0] == s[0] && t[1] == s[1]) {
            int k = 2;
            while (k < most && t[k] == s[k]) k++;
            if (k > best) { best = k; *back = (int)(i - at); if (k == most) break; }
        }
        int64_t before = p->prev[at & (WINDOW - 1)];
        if (before >= at) break;                           /* the ring has been written over: the chain ends here */
        at = before;
    }
    if (best == 3 && *back > 4096) return 0;               /* three bytes from far back cost more than they save */
    return best >= 3 ? best : 0;
}
static void note(Packer *p, int lit, int dist) { p->lit[p->count] = (uint16_t)lit; p->dist[p->count++] = (uint16_t)dist; }

static void packer(Packer *p, int64_t level) {
    static const int DEPTH[10] = { 0, 4, 8, 16, 32, 64, 128, 256, 1024, 4096 };
    if (level < 0) level = 0;
    if (level > 9) level = 9;
    memset(p, 0, sizeof *p);
    p->depth = DEPTH[level]; p->lazy = level >= 4;
    p->lit = room(SYMBOLS * sizeof(uint16_t)); p->dist = room(SYMBOLS * sizeof(uint16_t));
    p->head = room(((size_t)1 << HASH_BITS) * sizeof(int64_t)); p->prev = room(WINDOW * sizeof(int64_t));
}
static void unpacker(Packer *p) { free(p->w.o); free(p->lit); free(p->dist); free(p->head); free(p->prev); }

/* Write n bytes as blocks, the last of them the last of the stream if `last` says so. Nothing before these
   bytes is looked back to, so what is packed a piece at a time is each piece by itself. */
static void pack(Packer *p, const unsigned char *in, int64_t n, int last) {
    p->in = in; p->n = n; p->from = 0; p->count = 0;
    for (int i = 0; i < 1 << HASH_BITS; i++) p->head[i] = -1;
    if (p->depth == 0) { as_it_is(&p->w, in, 0, n, last); return; }
    int64_t i = 0;
    while (i < p->n) {
        if (p->count > SYMBOLS - 300) block(p, i, 0);
        int back = 0, len = longest(p, i, &back);
        remember(p, i);
        /* a longer stretch that begins one byte on is worth this byte written as it is */
        while (p->lazy && len >= 3 && len < 258 && i + 1 < p->n) {
            int back2 = 0, len2 = longest(p, i + 1, &back2);
            if (len2 <= len) break;
            note(p, p->in[i], 0);
            i++; remember(p, i);
            len = len2; back = back2;
        }
        if (len < 3) { note(p, p->in[i], 0); i++; continue; }
        note(p, len, back);
        for (int k = 1; k < len; k++) remember(p, i + k);
        i += len;
    }
    block(p, p->n, last);
}

/* The bytes as a DEFLATE stream. level 0 only wraps them; from 1 to 9 more is searched for less. */
NvBytes *nv_deflate_compress(NvBytes *in, int64_t level) {
    Packer p;
    packer(&p, level);
    pack(&p, in->data, in->len, 1);
    to_byte(&p.w);
    NvBytes *out = nv_bytes_from(p.w.o, p.w.n);
    unpacker(&p);
    return out;
}

/* Compress what comes a piece at a time: `source` gives the next NvBytes or null, `sink` takes what was made
   and says whether to go on. The pieces are gathered into stretches of a megabyte, each packed by itself (so
   nothing is found that was seen more than a stretch ago, which costs little), and what each made is given
   on at once. False where the sink said to stop. */
bool nv_deflate_compress_through(void *source, void *sink, int64_t level) {
    enum { STRETCH = 1 << 20 };
    Packer p;
    packer(&p, level);
    unsigned char *gathered = room(STRETCH);
    NvBytes *piece = NULL; int64_t at = 0;                  /* the piece being read, and how far into it */
    bool ok = true;
    for (int last = 0; !last && ok; ) {
        int64_t n = 0;
        while (n < STRETCH) {
            if (!piece || at == piece->len) { piece = (NvBytes *)((Give)((NvClosure *)source)->fn)(source); at = 0; if (!piece) break; }
            int64_t k = piece->len - at < STRETCH - n ? piece->len - at : STRETCH - n;
            memcpy(gathered + n, piece->data + at, (size_t)k);
            n += k; at += k;
        }
        last = piece == NULL;
        pack(&p, gathered, n, last);
        if (last) to_byte(&p.w);
        if (p.w.n > 0) ok = ((Take)((NvClosure *)sink)->fn)(sink, NV_W(nv_bytes_from(p.w.o, p.w.n))) != 0;
        p.w.n = 0;                                          /* the bits of an unfinished byte stay for the next */
    }
    free(gathered);
    unpacker(&p);
    return ok;
}

/* Adler-32, the checksum of zlib. */
int64_t nv_deflate_adler32(NvBytes *b) {
    uint32_t a = 1, s = 0;
    for (int64_t i = 0; i < b->len; ) {
        int64_t stop = i + 5552 < b->len ? i + 5552 : b->len;   /* as many as can be added before either sum is reduced */
        for (; i < stop; i++) { a += b->data[i]; s += a; }
        a %= 65521; s %= 65521;
    }
    return (int64_t)(s << 16 | a);
}
