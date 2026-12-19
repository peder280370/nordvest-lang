// Sieve of Eratosthenes: counts the primes up to LIMIT and prints the largest.
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define LIMIT 50000000

int main(void) {
    bool *prime = malloc(LIMIT + 1);
    memset(prime, true, LIMIT + 1);
    for (long i = 2; i * i <= LIMIT; i++) {
        if (prime[i]) {
            for (long j = i * i; j <= LIMIT; j += i) prime[j] = false;
        }
    }
    long count = 0, largest = 0;
    for (long n = 2; n <= LIMIT; n++) {
        if (prime[n]) { count++; largest = n; }
    }
    printf("%ld\n%ld\n", count, largest);
    return 0;
}
