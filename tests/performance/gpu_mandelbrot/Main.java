// Mandelbrot in single precision, the rows on all cores: the steps each point of a
// SIZE x SIZE picture takes to leave, and the sum of them.
import java.util.stream.IntStream;

public class Main {
    static final int SIZE = 4096;
    static final int LIMIT = 2000;

    static int escape(float cx, float cy) {
        float x = 0.0f, y = 0.0f;
        int i = 0;
        while (i < LIMIT && x * x + y * y <= 4.0f) {
            float t = x * x - y * y + cx;
            y = 2.0f * x * y + cy;
            x = t;
            i++;
        }
        return i;
    }

    public static void main(String[] args) {
        int[] picture = new int[SIZE * SIZE];
        IntStream.range(0, SIZE).parallel().forEach(y -> {
            for (int x = 0; x < SIZE; x++)
                picture[y * SIZE + x] = escape(3.0f * (float) x / (float) SIZE - 2.0f, 3.0f * (float) y / (float) SIZE - 1.5f);
        });
        long steps = 0;
        for (int v : picture) steps += v;
        System.out.println(steps);
    }
}
