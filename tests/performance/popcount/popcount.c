// Population count: adds up the set bits of COUNT pseudo-random 64-bit integers.
#include <stdint.h>
#include <stdio.h>

#define COUNT 500000000

int main(void) {
    uint64_t x = 1;
    long total = 0;
    for (long i = 0; i < COUNT; i++) {
        x = x * 6364136223846793005ULL + 1442695040888963407ULL;
        total += __builtin_popcountll(x);
    }
    printf("%ld\n", total);
    return 0;
}
