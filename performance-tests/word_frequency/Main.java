// Word frequency: counts WORDS pseudo-random words from a vocabulary of VOCABULARY
// in a map from string to int, then looks every word up to find the most frequent.
import java.util.HashMap;

public final class Main {
    static final int WORDS = 3000000;
    static final int VOCABULARY = 100000;

    public static void main(String[] args) {
        HashMap<String, Integer> counts = new HashMap<>();
        long seed = 42;
        for (int i = 0; i < WORDS; i++) {
            seed = (seed * 1103515245 + 12345) & 2147483647;
            long a = (seed >> 8) % VOCABULARY;
            seed = (seed * 1103515245 + 12345) & 2147483647;
            long b = (seed >> 8) % VOCABULARY;
            counts.merge("w" + (a < b ? a : b), 1, Integer::sum);
        }
        long best = 0, bestCount = 0;
        for (int k = 0; k < VOCABULARY; k++) {
            int n = counts.getOrDefault("w" + k, 0);
            if (n > bestCount) { best = k; bestCount = n; }
        }
        System.out.println(counts.size());
        System.out.println("w" + best + " " + bestCount);
    }
}
