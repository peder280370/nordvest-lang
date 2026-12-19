// Binary trees: builds and walks many complete binary trees. Measures allocation.
public final class Main {
    static final int MIN_DEPTH = 4;
    static final int MAX_DEPTH = 16;

    static final class Node {
        final Node left, right;
        Node(Node left, Node right) { this.left = left; this.right = right; }
    }

    static Node make(int depth) {
        if (depth == 0) return new Node(null, null);
        return new Node(make(depth - 1), make(depth - 1));
    }

    static long size(Node n) {
        if (n.left != null && n.right != null) return 1 + size(n.left) + size(n.right);
        return 1;
    }

    public static void main(String[] args) {
        System.out.println("stretch tree of depth " + (MAX_DEPTH + 1) + ": " + size(make(MAX_DEPTH + 1)) + " nodes");
        Node longLived = make(MAX_DEPTH);
        for (int depth = MIN_DEPTH; depth <= MAX_DEPTH; depth += 2) {
            long trees = 1L << (MAX_DEPTH - depth + MIN_DEPTH);
            long nodes = 0;
            for (long i = 0; i < trees; i++) nodes += size(make(depth));
            System.out.println(trees + " trees of depth " + depth + ": " + nodes + " nodes");
        }
        System.out.println("long lived tree of depth " + MAX_DEPTH + ": " + size(longLived) + " nodes");
    }
}
