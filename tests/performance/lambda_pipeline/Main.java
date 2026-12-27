import java.util.stream.LongStream;
public class Main {
    public static void main(String[] args) {
        long[] xs = LongStream.range(0, 5000000).toArray();
        long total = 0;
        for (long round = 0; round < 40; round++) {
            final long r = round;
            total += LongStream.of(xs).map(x -> x * 2 + r).filter(x -> x % 3 == 0).reduce(0, (a, b) -> a + b);
        }
        System.out.println(total);
    }
}
