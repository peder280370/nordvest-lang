// Word frequency: counts WORDS pseudo-random words from a vocabulary of VOCABULARY
// in a map from string to int, then looks every word up to find the most frequent.
// C has no map: this one is open addressing with linear probing and FNV-1a.
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define WORDS 3000000
#define VOCABULARY 100000
#define SLOTS (1 << 18)

typedef struct { char *key; long count; } Entry;

static Entry table[SLOTS];
static long entries = 0;

static Entry *find(const char *key) {
    uint64_t h = 1469598103934665603ULL;
    for (const char *p = key; *p; p++) { h ^= (unsigned char)*p; h *= 1099511628211ULL; }
    size_t i = (size_t)(h & (SLOTS - 1));
    while (table[i].key != NULL && strcmp(table[i].key, key) != 0) i = (i + 1) & (SLOTS - 1);
    return &table[i];
}

int main(void) {
    char word[32];
    long seed = 42;
    for (long i = 0; i < WORDS; i++) {
        seed = (seed * 1103515245 + 12345) & 2147483647;
        long a = (seed >> 8) % VOCABULARY;
        seed = (seed * 1103515245 + 12345) & 2147483647;
        long b = (seed >> 8) % VOCABULARY;
        snprintf(word, sizeof word, "w%ld", a < b ? a : b);
        Entry *e = find(word);
        if (e->key == NULL) { e->key = strdup(word); entries++; }
        e->count++;
    }
    long best = 0, bestCount = 0;
    for (long k = 0; k < VOCABULARY; k++) {
        snprintf(word, sizeof word, "w%ld", k);
        long n = find(word)->count;
        if (n > bestCount) { best = k; bestCount = n; }
    }
    printf("%ld\nw%ld %ld\n", entries, best, bestCount);
    return 0;
}
