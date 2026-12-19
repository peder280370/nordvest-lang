// Mandelbrot: counts the points of a SIZE x SIZE grid over [-1.5, 0.5] x [-1, 1] that stay bounded.
public final class Main {
    static final int SIZE = 3000;
    static final int LIMIT = 100;

    public static void main(String[] args) {
        long inside = 0;
        for (int py = 0; py < SIZE; py++) {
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
        }
        System.out.println(inside);
    }
}
