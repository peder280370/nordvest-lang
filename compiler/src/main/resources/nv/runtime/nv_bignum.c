/* nv_bignum.c — whole numbers of any size (std.bignum).
 *
 * Portable C11: the C standard library and nv_runtime.h only.
 *
 * A BigInt of std.bignum keeps one NvBig: a sign and the magnitude as limbs of 32 bits, the least
 * significant first, with no zero limb at the top (so zero has no limbs, and is never negative).
 * A number is never changed once a function here has returned it, so two BigInts may keep one.
 * The limbs are in the object itself, which holds no reference: it is atomic memory.
 *
 * Work space that lives no longer than a call is malloc's.
 */
#include "nv_runtime.h"
#include <math.h>
#include <stdlib.h>
#include <string.h>

typedef struct NvBig { NvHeader h; int64_t neg; int64_t n; uint32_t d[]; } NvBig;
const NvType nv_type_big = { "BigStore", NULL, NV_T_BUILTIN, 0, NULL, NULL, NULL, 0, NULL };

typedef uint32_t limb;

static NvBig *big(int64_t n) {
    NvBig *b = nv_alloc_atomic((int64_t)sizeof(NvBig) + n * (int64_t)sizeof(limb));
    b->h.rc = 1; b->h.type = &nv_type_big; b->neg = 0; b->n = n;
    return b;
}
/* Drop the zero limbs at the top, and the sign of zero. */
static NvBig *trim(NvBig *b) {
    while (b->n > 0 && b->d[b->n - 1] == 0) b->n--;
    if (b->n == 0) b->neg = 0;
    return b;
}
static limb *work(int64_t n) {
    limb *p = calloc((size_t)(n > 0 ? n : 1), sizeof(limb));
    if (!p) nv_panic_c("out of memory in a BigInt");
    return p;
}

/* ── magnitudes ─────────────────────────────────────────────────────────── */

static int64_t mlen(const limb *a, int64_t n) { while (n > 0 && a[n - 1] == 0) n--; return n; }
static int mcmp(const limb *a, int64_t an, const limb *b, int64_t bn) {
    if (an != bn) return an < bn ? -1 : 1;
    for (int64_t i = an - 1; i >= 0; i--) if (a[i] != b[i]) return a[i] < b[i] ? -1 : 1;
    return 0;
}
/* r[0..an] = a + b, where an ≥ bn. r may be a. */
static void madd(limb *r, const limb *a, int64_t an, const limb *b, int64_t bn) {
    uint64_t c = 0;
    for (int64_t i = 0; i < an; i++) { c += (uint64_t)a[i] + (i < bn ? b[i] : 0); r[i] = (limb)c; c >>= 32; }
    r[an] = (limb)c;
}
/* r[0..an) = a - b, where a ≥ b. r may be a. */
static void msub(limb *r, const limb *a, int64_t an, const limb *b, int64_t bn) {
    int64_t c = 0;
    for (int64_t i = 0; i < an; i++) { c += (int64_t)a[i] - (i < bn ? b[i] : 0); r[i] = (limb)c; c >>= 32; }
}
/* r[0..an+bn) += a * b, by the school method; the caller has made r zero where a product is wanted. */
static void school(limb *r, const limb *a, int64_t an, const limb *b, int64_t bn) {
    for (int64_t i = 0; i < an; i++) {
        uint64_t c = 0, x = a[i];
        if (x == 0) continue;
        for (int64_t j = 0; j < bn; j++) { c += x * b[j] + r[i + j]; r[i + j] = (limb)c; c >>= 32; }
        for (int64_t k = i + bn; c; k++) { c += r[k]; r[k] = (limb)c; c >>= 32; }
    }
}

