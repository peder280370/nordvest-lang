// Binary trees: builds and walks many complete binary trees. Measures allocation.
#include <stdio.h>
#include <stdlib.h>

#define MIN_DEPTH 4
#define MAX_DEPTH 16

typedef struct Node { struct Node *left, *right; } Node;

static Node *make(int depth) {
    Node *n = malloc(sizeof(Node));
    if (depth == 0) { n->left = NULL; n->right = NULL; return n; }
    n->left = make(depth - 1);
    n->right = make(depth - 1);
    return n;
}

static long size(const Node *n) {
    if (n->left != NULL && n->right != NULL) return 1 + size(n->left) + size(n->right);
    return 1;
}

static void release(Node *n) {
    if (n->left != NULL) release(n->left);
    if (n->right != NULL) release(n->right);
    free(n);
}

int main(void) {
    Node *stretch = make(MAX_DEPTH + 1);
    printf("stretch tree of depth %d: %ld nodes\n", MAX_DEPTH + 1, size(stretch));
    release(stretch);
    Node *longLived = make(MAX_DEPTH);
    for (int depth = MIN_DEPTH; depth <= MAX_DEPTH; depth += 2) {
        long trees = 1L << (MAX_DEPTH - depth + MIN_DEPTH);
        long nodes = 0;
        for (long i = 0; i < trees; i++) {
            Node *t = make(depth);
            nodes += size(t);
            release(t);
        }
        printf("%ld trees of depth %d: %ld nodes\n", trees, depth, nodes);
    }
    printf("long lived tree of depth %d: %ld nodes\n", MAX_DEPTH, size(longLived));
    release(longLived);
    return 0;
}
