#include <stdio.h>
#include <stdlib.h>
typedef struct Shape { double (*area)(struct Shape *); double a, b; } Shape;
static double circle(Shape *s) { return 3.0 * s->a * s->a; }
static double rect(Shape *s) { return s->a * s->b; }
int main(void) {
    Shape **shapes = malloc(1000 * sizeof *shapes);
    for (long i = 0; i < 1000; i++) { Shape *s = malloc(sizeof *s); if (i % 2 == 0) { s->area = circle; s->a = 1.0 + i; } else { s->area = rect; s->a = 2.0; s->b = i; } shapes[i] = s; }
    double total = 0;
    for (long r = 0; r < 100000; r++) for (long i = 0; i < 1000; i++) total += shapes[i]->area(shapes[i]);
    printf("%.1f\n", total);
}