/* Below this many limbs the school method is the faster. */
#define KARATSUBA 40
/* How much work space kmul needs for n limbs. */
static int64_t kroom(int64_t n) { return 4 * n + 1024; }
/* r[0..2n) = a[0..n) * b[0..n), by Karatsuba: three products of half the size in place of four. */
static void kmul(limb *r, const limb *a, const limb *b, int64_t n, limb *t) {
    if (n < KARATSUBA) { memset(r, 0, (size_t)(2 * n) * sizeof(limb)); school(r, a, n, b, n); return; }
    int64_t h = n / 2, m = n - h, w = m + 1;        /* the low h limbs and the high m, m ≥ h; a sum of halves has w */
    limb *sa = t, *sb = t + w, *p = t + 2 * w, *rest = t + 4 * w;
    kmul(r, a, b, h, rest);                         /* low × low */
    kmul(r + 2 * h, a + h, b + h, m, rest);         /* high × high */
    madd(sa, a + h, m, a, h);
    madd(sb, b + h, m, b, h);
    kmul(p, sa, sb, w, rest);                       /* (low + high) × (low + high) */
    msub(p, p, 2 * w, r, 2 * h);
    msub(p, p, 2 * w, r + 2 * h, 2 * m);            /* what is left is low × high + high × low */
    int64_t room = 2 * n - h, take = 2 * w < room ? 2 * w : room;
    uint64_t c = 0;
    for (int64_t i = 0; i < take; i++) { c += (uint64_t)r[h + i] + p[i]; r[h + i] = (limb)c; c >>= 32; }
    for (int64_t i = h + take; c && i < 2 * n; i++) { c += r[i]; r[i] = (limb)c; c >>= 32; }
}
/* r[0..an+bn) = a * b; r is neither. */
static void mmul(limb *r, const limb *a, int64_t an, const limb *b, int64_t bn) {
    if (an < bn) { const limb *x = a; a = b; b = x; int64_t k = an; an = bn; bn = k; }
    memset(r, 0, (size_t)(an + bn) * sizeof(limb));
    if (bn < KARATSUBA) { school(r, a, an, b, bn); return; }
    /* a in pieces as long as b, each multiplied by Karatsuba */
    limb *t = work(kroom(bn) + 3 * bn), *piece = t + kroom(bn), *prod = piece + bn;
    for (int64_t at = 0; at < an; at += bn) {
        int64_t k = an - at < bn ? an - at : bn;
        memcpy(piece, a + at, (size_t)k * sizeof(limb));
        memset(piece + k, 0, (size_t)(bn - k) * sizeof(limb));
        kmul(prod, piece, b, bn, t);
        uint64_t c = 0;
        for (int64_t i = 0; i < k + bn; i++) { c += (uint64_t)r[at + i] + prod[i]; r[at + i] = (limb)c; c >>= 32; }
    }
    free(t);
}
/* a = a * m + add, over n limbs; gives what does not fit. */
static limb mscale(limb *a, int64_t n, limb m, limb add) {
    uint64_t c = add;
    for (int64_t i = 0; i < n; i++) { c += (uint64_t)a[i] * m; a[i] = (limb)c; c >>= 32; }
    return (limb)c;
}
/* a = a / by, over n limbs; gives the remainder. */
static limb mshort(limb *a, int64_t n, limb by) {
    uint64_t r = 0;
    for (int64_t i = n - 1; i >= 0; i--) { r = r << 32 | a[i]; a[i] = (limb)(r / by); r %= by; }
    return (limb)r;
}
static int top_zeros(limb x) { int s = 0; while (!(x & 0x80000000u)) { x <<= 1; s++; } return s; }
/* q[0..an-bn] = a / b and r[0..bn) = a mod b, of magnitudes, where an ≥ bn ≥ 1 and b's top limb is not zero.
   Knuth's algorithm D (The Art of Computer Programming, 4.3.1). */
