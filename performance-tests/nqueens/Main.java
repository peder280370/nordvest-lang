// N queens: counts the ways to place N queens on an N x N board so that none attacks
// another. Columns and diagonals under attack are bit sets.
public final class Main {
    static final int N = 15;

    static long place(long columns, long left, long right, long all) {
        if (columns == all) return 1;
        long count = 0;
        long open = all - ((columns | left | right) & all);
        while (open != 0) {
            long bit = open & -open;
            open -= bit;
            count += place(columns | bit, ((left | bit) << 1) & all, (right | bit) >> 1, all);
        }
        return count;
    }

    public static void main(String[] args) {
        System.out.println(place(0, 0, 0, (1L << N) - 1));
    }
}
