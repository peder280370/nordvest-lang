# Nordvest in brief

A short reference to the language as this compiler runs it. Every program
below is compiled and run when the compiler is tested, and the output shown is
what it printed.

## Finding things out

Ask the compiler before guessing. Each of these answers in well under a second.

| Command | Gives |
|---|---|
| `nv check <path> [--json]` | The errors of a file or directory, without building. With `--json`, each has a code, a span, the types expected and found, and fixes as text edits |
| `nv explain <code>` | What the code in `error[no-ternary]` means, with a wrong program and the right one |
| `nv api` | The library's modules. `nv api fs` lists a module, `nv api Path.readText` gives one declaration with its doc comment and contracts, `nv api --search upper` looks through all of them |
| `nv example` | Small programs that are known to run, by feature: `nv example loop invariant`, or `nv example contract_old` by name. Each comes with what it prints |
| `nv outline <path> [--json]` | The declarations of a file or directory without their bodies: signatures, contracts, and the first sentence of each doc comment. `--pub` leaves out what is private |
| `nv test [path]` | Runs `@test` functions, `example` clauses and laws. `nv test --std [module]` runs the examples of the library |
| `nv prove file.nv` | Proves the contracts of `pure` functions, or prints the goal that is left |
| `nv fmt file.nv` | Rewrites a file in the standard form, ASCII spellings into symbols |

## Different from the languages you know

Read this part first. Each line is a habit that gives an error here, or worse,
a different result.