static void mdivmod(limb *q, limb *r, const limb *a, int64_t an, const limb *b, int64_t bn) {
    if (bn == 1) {
        memcpy(q, a, (size_t)an * sizeof(limb));
        r[0] = mshort(q, an, b[0]);
        return;
    }
    int s = top_zeros(b[bn - 1]);
    limb *u = work(an + 1 + bn), *v = u + an + 1;
    /* shifted so that the top bit of the divisor is set: then each guessed digit is at most 2 too large */
    for (int64_t i = bn - 1; i > 0; i--) v[i] = s ? b[i] << s | b[i - 1] >> (32 - s) : b[i];
    v[0] = b[0] << s;
    u[an] = s ? a[an - 1] >> (32 - s) : 0;
    for (int64_t i = an - 1; i > 0; i--) u[i] = s ? a[i] << s | a[i - 1] >> (32 - s) : a[i];
    u[0] = a[0] << s;
    for (int64_t j = an - bn; j >= 0; j--) {
        uint64_t top = (uint64_t)u[j + bn] << 32 | u[j + bn - 1];
        uint64_t qh = top / v[bn - 1], rh = top % v[bn - 1];
        while (qh >> 32 || qh * v[bn - 2] > (rh << 32 | u[j + bn - 2])) {
            qh--; rh += v[bn - 1];
            if (rh >> 32) break;
        }
        int64_t borrow = 0; uint64_t carry = 0;
        for (int64_t i = 0; i < bn; i++) {
            carry += qh * v[i];
            borrow += (int64_t)u[i + j] - (int64_t)(limb)carry;
            u[i + j] = (limb)borrow; borrow >>= 32; carry >>= 32;
        }
        borrow += (int64_t)u[j + bn] - (int64_t)carry;
        u[j + bn] = (limb)borrow; borrow >>= 32;
        if (borrow < 0) {                           /* the guess was one too large: add the divisor back */
            qh--;
            uint64_t c = 0;
            for (int64_t i = 0; i < bn; i++) { c += (uint64_t)u[i + j] + v[i]; u[i + j] = (limb)c; c >>= 32; }
            u[j + bn] += (limb)c;
        }
        q[j] = (limb)qh;
    }
    for (int64_t i = 0; i < bn; i++) r[i] = s ? u[i] >> s | (limb)((uint64_t)u[i + 1] << (32 - s)) : u[i];
    free(u);
}

/* ── signed numbers ─────────────────────────────────────────────────────── */

static const NvBig ZERO = { { 1, &nv_type_big }, 0, 0 };
static NvBig *zero(void) { return (NvBig *)&ZERO; }
static NvBig *of_u64(uint64_t v, int neg) {
    NvBig *b = big(2);
    b->d[0] = (limb)v; b->d[1] = (limb)(v >> 32); b->neg = neg;
    return trim(b);
}
static NvBig *copy(const NvBig *a, int neg) {
    NvBig *b = big(a->n);
    memcpy(b->d, a->d, (size_t)a->n * sizeof(limb));
    b->neg = a->n ? neg : 0;
    return b;
}
/* The sum of two magnitudes, or their difference, with the sign given to the larger. */
static NvBig *plus(const NvBig *a, int aneg, const NvBig *b, int bneg) {
    if (aneg == bneg) {
        if (a->n < b->n) { const NvBig *x = a; a = b; b = x; }
        NvBig *r = big(a->n + 1);
        madd(r->d, a->d, a->n, b->d, b->n); r->neg = aneg;
        return trim(r);
    }
    int c = mcmp(a->d, a->n, b->d, b->n);
    if (c == 0) return zero();
    if (c < 0) { const NvBig *x = a; a = b; b = x; aneg = bneg; }
    NvBig *r = big(a->n);
    msub(r->d, a->d, a->n, b->d, b->n); r->neg = aneg;
    return trim(r);
}
/* The quotient and remainder with the quotient rounded towards zero, so the remainder has the sign of a. */
static void divide(const NvBig *a, const NvBig *b, NvBig **q, NvBig **r) {
    if (b->n == 0) nv_panic_c("a BigInt was divided by zero");
    if (mcmp(a->d, a->n, b->d, b->n) < 0) { if (q) *q = zero(); if (r) *r = (NvBig *)a; return; }
    NvBig *qq = big(a->n - b->n + 1), *rr = big(b->n);
    mdivmod(qq->d, rr->d, a->d, a->n, b->d, b->n);
    qq->neg = a->neg != b->neg; rr->neg = a->neg;
    if (q) *q = trim(qq);
    if (r) *r = trim(rr);
}

