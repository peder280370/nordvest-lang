/* A single-header library in the usual style, used by ../low_c_include.nv:
   the functions are defined only where TINY_CLAMP_IMPLEMENTATION is set. */
#ifndef TINY_CLAMP_H
#define TINY_CLAMP_H
#include <stdint.h>
int64_t tiny_clamp(int64_t v, int64_t lo, int64_t hi);
double tiny_mix(double a, double b, double t);
#ifdef TINY_CLAMP_IMPLEMENTATION
int64_t tiny_clamp(int64_t v, int64_t lo, int64_t hi) { return v < lo ? lo : v > hi ? hi : v; }
double tiny_mix(double a, double b, double t) { return a + (b - a) * t; }
#endif
#endif
