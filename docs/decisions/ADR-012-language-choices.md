# ADR-012 — Language choices, and what was declined

**Status**: Accepted; each is implemented unless it says otherwise.
**Date**: 2026-12-16 to 2026-12-30

## Context

Several choices in the language were made one at a time, each small enough not to need a record
of its own. They are collected here with their reasons, so that a choice is not made again from
nothing, and so that what was weighed and declined is not proposed again without something new.
[`language.md`](../language.md) says what the language is; this says why.

## Errors: one model

A failure the caller should handle is a `Result`, passed up with `?` and taken apart with
`match`; a mistake in the program is a panic. `try`, `catch` and `finally` are not syntax; the
words stay reserved so that the compiler can name the replacement. `throws E` and `throw e`
stay, as a shorter way to write `→ Result<T, E>` and `→ Err(e)`. Rust, Go, Zig, Elm and Gleam
made the same choice. Given up: one handler around several calls without writing a function for
them. A `Result` that is dropped is a compile error, and `_ = f()` discards one on purpose.

## Concurrency: no function colours

Every function is ordinary, and a waiting call blocks its task. The constructs are `par`,
`spawn` (returning `Task<T>`), `parallel` scopes, channels and `select`. Declined: `async`,
`await`, `go`, `Future`, `TaskGroup`. `async`/`await` splits functions into two kinds and needs
a coroutine transformation, without giving parallelism; threads need only runtime calls and map
directly onto pthreads and Win32. If many thousands of waiting tasks ever matter, the runtime
can move to lightweight threads without a change of syntax. `spawn f(x)` snapshots every `var`
its arguments mention; a spawned block must list them as `[copy x]`.

## Intervals, not `a..b`

Interval brackets are the range syntax. Where something is iterated (`for`, `∈`,
comprehensions, `par`) `[a, b]` is the closed interval; elsewhere it is a two-element array.
After `in`, a literal whose elements are written as strings, floats, tuples or arrays is the
array, so `for s in ["a", "b"]` works; two names stay an interval, with an error that says so
when they are not ints. Declined: `a..b`, which is inclusive in Kotlin and Ruby and exclusive in
Rust and Python's `range`, so whichever is chosen is silently off by one for half of those who
write it. It is an error that names both interval forms. Declined too: `0..<n` and `a..=b`
(Swift, Rust). They are unambiguous, and they would be a second way to write what `[0, n[` and
`[a, b]` say: the bracket that faces away is how mathematics writes an end that is left out
(ISO 80000-2, Bourbaki), it is the notation the contracts and the proofs already read, and a
language with both forms has to say which one `nv fmt` keeps.

## `{` in a string always starts interpolation

