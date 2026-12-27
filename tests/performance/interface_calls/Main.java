public class Main {
    interface Shape { double area(); }
    record Circle(double r) implements Shape { public double area() { return 3.0 * r * r; } }
    record Rect(double w, double h) implements Shape { public double area() { return w * h; } }
    public static void main(String[] args) {
        Shape[] shapes = new Shape[1000];
        for (int i = 0; i < 1000; i++) shapes[i] = i % 2 == 0 ? new Circle(1.0 + i) : new Rect(2.0, i);
        double total = 0;
        for (int round = 0; round < 100000; round++) for (Shape s : shapes) total += s.area();
        System.out.printf(java.util.Locale.ROOT, "%.1f%n", total);
    }
}