| Elsewhere | Here |
|---|---|
| `a // b` integer division | `a ÷ b`. `//` always starts a comment |
| `a ^ b` exclusive or | `^` is exponentiation: `2 ^ 10` is 1024. Exclusive or is `a ⊕ b` or `a xor b` |
| `-7 % 2` is -1, as in C and Java | It is 1: `%` is what `÷` leaves, so `a == (a ÷ b) * b + a % b` and the remainder has the sign of the divisor. `(i - 1) % n` is an index. C's is `a.remainder(b)` |
| An `int` that overflows wraps silently | `+ - * ^` that do not fit stop the program with `integer overflow`; `nv build --release` leaves the check out and wraps. `a.wrappingMul(b)` wraps in every build (a hash), `a.checkedAdd(b)` gives an `int?` |
| `0 <= i && i < n` | `0 ≤ i < n`: comparisons that run one way chain as in mathematics |
| `e`, `Math.E` | `ℯ`, written `math.e`. A bare `e` is a name of yours |
| `a ** b` | `a ^ b`. As in mathematics, `-x ^ 2` is `-(x ^ 2)`; write `(-x) ^ 2` for a negative base |
| `c ? a : b` | `if c then a else b` |
| `0..n`, `0..<n`, `range(n)` | `[0, n[` leaves n out, `[0, n]` includes it |
| `and`, `or`, `not` | `&&`, `\|\|`, `!` or `∧`, `∨`, `¬` |
| `null`, `None` | `nil` |
| `{ … }` around a block, `:` after `if x` | The indented lines under the line are the block |
| `return x` | `→ x` or `-> x` (`return x` also works) |
| `def f(x)`, `function f(x)` | `fn f(x: int) → int` |
| `let mut x`, `const x` | `var x` changes, `let x` does not |
| `async`, `await` | Nothing: a call returns when it is done. `spawn f()` runs one alongside |
| `"{}"` or `"a{2}"` as text | `{` in a string starts an interpolation. Write `\{`, or a raw string `r"…"` |
| `x++` | `x += 1` |
| `"select … where id = " + id`, `f"… {id}"` as SQL | `db.query("select … where id = {id}")`: a literal given to `std.sql` is the query, and `{id}` is bound, not pasted. A `str` is not a query (`literal-text`) |
| `BigInteger`, `BigDecimal`, money in a `float` | `BigInt` and `Decimal` of `std.bignum`. The operators take two of one kind (`a + BigInt.of(1)`), and a quotient says its places: `a.divide(b, 2)` |
| `signal(SIGINT, handler)`, `process.on("SIGINT", …)` | `Signals.listen([Signal.Interrupt]).wait()` of `std.signal`, in a task; `server.stopOn()` for a server of `std.http` |
| Reflection to turn an object into JSON or a row | `@derive(Value)` on the type: `x.toValue()`, `T.fromValue(v)` |
| `guard cond else` | `guard let x = e else` only; on a condition, `if` with the `return` below it |
| `@Test`, `@Override`, an annotation of your own | Only the annotations of the language exist, in lower case: an unknown one is an error |
| `elif` | `else if` |
| `fn main(args)`, `argv` | `fn main()` takes no parameters: the arguments are `args()` of `std.process` |
| `x in [204, 304]`, `for p in [80, 443]` meaning those two | After `∈` (`in`), two numbers in square brackets are the interval from the first to the last. Exactly these values are written in braces: `x ∈ {204, 304}`, `for p in {80, 443}` |
| `"\u00e9"`, `"\x41"`, `"\U0001F600"` | `"\u{E9}"`, `"\u{41}"`, `"\u{1F600}"`: a character by its number, in a string and in a `char`; `\u00E9` with four digits also works |
| `len(s)` as what a reader sees, `s.normalize("NFC")`, `s.casefold()` | `s.length` counts characters by number (code points). `Unicode.graphemeCount(s)`, `Unicode.nfc(s)`, `Unicode.fold(s)` of `std.unicode` |
| `xs.pop()` on what may be empty, `xs.pop() ?? d` | `xs.popLast()` gives a `T?`; `pop()` panics on an empty array |
| `break` inside `forEach(x → …)` | A lambda is a function of its own, so that is the error `jump-outside-loop`: a `for` loop, or `find`, `any`, `takeWhile` |
| A lambda of several statements among the arguments: `f(x =>` and lines below, `lambda` with a block | After the brackets, in braces: `xs.forEach { x →`, the statements on the lines below, `}` under them. Inside the brackets a lambda is one expression |
| `opt.map(f)`, `result.map(f)`, `and_then` | The pipe: `x ?▷ f(_)`, which nil or an `Err` passes by. What must happen either way is written before it: a step that is passed by is not run |
| `[0] * n`, `Array(n).fill(0)` | `[0 for i in [0, n[]`: the value is made anew for each element |
| `int("ff", 16)`, `parseInt(s, 16)`, `n.toString(16)` | `"ff".toInt(16)` gives an `int?`, and `n.inRadix(16)` the text |
| `sum(x for x in xs if x > 0)` | `∑ x ∈ xs if x > 0: x`: a quantifier takes a filter as a `for` does |
| Reading a whole upload or a large file into memory | `Response.file`, `Response.stream(pieces)`, `req.saveTo(path)`, `Http.download`, and `Gzip.expandFile`, `Tar.unpack`, `Zip.pack` of `std.archive` pass a `Sequence<Bytes>` through |
| `this` | `self`, and inside a class a bare field or method name is enough |
| `try` / `catch` / `finally` | There is none. A function returns `Result<T>` (or is declared `throws E`); `match` handles both outcomes, `?` passes an error up, `f() ?? e → other(e)` puts a value in its place, `defer` runs on the way out |
| `"{f()}"` where `f` gives a `Result` | The error `result-in-text`: it would print `Ok(…)`. Write `{f()?}`, `{f() ?? other}`, or `f().toString()` to show the `Result` itself |
| `f()?` in a function that returns a plain value | The error `nowhere-to-pass`: return a `Result`, or deal with the error there. In `main` and in a test `?` ends the program with the message |
| `a?.b?.c()` where only `a` may be nil | `a?.b.c()`: what follows a `?.` is passed by with it. On a `Result`, `f()?.name` passes the error on and reads the name |
| `<T extends I>`, `T: Trait`, `T.make()` | `fn f<T: I>(x: T)` gives `x` the members of `I`. A static function is a value: pass `Doc.fromValue` where the type must be made |
| `weak`, `unowned` for memory | Memory is collected. `weak var owner: Doc? = nil` in a class says only that the field is no part of the object's value (not printed, compared or hashed) |
| Calling a function and ignoring its error | A `Result` that is dropped is a compile error. `_ = f()` discards one on purpose |
| `if (x == null) return d;` before using `x` | `let v = x ?? → d`: after `??` may stand `→ value`, `return`, `break`, `continue` or `throw e` |
| `x.stream().filter(…).map(…)`, `iter()`, a generator | Arrays have `map`, `filter` and the rest, and build a new array at each step. `xs.lazy()` and a function that `yield`s give a `Sequence<T>`, with the same methods, that makes an element only when it is asked for |
| `x.half` meaning the method's result | `x.half()`. Without the brackets it is the method as a value; shown in a string or printed, that is the error `method-not-called` |
| `raise NotImplementedError`, `unimplemented!()`, `TODO()` | `todo()`: any type, panics if reached, listed by `nv check` |

Every symbol has an ASCII spelling, and `nv fmt` turns it into the symbol:

| Symbol | ASCII | Symbol | ASCII |
|---|---|---|---|
| `→` | `->` | `∀ x ∈ xs: p` | `forall x in xs: p` |
| `≥` `≤` `≠` | `>=` `<=` `!=` | `∃ x ∈ xs: p` | `exists x in xs: p` |
| `∧` `∨` `¬` | `&&` `\|\|` `!` | `∑ x ∈ xs: e` | `sum x in xs: e` |
| `∈` `∉` | `in` `!in` | `∏ x ∈ xs: e` | `product x in xs: e` |
| `⇒` | `==>` | `÷` `÷=` | `div` `div=` |
| `⊕` `⊕=` | `xor` `xor=` | `π` `∞` | `math.pi` `math.inf` |
| `▷` `?▷` | `\|>` `?\|>` | `ℯ` | `math.e` |

`forall`, `exists`, `sum`, `product` and `div` are words only in those places;
anywhere else they are ordinary names. `nv fmt --ascii` writes a file the
other way.

## Values, variables, functions

```nv
fn square(x: float) → float
    → x * x

fn greet(name: str, greeting: str = "Hello") → str
    → "{greeting}, {name}!"

fn main()
    let n = 42                  // a value: cannot be assigned again
    var total = 0.0             // a variable
    total += square(1.5)
    let label: str = "n"        // a type can be written; it is inferred otherwise
    print("{label} = {n}, total = {total}")
    print(greet("Ada"))
    print(greet("Ada", greeting: "Hi"))
    print(7 ÷ 2)                // integer division
    print(7 / 2.0)
    print(2 ^ 10)
    let half = x → x / 2.0      // a lambda
    print(half(5.0))
    print("{3.14159:.2f}")      // a format after the colon
```

```output
n = 42, total = 2.25
Hello, Ada!
Hi, Ada!
3
3.5
1024
2.5
3.14
```

The types are `int`, `float`, `bool`, `str`, `char`; `[T]` is an array,
`[K: V]` a map, `T?` a value that may be `nil`, `(A, B)` a tuple,
`(A) → R` a function. Nothing converts by itself: write `n.toFloat()`,
`x.toInt()`, and `"{n}"` for text. A `float` always prints with a decimal
point.

## Control flow

```nv
fn classify(n: int) → str
    if n < 0
        → "negative"
    else if n == 0
        → "zero"
    → "positive"

fn main()
    print(classify(-3))
    let size = if 12 > 10 then "big" else "small"
    print(size)

    for i in [0, 3[             // 0, 1, 2
        print(i)
    for i in [1, 3]             // 1, 2, 3
        print(i)
    let names = ["a", "b"]
    for name in names           // a literal here would be read as a range
        print(name)

    var k = 3
    while k > 0
        k -= 1
    print(k)

    match 7
        0:      print("zero")
        [1, 9]: print("small")   // a range of values
        _:      print("other")
```

```output
negative
big
0
1
2
1
2
3
a
b
0
small
```

`[a, b]` is a range only where something is iterated or matched: after `for`,
`∈`, in a comprehension, in a match arm. Anywhere else it is an array of two
elements.
So `for s in ["a", "b"]` visits the two strings (a literal whose elements are
written as strings, floats, tuples or arrays cannot be a range), but
`for s in [first, second]` asks for the interval between two ints. To visit two
named values, name the array first: `let pair = [first, second]`.

## Arrays, maps, strings

```nv
fn main()
    var xs = [3, 1, 2]
    xs.push(5)
    print(xs.length)
    print(xs[0])
    print(xs.sorted())
    print(xs.map(x → x * 2).filter(x → x > 2))
    print(xs.contains(5))
    print([x * x for x in xs])
    print(xs[1, 2])             // a slice, both ends included

    var ages: [str: int] = ["Ada": 36]
    ages["Bo"] = 41
    print(ages["Ada"] ?? 0)     // a lookup may be nil
    print(ages.contains("Cy"))
    for (name, age) in ages
        print("{name} is {age}")
    let empty: [str: int] = [:]
    print(empty.length)

    let s = "  Hello, World  "
    print(s.trim().upper())
    print(s.trim().split(", "))
    print(s.contains("World"))
    print("abc".length)
    print(r"no {interpolation} here")
```

```output
4
3
[1, 2, 3, 5]
[6, 4, 10]
true
[9, 1, 4, 25]
[1, 2]
36
false
Ada is 36
Bo is 41
0
HELLO, WORLD
["Hello", "World"]
true
3
no {interpolation} here
```

Collections are built and filled without a loop of statements where one
expression says it:

```nv
fn main()
    let words = ["pear", "fig", "apple", "kiwi"]
    print([w: w.length for w in words if w.length > 3])     // a comprehension that builds a map
    print([(a, b) for a in [1, 3] if a ≠ 2 for b in [a, 3] if b > a])
    for (i, w) in words.enumerate() if w.length == 4        // a for with a filter
        print("{i} {w}")
    print(words.groupBy(w → w.length))
    print(words.maxBy(w → w.length) ?? "none")
    print([("a", 1), ("b", 2)].map((name, n) → "{name}{n}"))  // a lambda takes a tuple apart
    print([1, 2, 3, 4, 5].chunked(2))

    var all = [1, 2]
    all.pushAll([3, 4])                                     // not `all = all + more`, which copies
    let ages = ["Ada": 36]
    let more = ages.copy()
    more.setAll(["Bo": 41, "Ada": 37])
    print("{all} {ages} {more.mapValues(a → a + 1)}")
```

