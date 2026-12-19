// Mutex counter: WORKERS threads each add to one shared counter ROUNDS times, taking a
// lock for every addition. Measures a contended lock.
import java.util.concurrent.locks.ReentrantLock;

public final class Main {
    static final int WORKERS = 8;
    static final int ROUNDS = 2500000;
    static long counter = 0;

    public static void main(String[] args) throws InterruptedException {
        ReentrantLock lock = new ReentrantLock();
        Thread[] threads = new Thread[WORKERS];
        for (int i = 0; i < WORKERS; i++) {
            threads[i] = new Thread(() -> {
                for (int r = 0; r < ROUNDS; r++) {
                    lock.lock();
                    counter++;
                    lock.unlock();
                }
            });
            threads[i].start();
        }
        for (Thread t : threads) t.join();
        System.out.println(counter);
    }
}