NvBig *nv_big_zero(void) { return zero(); }
NvBig *nv_big_of_int(int64_t v) { return v < 0 ? of_u64(0 - (uint64_t)v, 1) : of_u64((uint64_t)v, 0); }
int64_t nv_big_sign(NvBig *a) { return a->n == 0 ? 0 : a->neg ? -1 : 1; }
bool nv_big_odd(NvBig *a) { return a->n > 0 && (a->d[0] & 1); }
NvBig *nv_big_neg(NvBig *a) { return a->n == 0 ? a : copy(a, !a->neg); }
NvBig *nv_big_abs(NvBig *a) { return a->neg ? copy(a, 0) : a; }
int64_t nv_big_cmp(NvBig *a, NvBig *b) {
    if (a->neg != b->neg) return a->neg ? -1 : 1;
    int c = mcmp(a->d, a->n, b->d, b->n);
    return a->neg ? -c : c;
}
NvBig *nv_big_add(NvBig *a, NvBig *b) { return plus(a, (int)a->neg, b, (int)b->neg); }
NvBig *nv_big_sub(NvBig *a, NvBig *b) { return plus(a, (int)a->neg, b, b->n ? !b->neg : 0); }
NvBig *nv_big_mul(NvBig *a, NvBig *b) {
    if (a->n == 0 || b->n == 0) return zero();
    NvBig *r = big(a->n + b->n);
    mmul(r->d, a->d, a->n, b->d, b->n); r->neg = a->neg != b->neg;
    return trim(r);
}
/* The quotient rounded towards zero, and what is left, which has the sign of a. */
NvBig *nv_big_quot(NvBig *a, NvBig *b) { NvBig *q; divide(a, b, &q, NULL); return q; }
NvBig *nv_big_rem(NvBig *a, NvBig *b) { NvBig *r; divide(a, b, NULL, &r); return r; }
/* The quotient rounded down, as ÷ on an int is. */
NvBig *nv_big_div(NvBig *a, NvBig *b) {
    NvBig *q, *r; divide(a, b, &q, &r);
    return r->n && a->neg != b->neg ? plus(q, (int)q->neg, of_u64(1, 0), 1) : q;
}
/* What is left of the division that rounds down: it has the sign of b. */
NvBig *nv_big_mod(NvBig *a, NvBig *b) {
    NvBig *r; divide(a, b, NULL, &r);
    return r->n && a->neg != b->neg ? nv_big_add(r, b) : r;
}
NvBig *nv_big_pow(NvBig *a, int64_t e) {
    if (e < 0) nv_panic_c("a BigInt was raised to a negative power");
    NvBig *r = of_u64(1, 0);
    for (NvBig *sq = a; e; e >>= 1) {
        if (e & 1) r = nv_big_mul(r, sq);
        if (e >> 1) sq = nv_big_mul(sq, sq);
    }
    return r;
}
/* a^e mod m, from 0 up to m, for e ≥ 0 and m > 0. */
NvBig *nv_big_modpow(NvBig *a, NvBig *e, NvBig *m) {
    if (e->neg) nv_panic_c("modPow was given a negative power");
    if (m->n == 0 || m->neg) nv_panic_c("modPow was given a modulus that is not positive");
    NvBig *r = nv_big_mod(of_u64(1, 0), m), *sq = nv_big_mod(a, m);
    for (int64_t i = 0; i < e->n * 32; i++) {
        if (e->d[i / 32] >> (i % 32) & 1) r = nv_big_rem(nv_big_mul(r, sq), m);
        sq = nv_big_rem(nv_big_mul(sq, sq), m);
    }
    return r;
}
int64_t nv_big_bit_length(NvBig *a) {
    if (a->n == 0) return 0;
    return a->n * 32 - top_zeros(a->d[a->n - 1]);
}
NvBig *nv_big_shl(NvBig *a, int64_t k) {
    if (k < 0) nv_panic_c("a BigInt was shifted by a negative count");
    if (a->n == 0 || k == 0) return a;
    int64_t whole = k / 32; int s = (int)(k % 32);
    NvBig *r = big(a->n + whole + 1);
    memset(r->d, 0, (size_t)r->n * sizeof(limb));
    for (int64_t i = 0; i < a->n; i++) {
        r->d[i + whole] |= a->d[i] << s;
        if (s) r->d[i + whole + 1] = a->d[i] >> (32 - s);
    }
    r->neg = a->neg;
    return trim(r);
}
/* Shifted right, rounding down: -1 shifted by anything is -1, as it is for an int. */
NvBig *nv_big_shr(NvBig *a, int64_t k) {
    if (k < 0) nv_panic_c("a BigInt was shifted by a negative count");
    if (a->n == 0 || k == 0) return a;
    int64_t whole = k / 32; int s = (int)(k % 32);
    bool lost = false;
    for (int64_t i = 0; i < whole && i < a->n && !lost; i++) lost = a->d[i] != 0;
    if (whole >= a->n) return a->neg ? nv_big_of_int(-1) : zero();
    if (s && (a->d[whole] & ((1u << s) - 1))) lost = true;
    NvBig *r = big(a->n - whole);
    for (int64_t i = 0; i < r->n; i++) {
        r->d[i] = a->d[i + whole] >> s;
        if (s && i + whole + 1 < a->n) r->d[i] |= a->d[i + whole + 1] << (32 - s);
    }
    r->neg = a->neg; trim(r);
    return a->neg && lost ? plus(r, (int)r->neg, of_u64(1, 0), 1) : r;
}
/* Limb i of a number as two's complement writes it, with as many limbs of its sign above as are asked for:
   `carry` goes from one limb to the next, and starts as 1. */