```output
["pear": 4, "apple": 5, "kiwi": 4]
[(1, 2), (1, 3)]
0 pear
3 kiwi
[4: ["pear", "kiwi"], 3: ["fig"], 5: ["apple"]]
apple
["a1", "b2"]
[[1, 2], [3, 4], [5]]
[1, 2, 3, 4] ["Ada": 36] ["Ada": 38, "Bo": 42]
```

## Sequences

A `Sequence<T>` gives its elements one at a time, and each is made when it is
asked for. A function that returns one and contains `yield` runs as far as the
next `yield` for each element. `map`, `flatMap`, `filter`, `take`, `drop`,
`takeWhile`, `dropWhile`, `zip`, `enumerate` and `chunked` give another
sequence and do no work yet; `toArray`, `forEach`, `reduce`, `find`, `any`,
`all`, `count`, `first`, `next` and a `for` loop ask for elements.

```nv
fn squares() → Sequence<int>
    var n = 1
    while true                      // endless: only what is asked for is made
        yield n * n
        n += 1

fn main()
    print(squares().take(5).toArray())
    print(squares().filter(n → n % 2 == 0).map(n → n ÷ 2).take(3).toArray())
    print(squares().takeWhile(n → n < 50).count())
    print(squares().find(n → n > 200) ?? 0)
    for (i, n) in squares().drop(10).take(2).enumerate()
        print("{i}: {n}")

    // An array as a sequence: the chain stops at the first match instead of mapping every element.
    let words = ["fig", "apple", "kiwi", "banana"]
    print(words.lazy().map(w → w.upper()).find(w → w.length > 3) ?? "none")

    let rest = words.lazy()         // next() takes one element, nil when there are no more
    print("{rest.next()} {rest.count()}")
```

```output
[1, 4, 9, 16, 25]
[2, 8, 18]
7
225
0: 121
1: 144
APPLE
fig 3
```

A sequence is used once: what has been taken is gone. A filter does not end
an endless one (`for n in squares() if n < 50` never returns): `take` and
`takeWhile` do. An element costs a call
or two more than in a loop, so the innermost loop over numbers stays a `for`.
The lines of a file come the same way: `for line in fileLines(path)`, or
`file.lines()` and `file.chunks(size)` on an open `File` (`nv api io`).

## Mathematical notation

```nv
fn main()
    let v = [1.0, 2.0, 3.0]
    print(∑ x ∈ v: x^2)
    print(∏ x ∈ v: x)
    print(∀ x ∈ v: x > 0.0)
    print(∃ x ∈ v: x > 5.0)
    print(∑ i in [1, 100]: i)          // `in` may stand for ∈
    let squares = [x^2 for x in v]
    print(squares)
    let i = 2
    print(0 ≤ i < v.length)            // a chain: both hold, and `i` is read once
    print("{-7 ÷ 2} {-7 % 2} {(i - 3) % v.length}")     // ÷ rounds down, and % is what it leaves
    print("{ℯ ^ 1.0:.3} {math.e > 2.7}")               // the constant; a bare e is a name
```

```output
14.0
6.0
true
false
5050
[1.0, 4.0, 9.0]
true
-4 1 2
2.718 true
```

On a line of its own, `∀ x ∈ xs: p` is a claim: the program panics with the
first `x` for which `p` is false.

## nil

```nv
fn find(id: int) → str?
    if id == 1
        → "Ada"
    → nil

fn main()
    print(find(2) ?? "nobody")        // a default
    print(find(1)?.length ?? 0)       // nil if there is no value
    if let name = find(1)             // the value, when there is one
        print(name.upper())
    let n: int? = nil
    print(n == nil)
```

```output
nobody
3
ADA
true
```

A `T?` cannot be used as a `T`: the compiler requires `??`, `?.`, `if let`,
`guard let` or a `match` with a `nil:` arm first. `x!` unwraps and panics on
nil.

What to do when there is no value can be said where the value is taken, which
keeps the rest of the function out of an `if`:

```nv
fn port(text: str) → int
    let n = text.toInt() ?? → 80            // leave the function when there is no value
    → if n ∈ [1, 65535] then n else 80

fn total(words: [str]) → int
    var sum = 0
    for w in words
        sum += w.toInt() ?? continue        // or the loop: `break`, `continue`
    → sum

fn parse(text: str) throws str → int
    → text.toInt() ?? throw "not a number: {text}"

fn half(n: int) → int?
    → if n % 2 == 0 then n ÷ 2 else nil

fn main()
    print("{port("8080")} {port("http")} {total(["1", "x", "3"])}")
    print("{parse("12") ?? 0} {parse("twelve") ?? e → e.length}")     // `?? e →` names the error
    // `?▷` passes a value on to the next step and a nil past it; `_` is the value.
    print("{"10".toInt() ?▷ half(_) ?▷ _ + 1}")
    print("{"7".toInt() ?▷ half(_) ?▷ _ + 1 ?? 0}")
    // `??` and `?▷` bind tighter than a comparison and looser than arithmetic.
    print("{"7".toInt() ?? 0 > 5} {"10".toInt() ?▷ half(_) == 5} {"x".toInt() ?? 2 + 3}")
    // On a Result an Err passes by the same way, and a step that gives a Result is not wrapped in another.
    print("{parse("12") ?▷ _ * 2 ?? 0} {parse("12") ?▷ parse("{_}0") ?? 0} {parse("x") ?▷ _ * 2 ?? -1}")
    let size = match parse("x")             // a value in one arm and nil in another: an int?
        Ok(n): n
        Err(e): nil
    match size
        nil: print("no size")
        n: print(n + 1)                     // after the nil arm, n is an int
```

```output
8080 80 4
12 20
6
0
true true 5
24 120 -1
no size
```

## Errors are values

```nv
fn parse(s: str) → Result<int>
    if s == "one"
        → Ok(1)
    → Err("not a number: {s}")

fn double(s: str) → Result<int>
    let n = parse(s)?                 // on Err, return it to the caller
    → Ok(n * 2)

fn main()
    match double("one")
        Ok(v):  print("ok {v}")
        Err(m): print("failed: {m}")
    match double("two")
        Ok(v):  print("ok {v}")
        Err(m): print("failed: {m}")
    print(double("one").isOk())
```

```output
ok 2
failed: not a number: two
true
```

A `Result` has to be used: a call that gives one may not stand as a statement,
because a failure would go unseen. Pass it on with `?`, take it apart with
`match`, keep it in a variable, or write `_ = parse(s)` to say that the
outcome does not matter. For the same reason one cannot stand in a string,
where it would read `Ok(…)`: `{parse(s) ?? 0}`. `?` needs a function that
returns a `Result` to pass the error to; `main` and a test end with its
message. After `??` the error may be named, `parse(s) ?? e → e.length`, and
`f()?.name` is `?` and then the member.

## Code that is not written yet

`todo()` stands where code is still to come. It has whatever type its place
needs, so the signatures and contracts around it are checked before any of it
exists; it panics if the program reaches it. `nv check` lists each one with
the type it must have.

```nv
record Point(x: float, y: float)

fn distance(a: Point, b: Point) → float
    ensures result ≥ 0.0
    todo()

fn describe(p: Point, far: bool) → str
    if far
        → "far: {distance(p, Point(0.0, 0.0))}"
    → "near"

fn main()
    print(describe(Point(3.0, 4.0), false))
```

```output
near
```

    $ nv check shapes.nv
    shapes.nv:5:5: note[hole]: not implemented in 'distance': this must be a `float`
    nv check: 1 file, no errors, 1 hole (`todo()`)

## Types

```nv
struct Vec2(x: float, y: float)       // a value: copied on assignment

record Point(x: int, y: int)          // immutable, compared by content

class Counter(start: int)             // a reference
    var count: int = start            // a field: its type is written

    fn add(n: int)
        count += n                    // a bare name is the field

    fn doubled → int                  // no parentheses: a computed property
        → count * 2

sealed class Shape
    Circle(r: float)
    Rect(w: float, h: float)

    fn area() → float                 // below the variants: a method of every one
        match self                    // must cover every variant
            Circle(r):  → 3.0 * r * r
            Rect(w, h): → w * h

enum Light
    Red, Green

interface Named
    fn name() → str

class Dog(n: str) : Named
    fn name() → str
        → n

    static fn stray(n: str) → Dog
        → Dog("{n}?")

fn loudest<T: Named>(all: [T]) → str  // a T is a Named, so it has `name()`
    → all.map(x → x.name().upper()).join(" ")

fn main()
    var a = Vec2(1.0, 2.0)
    var b = a
    b.x = 9.0
    print("{a.x} {b.x}")
    print(Point(1, 2) == Point(1, 2))
    let c = Counter(1)
    c.add(4)
    print(c.doubled)
    let shapes = [Circle(1.0), Rect(2.0, 3.0)]        // two variants meet at the sealed class: a [Shape]
    print(∑ sh ∈ shapes: sh.area())
    let l = Light.Green
    print(l == Light.Red)
    let d: Named = Dog("Rex")
    print(d.name())
    let s: Shape = Circle(2.0)
    if s is Circle
        print(s.r)                    // s is a Circle here
    print(loudest(["Rex", "Fido"].map(Dog.stray)))    // a static function as a value
```

