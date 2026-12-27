import java.util.ArrayList;
public class Main {
    public static void main(String[] args) {
        ArrayList<Long> s = new ArrayList<>();
        long total = 0;
        for (long round = 0; round < 60; round++) {
            for (long i = 0; i < 1000000; i++) s.add(i);
            while (!s.isEmpty()) total += s.remove(s.size() - 1);
        }
        System.out.println(total);
    }
}