static limb twos(const NvBig *a, int64_t i, limb *carry) {
    limb d = i < a->n ? a->d[i] : 0;
    if (!a->neg) return d;
    uint64_t v = (uint64_t)(limb)~d + *carry;
    *carry = (limb)(v >> 32);
    return (limb)v;
}
/* `&` (0), `|` (1) and `⊕` (2) of two numbers, each as two's complement of unbounded width: -1 is all ones. */
NvBig *nv_big_bits(NvBig *a, NvBig *b, int64_t op) {
    int64_t n = (a->n > b->n ? a->n : b->n) + 1;
    NvBig *r = big(n);
    limb ca = 1, cb = 1;
    for (int64_t i = 0; i < n; i++) {
        limb x = twos(a, i, &ca), y = twos(b, i, &cb);
        r->d[i] = op == 0 ? x & y : op == 1 ? x | y : x ^ y;
    }
    /* The top limb is all sign: a result below zero is turned back into its size. */
    if (r->d[n - 1] & 0x80000000u) {
        limb carry = 1;
        for (int64_t i = 0; i < n; i++) { uint64_t v = (uint64_t)(limb)~r->d[i] + carry; r->d[i] = (limb)v; carry = (limb)(v >> 32); }
        r->neg = 1;
    }
    return trim(r);
}
bool nv_big_fits(NvBig *a) {
    if (a->n > 2) return false;
    uint64_t v = (a->n > 0 ? a->d[0] : 0) | (uint64_t)(a->n > 1 ? a->d[1] : 0) << 32;
    return a->neg ? v <= (uint64_t)1 << 63 : v < (uint64_t)1 << 63;
}
/* The low 64 bits, as an int that wraps: the value itself where it fits. */
int64_t nv_big_low(NvBig *a) {
    uint64_t v = (a->n > 0 ? a->d[0] : 0) | (uint64_t)(a->n > 1 ? a->d[1] : 0) << 32;
    return (int64_t)(a->neg ? 0 - v : v);
}
/* The nearest float, and an infinity for what is beyond them. */
double nv_big_to_float(NvBig *a) {
    if (a->n == 0) return 0.0;
    int64_t bits = nv_big_bit_length(a), drop = bits > 64 ? bits - 64 : 0;
    uint64_t m = 0;
    for (int64_t i = a->n - 1; i >= 0 && i >= drop / 32 - 1; i--) {
        int64_t at = i * 32 - drop;                 /* where this limb's lowest bit lands */
        if (at >= 0) m |= (uint64_t)a->d[i] << at;
        else if (at > -32) m |= (uint64_t)a->d[i] >> -at;
    }
    bool lost = false;                              /* a bit below the 64 kept decides a tie */
    for (int64_t i = 0; i < drop / 32 && !lost; i++) lost = a->d[i] != 0;
    if (drop % 32 && (a->d[drop / 32] & ((1u << (drop % 32)) - 1))) lost = true;
    if (lost) m |= 1;
    double x = ldexp((double)m, (int)(drop > 100000 ? 100000 : drop));
    return a->neg ? -x : x;
}
/* The whole part of a float; NULL for one that is no number or has no end. */
NvBig *nv_big_of_float(double x) {
    if (x != x || x - x != 0.0) return NULL;
    int e; double f = frexp(fabs(x), &e);           /* |x| = f * 2^e, f in [0.5, 1[ */
    if (e <= 0) return zero();
    uint64_t m = (uint64_t)ldexp(f, 53);            /* 53 bits, exactly */
    NvBig *r = of_u64(m, 0);
    r = e >= 53 ? nv_big_shl(r, e - 53) : nv_big_shr(r, 53 - e);
    return x < 0 && r->n ? copy(r, 1) : r;
}
int64_t nv_big_hash(NvBig *a) {
    uint64_t h = 1469598103934665603ull ^ (uint64_t)a->neg;
    for (int64_t i = 0; i < a->n; i++) { h ^= a->d[i]; h *= 1099511628211ull; }
    return (int64_t)h;
}

