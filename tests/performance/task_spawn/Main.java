// Task spawn: starts TASKS short tasks, BATCH at a time, and waits for each result.
// Measures what it costs to start a task and collect its value. A task is a virtual thread.
import java.util.ArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

public final class Main {
    static final int TASKS = 20000;
    static final int BATCH = 100;

    static long steps(long start) {
        long n = start, count = 0;
        while (n != 1) {
            n = n % 2 == 0 ? n / 2 : 3 * n + 1;
            count++;
        }
        return count;
    }

    public static void main(String[] args) throws Exception {
        long total = 0;
        try (ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor()) {
            for (int first = 1; first <= TASKS; first += BATCH) {
                ArrayList<Future<Long>> tasks = new ArrayList<>(BATCH);
                for (int i = 0; i < BATCH; i++) {
                    final long start = first + i;
                    tasks.add(executor.submit(() -> steps(start)));
                }
                for (Future<Long> t : tasks) total += t.get();
            }
        }
        System.out.println(total);
    }
}
