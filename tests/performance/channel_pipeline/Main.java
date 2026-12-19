// Channel pipeline: one thread produces ITEMS integers, a second transforms them, the
// main thread adds them up. The stages are joined by bounded queues.
import java.util.concurrent.ArrayBlockingQueue;

public final class Main {
    static final int ITEMS = 2000000;
    static final int CAPACITY = 1024;
    static final long CLOSED = -1;

    public static void main(String[] args) throws InterruptedException {
        ArrayBlockingQueue<Long> numbers = new ArrayBlockingQueue<>(CAPACITY);
        ArrayBlockingQueue<Long> results = new ArrayBlockingQueue<>(CAPACITY);
        Thread produce = new Thread(() -> {
            try {
                for (long i = 0; i < ITEMS; i++) numbers.put(i);
                numbers.put(CLOSED);
            } catch (InterruptedException e) { throw new RuntimeException(e); }
        });
        Thread transform = new Thread(() -> {
            try {
                for (long v = numbers.take(); v != CLOSED; v = numbers.take()) results.put(v * v % 1000);
                results.put(CLOSED);
            } catch (InterruptedException e) { throw new RuntimeException(e); }
        });
        produce.start();
        transform.start();
        long sum = 0;
        for (long v = results.take(); v != CLOSED; v = results.take()) sum += v;
        produce.join();
        transform.join();
        System.out.println(sum);
    }
}