So a regular expression with `{n}` needs a raw string (it does anyway, because of `\`), and an
empty `{}` is an error that says what `{` means. Declined: treating `{}` and `{digits}` as
text. `print("value {}", x)` and `"{}".format(x)` are habits from Rust and Python; as text they
would compile and print `value {}`.

## `^` binds tighter than unary minus

As in mathematics: `-x^2` is `-(x^2)`, a negative base is written `(-x)^2`, and the exponent may
carry a sign (`2^-1`). The grammar first had it the other way round, and `-x^2` was 9 for x = 3
with no error: a program that looked like the formula computed something else. Unary minus still
binds tighter than `*` and `+`.

## Integer overflow stops the program, and a release build leaves the check out

`+ - * ^` and negation on `int` whose result does not fit in 64 bits panic with `integer
overflow`, as a contract that fails does, and as with contracts `nv build --release` leaves the
check out: there they wrap. `--checked` keeps the check in a release build. `wrappingAdd`,
`wrappingSub`, `wrappingMul` and `checkedAdd` and their kin say what is meant in every build,
so a hash or a count of bits that wraps on purpose says so.

This is Rust's rule (panic in a debug build, wrap in a release one) and Swift's and Zig's in
their checked builds; Java, Go and C# wrap silently, and C leaves it undefined. An overflow is
nearly always a mistake, a property test over the edges of `int` (`arbitrary<int>(edges: true)`)
finds one only if it is seen, and a prover reasons about whole numbers, not about numbers
modulo 2^64, so the build that checks contracts is the one where the two agree. It was declined
before because it changes how programs run; when it was turned on, of the conformance programs,
the examples and the library three places wrapped, each on purpose, and each now says so.
Declined: a number that grows without limit as the `int` (Python): that is `BigInt` of
std.bignum, asked for by name, since it costs an allocation where an `int` is a register.

## `%` is what `÷` leaves

`÷` rounds down, and `a % b` is what that division leaves: `a == (a ÷ b) * b + a % b` for every
`a` and every `b` but zero, the remainder has the sign of the divisor, and for a divisor above
zero it is in `[0, b[`. So `(i - 1) % n` is an index, and a time of day or an angle taken with
`%` is never negative. Floats do the same, and so does `BigInt`. Before, `÷` rounded down and
`%` went with the division that truncates, as in C: the two disagreed whenever the signs
differed, and the identity held only by luck.

This is the mathematical convention (the remainder of floored division is the one number
theory means by mod) and that of Python, Ruby, Lua, Haskell's `div` and `mod` and Lean's
`fdiv` and `fmod`, in which `nv prove` now states it. C, Java, Go, Rust and Swift truncate, a
habit that comes from the instruction and not from any use. What they give is still there by
name: `a.remainder(b)` on an int, `fmod(a, b)` on floats, `quotient` and `remainder` on a
`BigInt`. Declined: Euclidean division, where the remainder is never negative whatever the
divisor (`rem_euclid` of Rust, Lean's `/` and `%`). It agrees with flooring for every divisor
above zero, which is every divisor in practice, and `÷` already rounds down.

## ASCII spellings, and contextual words

Every symbol has an ASCII spelling, so a program can be typed on any keyboard, and `nv fmt`
writes the symbols. The quantifier words (`forall`, `exists`, `sum`, `product`) and `div` are
words only where they can be nothing else: `sum` and `exists` are too useful as names to
reserve. `!in` follows Kotlin; `not in` would need `not`, which is not a word. Likewise
`static`, `override`, `get` and `set`, the contract words, and `from`, `after` and `default` in
the arms of a `select`, are words only in their places.

## Holes are a function

`todo()` takes the type its place needs and panics if reached, and `nv check` lists each with
that type. It is a function, not syntax: `todo("why")` carries a note.

## Contracts

`requires` and `ensures` lines open a body, are checked at run time and are left out of a
release build. They are written as conditions a prover can be given
([ADR-005](ADR-005-proofs-in-lean.md)).

- **Which run.** In the library and in installed packages a program checks `requires` only: a
  broken precondition is the caller's mistake, anything else the dependency's own, to be found
  when the dependency is tested. This is what lets the library carry full contracts without
  slowing any program.
- **A clause opens a body, and every body that a caller reaches takes one**: a computed
  property, its setter, and the subscripts take clauses exactly as a method does.
- **`requires` in the body of a class, struct or record** is the precondition of its
  constructor. It is checked before the object exists, so it names the parameters only; what
  holds of the fields is an `invariant`. Being a `requires` it runs in a dependency too, where
  an invariant does not. A line in the body was chosen over a clause on the declaration line
  (which is already long) and over an `init` block (a second place for the same thing).
- **A class invariant is checked after the members that change the object**: a `pub` method, a
  `pub` setter and a `pub` `[]=`. Not after a getter or `[]`, which an invariant may itself
  call. And not after a method that is not `pub`: an invariant is what a client of the class may
  rely on, and a private method is a step of a public one, which may leave the object out of
  order while it works and is held to the invariant when it returns. That is the rule of Eiffel,
  of D and of the Java Modeling Language, where a helper is no boundary; checking every method
  would refuse the helper that is called halfway through a change.
- **A function that yields takes `requires`**, which is checked at the call, where the caller
  can be told, and not when the first element is asked for. It takes no `ensures`: there is no
  one moment at which a sequence has been given, and what would hold of its elements is a claim
  where they are used.
- **Claims are statements.** `∀ x ∈ xs: p` on a line of its own says that p holds and panics
  with a counterexample; property tests are claims over `arbitrary<T>()`, and a claim at the top
  level of a file is a law that `nv test` runs. There is no separate property-testing library
  or syntax. `∃ x ∈ xs: p` is a claim too, and fails saying that p holds for no x; over
  `arbitrary` it is the error `claim-not-testable`, since a sample that holds no witness says
  nothing about whether there is one.
- **The edges are asked for.** `arbitrary<int>(edges: true)` adds the ends of `int` and their
  neighbours, and for a float the largest and smallest magnitudes. Not by default: a function
  over the numbers a program meets is rightly claimed over those, and with the edges in every
  sample each such claim fails on `-9223372036854775808` for a reason beside its point.
- **A generator is of numbers, bools, chars, strings, arrays, tuples and optionals.** An object
  is made in the claim from a tuple that is drawn (`∀ (w, h) ∈ arbitrary<(int, int)>(): …
  Rect(w, h)`), a map from an array of pairs. Declined: generating a class from its fields. A
  constructor has a `requires` and a class an invariant, and a generator that fills in fields
  either breaks them or has to solve them; the program knows how its objects are made.

## Names by file

A name at the top level of a file is looked up in the file's own declarations, then in those of
the files it imports, then in the library. A name that two imported files both declare is the
error `ambiguous-name` where it is used, and `module.name` says which. What a file neither
declares nor imports it does not see. This is the rule of Swift, Kotlin and Haskell. Before it
there was one table for the program: the function declared last took every call of its name, so
two files that each had `make()` ran one of them from both, without an error. Left as it was:
the library's modules still share their names first come, first served.

## Inside a type, its own names first

Inside a class, struct or record a bare `name(…)` is the type's method, field or property of that
name where it has one, and only then a function of the file or of what it imports: the nearest
scope, as in Kotlin, Swift, Java and C#. Before, that was so in the library's files alone; in a
program a function of the file took the call from the method, so the same file meant one thing as
a module of the library and another as a program (std.sql met it twice, under `nv test --std`),
and a function added at the top of a file could quietly take the calls inside a class below it.
Declined: an error wherever both exist, which would let a function in an imported file break a
class that never meant it. A method that means the function of the same name calls it by its
module, or one of the two is renamed.

## Top-level lets are set in the order they read each other

A `let` or `var` at the top level is set after the ones its initialiser reads, directly or through the functions it reaches, and among those that are ready in the order written. This is Go's rule for package variables. Functions and types are already used above their declarations, so a rule by position would make values the one thing whose place in the file matters; and before this a `let` that read one declared below it got an empty array or a zero with no error, which is how a table in `std.html` came to be empty.

Declined: the order written with an error for a forward read (Java's static fields, and Swift in `main.swift`), which forbids what the rest of the language allows; setting each on first use (Swift elsewhere, Rust's `LazyLock`), which puts a test on every read and makes the moment an effect happens depend on who reads first; and the order written with whatever is there (Kotlin, C++ across files), which is the silent wrong value. A cycle has no order and is the error `initialisation-cycle`. The analysis is by reference and not by what runs, so a function that is only named counts as called, as in Go.

## Sequences, and values that may be missing

The aim: a function reads as what it does, in steps one after another, and not as loops and
tests inside one another.

- **A sequence is pulled from, and has no second vocabulary.** `Sequence<T>` has the methods of
  an array under the same names; the ones that give a sequence do nothing until asked. A method
  a sequence lacks is the array's, on `toArray()`.
- **`yield` is a state machine**: the function is an LLVM coroutine whose frame is a block of
  the collected heap, so the collector sees what the function holds between two elements and no
  thread is started. A sequence costs a call or two an element; that is accepted, since the
  inner loop of numeric code stays a `for`, which is what is vectorised.
- **What to do without a value is said where the value is taken**: after `??` may stand
  `→ value`, `return`, `break`, `continue` or `throw e`, so the rest of the function is not
  inside an `if let`.
- **`a ?▷ f(_)`** is `f(a)`, or nil when `a` is nil. Chosen over methods on `T?`
  (`opt.map(f)`), which would need lambdas, a closure for each step, and a second meaning of
  `map`; the pipe is a test and a call. On a `Result` an `Err` passes by the same way, and a step
  that gives a `Result` is not wrapped in another (first refused, with a message that said what to
  write instead; allowed after the same writer wrote it four times in a day: one way to pass by
  what is missing, whichever way it is missing).
- **`??` and `?▷` bind tighter than a comparison and looser than arithmetic**, as `??` does in
  Swift and `?:` in Kotlin: `a ?? 0 > 5` is `(a ?? 0) > 5`, and `a ?▷ f(_) == b` compares what the
  step gave. In C# and JavaScript `??` is looser than a comparison, where `a ?? b > c` is a default
  of a bool, which nobody means of a number that may be missing; they were first here too, and
  `a ?▷ f(_) == b` was then `a ?▷ (f(_) == b)`, a `bool?` where a `bool` was wanted. Arithmetic
  stays tighter, so `a ?? b + 1` is a default of `b + 1`, as in all four.
- **A step is run or passed by whole.** `room ?▷ _ - write(x)?` writes nothing when `room` is
  nil, exactly as `a?.f(g())` calls no `g` in Swift, Kotlin and C#; that is what passing by means,
  and it stays. What the compiler refuses (`step-passed-by`) is an `e?` or an `e ?? → …` in a step
  whose `e` does not read the value that comes through: leaving the function would then turn on a
  value the test never looks at, which is what Rust refuses too, where a `?` inside the closure of
  `map` does not leave the function around it. A call with some other effect in a step is not
  refused, since only a `pure fn` is known to have none. `map` and `flatMap` on a `T?` or a
  `Result` stay declined; calling one says to write the pipe.
- **What a function that returns nothing gives is not used.** A method called on it, a member asked
  of it, or the call in a string is the error `no-value`: `q.set(k, v).toString()` compiled and was
  the text `()`. A `let` of such a call, and passing it where a type parameter stands, are left
  alone, since generic code (a task of a function that returns nothing) needs them.
- **A function may give `int?` where it gave -1**: a function of the program that returns
  `int?`, `float?` or `bool?` has a second entry that writes the value to a place of the
  caller's, so taking the result apart at once allocates nothing.

Declined: a step in an interval (`[0, n[ by 2`; `chunked` and `enumerate` covered the cases
met), `while let` (a `for` over a sequence, or `?? break`), and a sequence that is closed when
dropped (nothing runs when the collector reclaims an object).

## Building collections

A comprehension builds a map in the shape of the map literal (`[k: v for …]`), each `for` of a
comprehension and a `for` statement may have its own `if`, a lambda takes a tuple apart
(`(a, b) → …`), and collections have `setAll`, `copy` and `pushAll`. These came from reading the
first packages written outside this repository: of the loops whose body was one statement, most
only filled a map or appended to an array. A loop run for its effect stays a loop.

## Not to be built: `@extern(cxx:)` and `@CLayout`

Both were in the first sketch of the language. They are the errors `no-cxx-extern` and
`no-c-layout`, which say what to write, and are not to be taken up again without a program that
needs one.

- `@extern(cxx:)` would need the name mangling of two ABIs (Itanium and Microsoft), and a name
  alone still says nothing of overloads, templates, inline functions or `this`. A `@cpp` block
  has all of it, since the C++ compiler reads the call.
- `@CLayout` would be a second representation of a struct in memory, through the emitter, the
  collector, generics and the package ABI. What it buys is passing a struct to C without naming
  its fields in an `@c` block, and no program has needed that. The one thing that would bring
  it back is bindings generated from C headers, for a library that takes structs by value.

## One of these values: `x ∈ {a, b}`

`[a, b]` after `∈` or `in` is the interval, which is the notation the language is built on
(`∑ i ∈ [1, n]`, `c ∈ ['a', 'z']`), and a list of two there was the one thing with no direct
spelling: `status ∉ [204, 304]` was true of every status between, in `std.http` itself, and
`for port in [80, 443]` runs 364 times. No rule can tell which the writer meant, and a warning
would stand on every interval of two literals. So the other meaning has its own notation, the
one mathematics has for it: braces. `x ∈ {204, 304}` and `for port in {80, 443}` are exactly
those values, of any type and any number, after `∈`, `∉` and `in` and nowhere else (it makes an
array, in the order written; there is no set type behind it). The error `pair-is-interval` and
the guide say so. Declined: reading two literals as a list in a condition (the same brackets
would mean two things by where they stand), and `a..b` for the interval (above).

## A lambda of several statements is the trailing one

`xs.forEach { x →` with the statements on the lines below and `}` under them, as Kotlin and
Swift write it. Braces are what tell the lexer that the lines inside count again, although the
brackets of a call may be open around them; a lambda among the arguments stays one expression,
and statements under it there are the error `lambda-block`. Declined: a block under `x →` inside
the brackets with no brace (what a writer from Python tries first): where it ends would hang on
indentation inside brackets, which join lines everywhere else.

## A filter on a quantifier

`∑ x ∈ xs if p(x): f(x)`, as a `for` and a comprehension have it, and as the condition under a
∑ is written on paper. A term left out counts as the operation's own nothing (0, 1), and for `∀`
and `∃` the filter is `p ⇒ q` and `p ∧ q`, so a claim and a proof see an ordinary quantifier.

## Other choices

- A number is read in a radix with `"ff".toInt(16)` and written in one with `n.inRadix(16)`
  (2 to 36; the prefix `0x`, `0o` or `0b` of that radix may stand in front). `s.count(…)` takes a
  condition on a character, a text or a character, and with nothing is the length.
- An array is not repeated with `*`: in Python the elements of `[[0] * 3] * 2` are one array
  twice. The error says to write the comprehension `[0 for i in [0, n[]`, which makes the value
  anew each time.

- A character by its number is `\u{…}` with one to six hexadecimal digits, in a string and in a
  `char`, as Rust, Swift and JavaScript write it: one form for every character, where the
  `\uXXXX` and `\UXXXXXXXX` of C, Java and Python are two and the first of them needs a pair for
  an emoji. `\uXXXX` is still read. No `\x41`: a `str` is characters, and a byte belongs in `Bytes`.
- `main` takes no parameters: the arguments of the command line are `args()` of std.process, and
  `fn main(args: [str])` is the error `main-parameters`. It compiled before and was called with
  nothing in its parameter.
- `break` and `continue` mean a loop of the function they are written in. In a lambda, also one
  given to `forEach`, they are the error `jump-outside-loop`, as in Kotlin and Swift; Ruby and
  Smalltalk let a block leave the method around it, which needs a closure that can unwind its
  caller.
- A lambda where a function that may be nil is wanted takes its parameter types from that
  function, as if it could not be nil.

- A match arm is `pattern: → expr`, or `pattern:` followed by an indented block.
- A float always prints with a decimal point.
- `guard` takes only `let`, with an error that says what to write.

## The constant is `ℯ`, and `e` is a name

Euler's number is `ℯ` (U+212F, the letter Unicode has for it), written `math.e` in ASCII as π
is `math.pi`. A bare `e` is an ordinary name, so `Err(e)`, `e → …` and `for e in edges` need no
rule. Before, `e` was the constant unless a variable, parameter, field or global hid it: a rule
with five cases, and in a method of a struct with a field `e` it once gave 2.718… silently. An
`e` that names nothing says where the constant is. Julia writes `ℯ` for the same reason.

## Comparisons chain as in mathematics

`0 ≤ i < n` is `0 ≤ i ∧ i < n` with `i` evaluated once, and so is any chain that keeps one
direction (`<` and `≤` with `==`, or `>` and `≥` with `==`), as in Python and Julia and on
every blackboard. A chain that turns (`a < b > c`) or holds `≠` is the error
`chained-comparison`: mathematics does not write them, and `a ≠ b ≠ c` reads as all three
differing, which it would not mean. `nv prove` is given the conjunction.

## Where a value is missing or is an error

- **`x?` needs somewhere to pass the error.** In a function that returns no `Result` it is the
  error `nowhere-to-pass`; it panicked with the error's message before, so a program that
  compiled could stop on a file that was not there. `main` and a test are the ends of a
  program, and there `?` still ends it with the message, as Rust's `main` and Swift's top level
  do.
- **A `Result` in a string is the error `result-in-text`.** `"{row.text("name")}"` printed
  `Ok("Ada")`: it compiled, and the program said the wrong thing. A `Result` that is dropped
  was an error already, and one that is formatted is dropped the same way. `{r?}`, `{r ?? d}`
  or a `match` say what is meant, and `r.toString()` or `print(r)` alone still show one while a
  fault is looked for.
- **`?.` on a `Result` is `?` and then the member**: `f()?.name` passes the error on and reads
  the name. The two readings of the characters were `(f()?).name` and a `?.` that a `Result`
  has no meaning for, so only one of them was ever a program.
- **A chain stops at the first nil**: in `a?.b.c()` what follows the `?.` is passed by with it,
  as in Swift, Kotlin, C# and JavaScript. Before, each step needed its own `?.` although only
  the first could be nil.
- **`??` may name the error**: `f() ?? e → page(e)`, and `?? e → return v`, `?? e → throw
  Wrapped(e)`. It is the lambda the right-hand side already looks like, over the one thing a
  `Result` has that a nil has not; on a value that may only be nil it is the error
  `no-error-to-name`. Rust's `unwrap_or_else(|e| …)` and Swift's `catch let e` are the same
  step. Declined: a `catch` clause, which would be a second error model.

## Words

A word of the language may be the name of a member: `q.where(…)`, `a.then(b)`, `x.in`, and
`fn where(…)` in the body of a type. After a `.` nothing but a name can follow, so no program
changes its meaning, and a library is free to use the word its subject uses (Kotlin, Swift,
C# and JavaScript all allow it there). A variable, a parameter and a top-level function still
cannot have such a name, since there the word would have to be told from the construct. `true`,
`false`, `nil`, `self` and `super` are values and are never members.

## Sealed classes

The body of a sealed class holds its variants and, below them, its methods, which are the
methods of every variant; an `extend` of a class that is not generic takes `static fn`, so
`Shape.parse(text)` is written where the type is. Where two variants meet (the arms of an
`if`, of a `match`, the sides of `??`, the elements of an array, the values of a map) the type
is the sealed class, as in Kotlin, Scala and OCaml. Before, the methods went in an `extend`
below, a function that makes a variant belonged to no type, and `if c then A() else B()` was a
type mismatch that a `let v: Shape` had to settle.

## Type parameters with a bound

`<T: I>` on a function or a type, and `where T: I` on a type, says that `T` is an `I`: a value
of `T` has the members of `I`, and a type given for `T` that is no `I` is the error
`bound-not-met`. It parsed before and meant nothing. This is bounded quantification as Java,
C#, Kotlin and Swift have it; the call goes through the object's table of methods, since
generics are erased. A static function named without its brackets is a value
(`rows.map(Doc.fromValue)`), which is how a generic type is told what a bound cannot say, how
one of its objects is made: `Mapped<Doc>("docs", Doc.fromValue)` in std.sql, where `Mapped<T:
Valued>` asks `toValue()` of the type itself. Declined: static members through a type
parameter (`T.fromValue(v)`), which is what type classes, traits and Swift's protocols give.
It needs a table of functions passed for each type argument beside its descriptor, a second
kind of dispatch, for what a function passed by name already says in one word.

## A literal of a library's type

A class marked `@literal("…")` may be written as a string literal where it is wanted: the text
between the values goes to its `literalText`, each `{value}` to the `literal…` method for its
type, and a `str` given in that place is the error `literal-text` with the annotation's advice.
`Sql` of std.sql is such a class and nothing in the compiler names it; a program's own type
for a shell command or a piece of HTML asks the same way. It is the tagged template of
JavaScript and the string interpolation handlers of C# and Swift, without a tag: the type that
is wanted chooses. A literal also takes its type from the other side of `+`, so `steps +
["create index …"]` is a `[Sql]`.

## Compile-time evaluation is declined

The candidate was evaluation at compile time as in Zig's `comptime`, to move `@derive`,
`@builder`, `@lazy` and `@config` out of the compiler. Declined: it is a second language
inside the first (an interpreter of NIR, types as values, a rule for what may run when), and
the cost falls on every tool that reads a program, the editor and the prover first. What it
was wanted for is done without it. A derivation writes Nordvest source from the syntax tree
(`parser/DeriveValue.kt`), which is elaborated, reported, proved and exported as any other
code, and a new one that needs no knowledge of types is written the same way. `@config` and
`@env` left the language: `Settings` of std.toml reads defaults, files, the environment and
the command line, as a library. `@builder` and `@lazy` stay as they are, each a few lines of
desugaring.

## `weak` marks a field, and `unowned` is gone

Memory is collected, so neither word is needed to break a cycle. `weak let` and `weak var` stay
with one meaning that is not about memory: the field is a reference to an object this one
belongs to, and is no part of its value. It is left out of printing, `==`, comparison, hashing
and `toValue()`, so two objects that point at each other can be printed and compared, which
without it never ends. It is only for a field of a type. `unowned` said the same with a
promise about lifetime that nothing checks any more, and is no longer a word.

## Mathematical notation that was declined

- **Set-builder comprehensions** (`{x² | x ∈ xs, x > 0}`): the comprehension in brackets says
  it already, `{a, b}` after `∈` means exactly those values, and `|` is bitwise or. A set is
  `Set.of([… for x in xs])`.
- **A matrix type with shapes checked by the compiler**: the shapes are numbers known when the
  program runs, so the check needs types that depend on values. A matrix is a class with a
  `requires` on its operations, which `nv prove` can be given.
- **Units of measure on `@newtype`** (F#): multiplying and dividing units needs arithmetic on
  types. A `@newtype` for each quantity keeps metres from seconds, which is the mistake that
  is made; a product of two is a function that says what it gives.