```output
1.0 9.0
true
10
9.0
false
Rex
2.0
REX? FIDO?
```

The parameters after the type's name are its constructor. A subclass names
its superclass without arguments (`class Square(w: float, h: float) : Rect`):
the superclass is given the parameters that have the names of its own. A
struct is a value wherever it is: `let c = xs[0]` copies the element, and
`xs[0].x = 1.0` changes it in the array. It costs nothing to pass or return
one. A method that
replaces one of a superclass needs `override fn`. `pub` exports a declaration
from its file; without it the declaration is private to the file.

## Contracts and tests

```nv
fn isqrt(n: int) → int
    requires n ≥ 0
    ensures result^2 ≤ n ∧ n < (result + 1)^2
    example isqrt(17) == 4
    var r = 0
    while (r + 1)^2 ≤ n
        invariant r^2 ≤ n
        decreases n - r^2
        r += 1
    → r

class Account(var balance: int)
    invariant balance ≥ 0

    pub fn withdraw(amount: int)
        requires amount > 0
        ensures balance == old(balance) - amount
        balance -= amount

fn total(xs: [int]) → int
    var s = 0
    for x in xs
        invariant s == ∑ y ∈ seen: y
        s += x
    assert len(xs) > 0 ⇒ xs[0] ∈ xs
    → s

∀ n ∈ arbitrary<int>(): n < 0 ∨ isqrt(n)^2 ≤ n

@test
fn isqrt_of_squares()
    ∀ k ∈ [0, 20]: isqrt(k^2) == k

fn main()
    print(isqrt(17))
    print(total([3, 4, 5]))
    let a = Account(10)
    a.withdraw(4)
    print(a.balance)
    print(panicMessage(() → a.withdraw(7)) ?? "no panic")
```

```output
4
12
6
Account.withdraw invariant balance ≥ 0 (line 13)
```

What a program states about itself, and when each is checked:

| Written | Where | Holds |
|---|---|---|
| `requires p` | top of the body of a function, method, property, setter or subscript | on entry |
| `requires p` | a class, struct or record body | when it is constructed, before the object exists: over the constructor's parameters |
| `ensures p` | top of the same bodies | on every return; `result` is the value, `old(e)` what `e` was on entry |
| `example f(2) == 4` | top of a function body | when `nv test` runs it; a block form ends in the condition |
| `invariant p` | top of a `while` or `for` body | each time round; in a `for`, `seen` and `rest` are the elements visited and still to come; `old(e)` is what `e` was when the function was entered |
| `decreases e` | top of a `while` body | `e` is an int, never negative in the body, smaller each time |
| `invariant p` | a class, struct or record body | after construction and after every `pub` method, setter and `[]=` |
| `assert p` | a statement | there |
| `∀ x ∈ xs: p` | a statement, or the top level of a file (a law) | there; a law when `nv test` runs it |

All of them are checked while the program runs, name the clause when they
fail, and are left out by `nv build --release`. The words are ordinary names
everywhere else. A declaration without a body (`@extern`, an interface method)
takes its clauses in an indented block under it, and a class that implements
the method takes the contract over.

`x ∈ xs` and `x ∉ xs` are conditions: `xs` is an array, a map (its keys), a
string, anything with `contains`, or an interval such as `[1, 5]` or `[0, n[`
for a number or a char. `p ⇒ q` (ASCII `==>`) is "if p then q"; it binds
looser than `∨`.

`nv test file.nv` runs the `@test` functions, the examples and the laws;
`arbitrary<T>()` gives generated values, and a failing claim is reported with
the smallest counterexample found.

### Pure functions, models and proofs

```nv
pure fn clamp(x: int, lo: int, hi: int) → int
    requires lo ≤ hi
    ensures lo ≤ result ∧ result ≤ hi
    if x < lo
        → lo
    if x > hi
        → hi
    → x

class Tally
    var counts: [int] = []

    model → int
        → ∑ c ∈ counts: c

    pub pure fn add(n: int)
        ensures model == old(model) + n
        counts.push(n)

    pub pure fn total() → int
        ensures model == old(model)
        ensures result == model
        var s = 0
        for c in counts
            invariant s == ∑ k ∈ seen: k
            s += c
        → s

pure fn both(a: int, b: int) → int
    ensures result == a + b
    let t = Tally()
    t.add(a)
    t.add(b)
    → t.total()

fn main()
    print(clamp(12, 0, 10))
    print(both(3, 4))
    let big = 9223372036854775807
    print(big.checkedAdd(1) ?? -1, big.wrappingAdd(1) < 0)
```

