// Sieve of Eratosthenes: counts the primes up to LIMIT and prints the largest.
public final class Main {
    static final int LIMIT = 50000000;

    public static void main(String[] args) {
        boolean[] prime = new boolean[LIMIT + 1];
        java.util.Arrays.fill(prime, true);
        for (long i = 2; i * i <= LIMIT; i++) {
            if (prime[(int) i]) {
                for (long j = i * i; j <= LIMIT; j += i) prime[(int) j] = false;
            }
        }
        long count = 0, largest = 0;
        for (int n = 2; n <= LIMIT; n++) {
            if (prime[n]) { count++; largest = n; }
        }
        System.out.println(count);
        System.out.println(largest);
    }
}
