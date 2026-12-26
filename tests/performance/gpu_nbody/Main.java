// Gravity between every pair of N bodies, STEPS times, in single precision: the bodies
// are shared out over all cores. A body is four floats: where it is, and its mass.
import java.util.stream.IntStream;

public class Main {
    static final int N = 32768;
    static final int STEPS = 10;
    static final float DT = 0.01f;

    public static void main(String[] args) {
        float[] pos = new float[4 * N], vel = new float[4 * N], acc = new float[4 * N];
        long seed = 42;
        for (int i = 0; i < N; i++) {
            for (int k = 0; k < 3; k++) {
                seed = (seed * 1103515245L + 12345L) % 2147483648L;
                pos[4 * i + k] = (float) (seed / 1024 % 2048) / 1024.0f - 1.0f;
            }
            pos[4 * i + 3] = 1.0f / (float) N;
        }
        for (int step = 0; step < STEPS; step++) {
            IntStream.range(0, N).parallel().forEach(i -> {
                float px = pos[4 * i], py = pos[4 * i + 1], pz = pos[4 * i + 2];
                float ax = 0.0f, ay = 0.0f, az = 0.0f;
                for (int j = 0; j < N; j++) {
                    float dx = pos[4 * j] - px, dy = pos[4 * j + 1] - py, dz = pos[4 * j + 2] - pz;
                    float r2 = dx * dx + dy * dy + dz * dz + 0.01f;
                    float s = pos[4 * j + 3] / (r2 * (float) Math.sqrt(r2));
                    ax += dx * s; ay += dy * s; az += dz * s;
                }
                acc[4 * i] = ax; acc[4 * i + 1] = ay; acc[4 * i + 2] = az; acc[4 * i + 3] = 0.0f;
            });
            for (int k = 0; k < 4 * N; k++) vel[k] = vel[k] + acc[k] * DT;
            for (int k = 0; k < 4 * N; k++) pos[k] = pos[k] + vel[k] * DT;
        }
        double energy = 0.0;
        for (int i = 0; i < N; i++) energy += vel[4 * i] * vel[4 * i] + vel[4 * i + 1] * vel[4 * i + 1] + vel[4 * i + 2] * vel[4 * i + 2];
        System.out.println((double) Math.round(energy * 100.0));
        System.out.println((double) Math.round((double) pos[0] * 1000.0));
    }
}