```output
10
7
-1 true
```

`pure fn` has no effect outside what it is given: no input or output, no
global that can change, no tasks, and calls only to pure functions. It may
change what it created or was passed, `self` included. A lambda is pure when
its body is; a function written with `fn` only when it says so.

`model → T` in a class says what an object is, for its contracts: a `Tally`
is a number, whatever it keeps in its fields. Only clauses read it
(`ensures`, `invariant`, `assert`, `example`, laws; not `requires`), so it
costs a program nothing. A method says what it does with two equations,
`ensures model == …` and `ensures result == …`.

Which clauses run: all of them in your own files, and only the `requires`
of the library and of installed packages. `--contracts all` runs everything
(for testing a library), `--contracts none` nothing, on `run`, `build` and
`test`.

`nv prove file.nv` writes the pure functions as Lean 4 and has Lean prove
their contracts (Lean comes from `elan`). Above, `clamp` and `both` are
proved for every input, `both` from the contract of `Tally` and not from its
body. The pure methods of `Tally` are proved from their bodies: what `add`
does to `counts` is what its contract says of the model, and the loop in
`total` needs its `invariant` for that (`seen` is what the loop has
visited). A class `invariant` over the fields is assumed on entry to a `pub`
method and has to hold again when it returns. A proof says: if the function
returns, and no `int` overflowed, the contract holds. `while` loops need
`decreases`. What Lean cannot finish is printed with the goal that is left,
and a line `hint f => tactics` (`hint Tally.add => …` for a method) in
`file.hints.lean` can finish it.

`int` is 64 bits, and a `+ - * ^` whose result does not fit stops the
program, as a contract that fails does. `nv build --release` leaves that
check out with the contracts, and there they wrap (`--checked` keeps it).
`a.wrappingAdd(b)` wraps on purpose in every build, and `a.checkedAdd(b)`
gives `int?` (also `Sub`, `Mul`).

## Running things at the same time

```nv
fn work(n: int) → int
    → n * n

fn producer(ch: Channel<int>)
    for i in [1, 3]
        ch.send(i)
    ch.close()

fn main()
    let t = spawn work(7)             // a Task<int>
    print(t.wait())
    print(∑ x ∈ [1, 2, 3] par: work(x))    // the terms in parallel

    let ch = Channel<int>(capacity: 4)
    spawn producer(ch)
    for v in ch                       // until the channel is closed
        print(v)
```

```output
49
14
1
2
3
```

## On the graphics processor

`gpu` stands where `par` stands, and makes the expression a kernel: it runs for every index at
once on the graphics processor (macOS), and on all cores where there is none. The answer is the
same. Use it for arithmetic over hundreds of thousands of elements; starting a kernel costs a
fifth of a millisecond, so a small one is slower than a plain loop.

```nv
fn wave(i: int, n: int) → float
    → sin(2.0 * π * i / n)

fn main()
    let n = 8
    let ys = [wave(i, n) * 0.5 for i ∈ [0, n[ gpu]      // a Buffer<f32>: one thread for each i
    print(ys.length)
    print(ys[2])

    let grid = [x + 10 * y for y ∈ [0, 2[ for x ∈ [0, 3[ gpu]    // two intervals: rows, then columns
    print(grid)
    print(∑ i ∈ [0, 6[ gpu: grid[i] * grid[i])          // a kernel reads Buffers
    print(∀ i ∈ [0, 6[ gpu: grid[i] < 13)

    let xs = Buffer.from([1.5, 2.5])                    // from an array of floats: f32
    xs[0] = 4.0
    print(xs.toArray())
```

```output
8
0.5
[0, 1, 2, 10, 11, 12]
370
true
[4.0, 2.5]
```

- In a `gpu` expression a `float` has 32 bits, and the collection is an interval.
- The result is a `Buffer<f32>`, `Buffer<i32>` or `Buffer<f32x4>` (from `float`, `int`, `f64x4`
  elements). A kernel reads Buffers, not arrays: `Buffer.from(xs)`.
- A kernel holds numbers, bools, vectors, structs of numbers, `if`, loops and calls of your own
  functions that hold the same. No strings, arrays, objects of classes, recursion or printing:
  the error `gpu` says what it met.
- An index out of range or a division by zero in a kernel is a panic when the kernel has finished.
- There is no `@gpu`, `.toGPU()` or `.toCPU()`. `NV_GPU=off` runs the kernels on the cores. `NV_GPU_STATS=1` prints, when the program ends, what each `gpu` expression cost (runs, time in all and for a run), the dearest first.

