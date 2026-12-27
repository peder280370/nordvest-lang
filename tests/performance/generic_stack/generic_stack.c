#include <stdio.h>
#include <stdlib.h>
typedef struct { long *items; long len, cap; } Stack;
static void push(Stack *s, long v) {
    if (s->len == s->cap) { s->cap = s->cap ? s->cap * 2 : 4; s->items = realloc(s->items, s->cap * sizeof(long)); }
    s->items[s->len++] = v;
}
static int pop(Stack *s, long *out) { if (s->len == 0) return 0; *out = s->items[--s->len]; return 1; }
int main(void) {
    Stack s = {0};
    long total = 0, v;
    for (long round = 0; round < 60; round++) {
        for (long i = 0; i < 1000000; i++) push(&s, i);
        while (s.len != 0) total += pop(&s, &v) ? v : 0;
    }
    printf("%ld\n", total);
}
