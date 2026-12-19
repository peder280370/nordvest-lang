// Parallel Mandelbrot: counts the bounded points of a SIZE x SIZE grid, rows on all cores.
import java.util.stream.IntStream;

public final class Main {
    static final int SIZE = 6000;
    static final int LIMIT = 100;

    static long row(int py) {
        long inside = 0;
        double ci = 2.0 * (double) py / (double) SIZE - 1.0;
        for (int px = 0; px < SIZE; px++) {
            double cr = 2.0 * (double) px / (double) SIZE - 1.5;
            double zr = 0.0, zi = 0.0;
            int i = 0;
            while (i < LIMIT && zr * zr + zi * zi <= 4.0) {
                double t = zr * zr - zi * zi + cr;
                zi = 2.0 * zr * zi + ci;
                zr = t;
                i++;
            }
            if (zr * zr + zi * zi <= 4.0) inside++;
        }
        return inside;
    }

    public static void main(String[] args) {
        System.out.println(IntStream.range(0, SIZE).parallel().mapToLong(Main::row).sum());
    }
}