## Releasing resources

Memory is collected; nothing runs when an object is reclaimed. A resource is
released with `defer`, which runs when the enclosing function returns.

```nv
fn main()
    defer print("closed")
    print("working")
```

```output
working
closed
```

## A database

`std.sql` is the same for every database, and `std.sql.sqlite` is SQLite, which the program
carries. A string literal given where a query is wanted is the query: what stands in `{…}` is
bound to its place and is never part of the SQL, so a `str` put together elsewhere is not
accepted (`literal-text`). Every call gives a `Result`. `@derive(Value)` gives a type `toValue()`
and `fromValue(v)`, and a `Table` over a `Mapped` type keeps and reads its objects, a field
`pageCount` in the column `page_count`. A mapping also says what an object holds of other tables
(`owns`, `many`, `one`, `through`), which is read with it, and `db.session(s → …)` writes what
changed in the objects it read (`nv api sql Mapped`, `nv api sql Session`).

```nv
import std.sql
import std.sql.sqlite

@derive(Value)
class Doc(pub name: str, pub pageCount: int)
    pub var id: int? = nil

fn kept(db: Database) → Result<int, SqlError>
    _ = db.script(r"create table docs (id integer primary key, name text not null, page_count integer not null)")?
    let docs = Table<Doc>(db, Mapped<Doc>("docs", Doc.fromValue))
    let first = docs.insert(Doc("a.pdf", 3))?
    _ = db.transaction(tx → tx.run("insert into docs (name, page_count) values ({"b'; --"}, {12})"))?
    let least = 2
    for d in docs.find("page_count > {least} order by name")?
        print("{d.id ?? 0} {d.name} {d.pageCount}")
    let row = db.first("select count(*) as n from docs where id <> {first.id}")? ?? → Ok(0)
    → row.int("n")

fn main()
    let db = Database.open(Sqlite.memory()) ?? → print("no database")
    defer db.close()
    match kept(db)
        Ok(n):  print("{n} more")
        Err(e): print(e.message())
```

```output
1 a.pdf 3
2 b'; -- 12
1 more
```

## Exact numbers, archives, signals

`std.bignum` has whole numbers of any size and decimal fractions that are exact, `std.archive`
gzip, zip and tar, and `std.signal` what the system tells a program. What expands data takes a
`limit`, and `extractTo` writes nothing outside its directory.

```nv
import std.archive
import std.bignum
import std.bytes
import std.signal

fn main()
    let price = Decimal.parse("19.99") ?? → print("not a number")
    print(price * Decimal.of(3))
    print(Decimal.of(1).divide(Decimal.of(3), 4, Rounding.HalfUp))
    print((BigInt.of(2) ^ 100) + BigInt.of(1))

    let zip = Zip()
    zip.addText("notes/a.txt", "hello " * 100)
    let back = Zip.read(zip.toBytes()) ?? → print("not a zip")
    print("{back.names} {back.text("notes/a.txt") ?▷ _.length ?? 0}")
    print(Gzip.expand(Gzip.compress(Bytes.ofStr("hello")), limit: 3).error() ?? "expanded")

    let told = Signals.listen([Signal.Terminate])    // from here on it does not end the program
    _ = Signals.raise(Signal.Terminate)
    print(told.wait())
```

```output
59.97
0.3333
1267650600228229401496703205377
["notes/a.txt"] 600
the data expands to more than the limit of 3 bytes
Terminate
```

## Programs of more than one file

A directory with an `nv.pkg` is a package. In it, or below it, `nv run` and
`nv build` need no file, and `nv test` and `nv check` take every file:

    name = "pdftext"
    version = "0.1.0"
    entry = "main.nv"              a program; without this line, a library

    [dependencies]
    pdf = { path = "../pdf" }

The sources are in `src/` beside nv.pkg, the entry among them, and the tests
in `tests/`. A file's place is its module's name, after the name nv.pkg
gives the package: `import pdf.objects` is `src/objects.nv` of the package
`pdf`, and `import pdf` is `src/pdf.nv`. No `module` line is needed. Inside
`pdf` both `import pdf.objects` and `import objects` mean that file. What another file may use is `pub`;
`pub(pkg)` is for the package's own files, its tests included. `nv pkg new
name [--lib]` makes a package, and `nv pkg add pdf --path ../pdf` adds the
dependency.

## When something goes wrong

A compile error names what was found and, for a habit from another language,
what to write instead. A panic prints the calls in progress, innermost first:

    panic: index 7 out of bounds for length 3
      at pick (main.nv:3)
      at main (main.nv:9)

`nv build --release` leaves the call record and the contracts out.