/* ── text and bytes ─────────────────────────────────────────────────────── */

static int digit_of(char c) {
    if (c >= '0' && c <= '9') return c - '0';
    if (c >= 'a' && c <= 'z') return c - 'a' + 10;
    if (c >= 'A' && c <= 'Z') return c - 'A' + 10;
    return 99;
}
/* The largest power of the radix that a limb holds, and how many digits that is. */
static limb chunk_of(int64_t radix, int *digits) {
    uint64_t p = (uint64_t)radix; int k = 1;
    while (p * (uint64_t)radix <= 0xFFFFFFFFull) { p *= (uint64_t)radix; k++; }
    *digits = k;
    return (limb)p;
}
/* A number written in a radix from 2 to 36, with a sign in front or none; NULL for anything else. */
NvBig *nv_big_parse(NvStr *s, int64_t radix) {
    if (radix < 2 || radix > 36) nv_panic_c("a BigInt is written in a radix from 2 to 36");
    int64_t i = 0; int neg = 0;
    if (s->len > 0 && (s->data[0] == '-' || s->data[0] == '+')) { neg = s->data[0] == '-'; i = 1; }
    if (i >= s->len) return NULL;
    for (int64_t k = i; k < s->len; k++) if (digit_of(s->data[k]) >= radix) return NULL;
    int per; chunk_of(radix, &per);
    /* a digit is at most log2(36) < 5.17 bits */
    NvBig *r = big((s->len - i) * 6 / 32 + 2);
    memset(r->d, 0, (size_t)r->n * sizeof(limb));
    int64_t used = 0;
    while (i < s->len) {                            /* as many digits at a time as a limb holds */
        limb v = 0, scale = 1;
        for (int k = 0; k < per && i < s->len; k++, i++) { v = v * (limb)radix + (limb)digit_of(s->data[i]); scale *= (limb)radix; }
        limb over = mscale(r->d, used, scale, v);
        if (over) r->d[used++] = over;
    }
    r->neg = neg;
    return trim(r);
}
NvStr *nv_big_to_str(NvBig *a, int64_t radix) {
    if (radix < 2 || radix > 36) nv_panic_c("a BigInt is written in a radix from 2 to 36");
    if (a->n == 0) return nv_str_new("0", 1);
    int per; limb chunk = chunk_of(radix, &per);
    int64_t n = a->n, room = a->n * 32 + 2, at = room;       /* a bit is at most a digit */
    limb *t = work(n);
    char *out = malloc((size_t)room);
    if (!out) nv_panic_c("out of memory in a BigInt");
    memcpy(t, a->d, (size_t)n * sizeof(limb));
    while (n > 0) {
        limb r = mshort(t, n, chunk);
        n = mlen(t, n);
        for (int k = 0; k < per && (n > 0 || r > 0); k++) { out[--at] = "0123456789abcdefghijklmnopqrstuvwxyz"[r % (limb)radix]; r /= (limb)radix; }
    }
    if (a->neg) out[--at] = '-';
    NvStr *s = nv_str_new(out + at, room - at);
    free(t); free(out);
    return s;
}
/* The magnitude, most significant byte first, with no zero byte in front; zero is one zero byte. */
NvBytes *nv_big_to_bytes(NvBig *a) {
    NvBytes *out = nv_bytes_new();
    bool begun = false;
    for (int64_t i = a->n * 4 - 1; i >= 0; i--) {
        unsigned char c = (unsigned char)(a->d[i / 4] >> (i % 4 * 8));
        if (c || begun) { nv_bytes_add(out, &c, 1); begun = true; }
    }
    if (!begun) { unsigned char c = 0; nv_bytes_add(out, &c, 1); }
    return out;
}
NvBig *nv_big_of_bytes(NvBytes *b, bool negative) {
    NvBig *r = big((b->len + 3) / 4);
    memset(r->d, 0, (size_t)r->n * sizeof(limb));
    for (int64_t i = 0; i < b->len; i++) {
        int64_t k = b->len - 1 - i;                 /* the place of this byte, counted from the low end */
        r->d[k / 4] |= (limb)b->data[i] << (k % 4 * 8);
    }
    r->neg = negative;
    return trim(r);
}
