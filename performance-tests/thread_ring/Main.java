// Thread ring: RING threads in a circle pass a token HOPS times. Prints which thread
// holds it at the end. Every hop wakes one thread and puts another to sleep.
import java.util.concurrent.ArrayBlockingQueue;

public final class Main {
    static final int RING = 503;
    static final int HOPS = 200000;
    static final int CLOSED = -1;

    public static void main(String[] args) throws InterruptedException {
        @SuppressWarnings("unchecked")
        ArrayBlockingQueue<Integer>[] inboxes = new ArrayBlockingQueue[RING];
        ArrayBlockingQueue<Integer> done = new ArrayBlockingQueue<>(1);
        for (int i = 0; i < RING; i++) inboxes[i] = new ArrayBlockingQueue<>(1);
        Thread[] threads = new Thread[RING];
        for (int i = 0; i < RING; i++) {
            final int id = i + 1;
            final ArrayBlockingQueue<Integer> inbox = inboxes[i], next = inboxes[(i + 1) % RING];
            threads[i] = new Thread(() -> {
                try {
                    for (int token = inbox.take(); token != CLOSED; token = inbox.take()) {
                        if (token == 0) done.put(id);
                        else next.put(token - 1);
                    }
                } catch (InterruptedException e) { throw new RuntimeException(e); }
            });
            threads[i].start();
        }
        inboxes[0].put(HOPS);
        System.out.println(done.take());
        for (int i = 0; i < RING; i++) inboxes[i].put(CLOSED);
        for (Thread t : threads) t.join();
    }
}
