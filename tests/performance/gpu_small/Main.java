// The case a graphics processor loses: a plate so small that starting a kernel costs more than its work.
// Heat spreading over a SIZE x SIZE plate, STEPS times, in single precision: each cell
// becomes the mean of its four neighbours, and the rim keeps its heat.
import java.util.stream.IntStream;

public class Main {
    static final int SIZE = 64;
    static final int STEPS = 3000;
    static final boolean THREADS = false;

    static void row(float[] plate, float[] next, int y) {
        for (int x = 0; x < SIZE; x++) {
            int at = y * SIZE + x;
            if (x == 0 || y == 0 || x == SIZE - 1 || y == SIZE - 1) next[at] = plate[at];
            else next[at] = 0.25f * (plate[at - 1] + plate[at + 1] + plate[at - SIZE] + plate[at + SIZE]);
        }
    }

    public static void main(String[] args) {
        float[] plate = new float[SIZE * SIZE], next = new float[SIZE * SIZE];
        for (int x = 0; x < SIZE; x++) plate[x] = 100.0f;
        for (int step = 0; step < STEPS; step++) {
            final float[] from = plate, to = next;
            if (THREADS) IntStream.range(0, SIZE).parallel().forEach(y -> row(from, to, y));
            else for (int y = 0; y < SIZE; y++) row(from, to, y);
            plate = to;
            next = from;
        }
        double total = 0.0;
        for (float v : plate) total += v;
        System.out.println((double) Math.round(total));
        System.out.println((double) Math.round((double) plate[3 * SIZE + SIZE / 2] * 1000.0));
    }
}
