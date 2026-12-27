public class Main {
    record Vec2(double x, double y) {}
    static Vec2 add(Vec2 a, Vec2 b) { return new Vec2(a.x + b.x, a.y + b.y); }
    static Vec2 scale(Vec2 a, double k) { return new Vec2(a.x * k, a.y * k); }
    public static void main(String[] args) {
        Vec2 p = new Vec2(0, 0), v = new Vec2(1.0, 0.5);
        for (long i = 0; i < 50000000; i++) {
            p = add(p, scale(v, 0.001));
            if (p.x > 100.0) p = new Vec2(0.0, p.y);
        }
        System.out.printf(java.util.Locale.ROOT, "%.3f %.3f%n", p.x, p.y);
    }
}
