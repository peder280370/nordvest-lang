#include <stdio.h>
typedef struct { double x, y; } Vec2;
static Vec2 add(Vec2 a, Vec2 b) { return (Vec2){a.x + b.x, a.y + b.y}; }
static Vec2 scale(Vec2 a, double k) { return (Vec2){a.x * k, a.y * k}; }
int main(void) {
    Vec2 p = {0, 0}, v = {1.0, 0.5};
    for (long i = 0; i < 50000000; i++) {
        p = add(p, scale(v, 0.001));
        if (p.x > 100.0) p = (Vec2){0.0, p.y};
    }
    printf("%.3f %.3f\n", p.x, p.y);
}
