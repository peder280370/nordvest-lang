// Population count: adds up the set bits of COUNT pseudo-random 64-bit integers.
public final class Main {
    static final int COUNT = 500000000;

    public static void main(String[] args) {
        long x = 1;
        long total = 0;
        for (int i = 0; i < COUNT; i++) {
            x = x * 6364136223846793005L + 1442695040888963407L;
            total += Long.bitCount(x);
        }
        System.out.println(total);
    }
}
