// Bytecode interpreter: a register machine with eleven instructions runs a program
// that adds up the lengths of the Collatz sequences of 1 to LIMIT.
// An instruction is four integers: operation, a, b, c.
public final class Main {
    static final int LIMIT = 300000;

    static long run(long[] code) {
        long[] r = new long[8];
        int pc = 0;
        for (;;) {
            int at = pc * 4;
            int a = (int) code[at + 1], b = (int) code[at + 2], c = (int) code[at + 3];
            pc++;
            switch ((int) code[at]) {
                case 0: r[a] = b; break;
                case 1: r[a] = r[b]; break;
                case 2: r[a] = r[b] + r[c]; break;
                case 3: r[a] = r[b] * r[c]; break;
                case 4: r[a] = r[b] / r[c]; break;
                case 5: r[a] = r[b] % r[c]; break;
                case 6: if (r[a] == r[b]) pc = c; break;
                case 7: if (r[a] < r[b]) pc = c; break;
                case 8: pc = a; break;
                default: return r[2];
            }
        }
    }

    public static void main(String[] args) {
        long[] code = {
            0, 0, 1, 0,
            0, 1, LIMIT, 0,
            0, 2, 0, 0,
            0, 4, 1, 0,
            0, 5, 2, 0,
            0, 6, 3, 0,
            1, 3, 0, 0,
            6, 3, 4, 16,
            5, 7, 3, 5,
            6, 7, 4, 12,
            4, 3, 3, 5,
            8, 14, 0, 0,
            3, 3, 3, 6,
            2, 3, 3, 4,
            2, 2, 2, 4,
            8, 7, 0, 0,
            2, 0, 0, 4,
            7, 0, 1, 6,
            9, 0, 0, 0,
        };
        System.out.println(run(code));
    }
}
