# Nordvest Language Specification

> **Status**: Living document. It specifies the language as designed; see [Status](status.md) for what the compiler runs today.
> The normative grammar is [`docs/nv.peg`](nv.peg).
> This document provides the narrative rationale and detailed rules that accompany the grammar.

---

## Table of Contents

1. [Introduction](#1-introduction)
2. [Lexical Structure](#2-lexical-structure)
3. [Types](#3-types)
4. [Expressions](#4-expressions)
5. [Statements](#5-statements)
6. [Functions](#6-functions)
7. [Classes and Objects](#7-classes-and-objects)
8. [Value Types: Structs and Records](#8-value-types-structs-and-records)
9. [Interfaces and Extensions](#9-interfaces-and-extensions)
10. [Sealed Classes and Enums](#10-sealed-classes-and-enums)
11. [Null Safety](#11-null-safety)
12. [Error Handling](#12-error-handling)
13. [Generics](#13-generics)
14. [Modules and Visibility](#14-modules-and-visibility)
15. [Concurrency](#15-concurrency)
16. [Memory Management](#16-memory-management)
17. [Annotations and Metaprogramming](#17-annotations-and-metaprogramming)

---

## 1. Introduction

### 1.1 Language Goals

Nordvest is a statically typed, compiled, indentation-sensitive language designed around these principles:

- **Mathematical notation as a first class citizen.** Operators such as `∀ ∃ ∑ ∏ ∈ ∧ ∨ ¬ → ≤ ≥ ≠ ÷ ⊕` and the constants `π e ∞` are part of the grammar, not library symbols. Code that describes algorithms should look like the math it implements.
- **Null safety by default.** Every type is non-nullable unless explicitly suffixed with `?`. The compiler tracks nullability through the control flow and narrows types after checks.
- **Explicit error handling.** Errors are values. `Result<T, E>` and `?` propagation replace hidden exception paths. The `throws` keyword is syntactic sugar over `Result` for I/O-style errors.
- **Performance without ceremony.** Memory is reclaimed by a garbage collector; structs are value types; the language reaches down to SIMD, pointers, inline C and assembly where that pays.
- **Clean tooling.** A single `nv` CLI handles compiling, running, testing, formatting, documenting, and package management.

Not goals: a borrow checker, dynamic typing, and exceptions.

Nordvest draws from Python (whitespace, expressiveness), Kotlin (null safety, extension functions, primary constructors), Go (tooling, channels), and adds first-class mathematical notation.

### 1.2 Notation Used in This Document

Grammar productions are quoted from `docs/nv.peg`. PEG rules use `/` for ordered choice and `*`/`+`/`?` with their standard meanings. Code examples are written in Nordvest and are syntactically valid unless a `// ✗` comment marks them as invalid.

### 1.3 Program Structure

Every `.nv` file optionally begins with a `module` declaration followed by `import` statements, then top-level declarations (functions, classes, structs, records, interfaces, enums, sealed classes, extensions, type aliases, and global `let`/`var` bindings).

The entry point is a top-level `fn main()` or `fn main() → int`. The compiler emits a C-ABI `main` that calls it.

```
module myapp

import std.io

fn main()
    print("Hello, world!")
```

---

## 2. Lexical Structure

### 2.1 Source Encoding

Source files must be UTF-8 encoded. An optional BOM at the start of the file is consumed and ignored. The lexer NFC-normalises the entire source before tokenisation, so precomposed and decomposed forms of the same character are treated identically. See ADR-002.

### 2.2 Indentation

Nordvest uses significant indentation to delimit blocks. The lexer injects synthetic `INDENT` and `DEDENT` tokens:

- One tab character equals four spaces for the purpose of indentation comparison.
- Mixing tabs and spaces on the same leading-whitespace sequence is a `MixedIndentation` lexer error.
- `NEWLINE` tokens are suppressed inside open parentheses `()`, square brackets `[]`, and curly braces `{}` (trailing lambda bodies), allowing multi-line expressions to be written without continuation characters.
- A `DEDENT` is injected for each indentation level that is closed by a decrease in indentation. At end of file, all open indentation levels are closed.

### 2.3 Integer and Float Literals

| Form | Example |
|------|---------|
| Decimal integer | `42`, `1_000_000` |
| Hexadecimal | `0xFF`, `0xDEAD_BEEF` |
| Binary | `0b1010_1100` |
| Octal | `0o755` |
| Decimal float | `3.14`, `1.5e-3`, `6.022e23` |
| Float with underscore | `1_000.5` |

Underscores may appear anywhere within a numeric literal (but not at the start or end) as visual separators. They carry no semantic weight.

The type of an integer literal is `int` (64-bit signed) unless the context demands a narrower type. The type of a float literal is `float` (64-bit double) unless the context demands `float32`.

### 2.4 String Literals

**Ordinary strings** are delimited by `"..."`. They support:

- Escape sequences: `\n`, `\t`, `\r`, `\\`, `\"`, `\0`, `\{` (a brace that opens no interpolation), and a code point by its number: `\uXXXX` with four hexadecimal digits, or `\u{X…}` with one to six, which reaches those beyond U+FFFF (`"\u{1F600}"`). A character literal takes the same. A number that is no character (beyond U+10FFFF, or half of a surrogate pair) is an error.
- String interpolation: `{expr}` embeds the result of `expr` (converted via its `str()` method). `{expr:fmt}` passes a format specifier — e.g., `{x:.4f}` for four decimal places.
- Nested braces inside an interpolated expression are allowed and properly matched by the lexer's interpolation mode stack.

**Raw strings** `r"..."` contain no escape sequences and no interpolation — every character is literal. The multi-line form `r"""..."""` spans multiple lines and keeps every character between the delimiters, line breaks and indentation included. An ordinary string ends on its line.

```
let path = r"C:\Users\alice\docs"   // no escaping needed
let json = r"""
    {"key": "value"}
    """
```

### 2.5 Identifiers and Keywords

Identifiers begin with a Unicode `XID_Start` character (letter, underscore, or `_`) and continue with `XID_Continue` characters (letters, digits, underscores). The `_` alone is the blank identifier (discard pattern). Identifiers are NFC-normalised.

**Reserved keywords** (cannot be used as identifiers):

```
as break by catch class continue defer else enum extend false finally fn
for guard if import in init interface is let match module nil pkg pub
record return sealed select self spawn struct super then throw throws true
try type unsafe var weak where while xor yield
```

A reserved word may still be the name of a member: after a `.` or `?.` only a name can stand, so `q.where(…)`, `a.then(b)` and `x.in` are a method or a field of that name, and `fn where(…)` in the body of a type declares one. A variable, a parameter and a top-level function cannot have such a name. `true`, `false`, `nil`, `self` and `super` are never members.

**Contextual words** are words only where the grammar needs them and ordinary names anywhere else: `pure`, `static`, `override`; `requires`, `ensures`, `example`, `invariant`, `decreases`, `assert`, `model`; `get`, `set`; `par`, `parallel`, `gpu`, `copy`; `from`, `after`, `default` in the arms of a `select`; and the ASCII spellings `forall`, `exists`, `sum`, `product`, `div`. `try`, `catch` and `finally` are reserved and mean nothing (§5.8).

### 2.6 Unicode Operators and Constants

The lexer recognises the following Unicode tokens in addition to their ASCII equivalents:

| Unicode | ASCII alias | Meaning |
|---------|-------------|---------|
| `→` | `->` | Return type annotation / return statement |
| `∀` | `forall` | Universal quantifier |
| `∃` | `exists` | Existential quantifier |
| `∑` | `sum` | Summation quantifier |
| `∏` | `product` | Product quantifier |
| `∈` | `in` | Set membership / loop iterator |
| `∉` | `!in` | Not a member |
| `⇒` | `==>` | Implication |
| `∧` | `&&` | Logical AND |
| `∨` | `\|\|` | Logical OR |
| `¬` | `!` | Logical NOT |
| `≤` | `<=` | Less-than-or-equal |
| `≥` | `>=` | Greater-than-or-equal |
| `≠` | `!=` | Not-equal |
| `÷` `÷=` | `div` `div=` | Integer division (`//` is always a comment) |
| `⊕` `⊕=` | `xor` `xor=` | Bitwise XOR |
| `▷` `?▷` | `\|>` `?\|>` | Pipeline; the pipeline that passes nil by |

Every symbol has an ASCII spelling; `nv fmt` writes the symbol and
`nv fmt --ascii` the ASCII form. `forall`, `exists`, `sum` and `product` are
words only in front of a binding and `in` (`sum x in xs: x * x`), and `div`
only after an operand; anywhere else they are ordinary names. With a binding
in parentheses, `sum (a, b) in ps: a * b`, the colon tells the quantifier from
a call. The short form `∑ xs` has no ASCII spelling: write `sum x in xs: x`.
`and`, `or` and `not` are not words of the language. The constants `π`, `ℯ`
and `∞` are `math.pi`, `math.e` and `math.inf` in ASCII.

Built-in mathematical constants:

| Constant | Value |
|----------|-------|
| `π` | 3.141592653589793… |
| `ℯ` | 2.718281828459045… (U+212F; a bare `e` is an ordinary name) |
| `∞` | Positive infinity (`float`) |

**Disambiguation rules:**
- `//` is always the start of a line comment. There is no `//` integer-division operator; use `÷`.
- `^` is always the exponentiation operator; it is never bitwise XOR.
- `|>`, the ASCII spelling of `▷`, is recognised by maximal munch before `|` is considered as a bitwise OR operator.
- `->`/`→` as a return type annotation is distinguished from a lambda body by context.

### 2.7 Comments

```
// Single-line comment — from // to end of line.

/* Multi-line block comment
   can span many lines. */

/**
 * The first whole number whose square root is r, if there is one.
 *
 * The summary is the first paragraph. Any paragraphs may follow it.
 *
 * nil:  r is negative or not a whole number.
 * see:  isqrt
 */
fn squareOf(r: float) → int?
    example squareOf(3.0) == 9
    → if r ≥ 0.0 ∧ r == r.floor() then (r * r).toInt() else nil
```

A doc comment (`/** ... */`) belongs to the declaration that follows it. Its
body is Markdown in a fixed shape: a summary (the first paragraph), any number
of paragraphs, and then fields, each a name from a closed set and a colon:

| Field | Says |
|---|---|
| `nil:` | When a function that returns `T?` gives nil. |
| `Err:` | When a function that returns a `Result` or `throws` fails. |
| `panics:` | When it panics. |
| `aka:` | Names the same thing has in other languages, separated by commas. |
| `see:` | Related declarations, separated by commas. |

A field's value runs on over the lines indented past its name, up to a blank
line or the next field. Fields come last. There is no `@param` or `@return`:
the signature says those, and what can be checked is written as `requires`,
`ensures` and `example` clauses (section 6.6). `nv doc --check` reports a
public declaration with no summary, a function that can give nil or fail with
no `nil:` or `Err:`, and a `see:` that names nothing. `nv api` and
`nv outline` print the summaries; `nv api --search` looks in `aka:`.

Doc comments are not part of the syntax tree: the tools read them from the
comments in front of each declaration.

---

## 3. Types

### 3.1 Primitive Types

| Type | Width | Notes |
|------|-------|-------|
| `int` | 64-bit signed | Default integer type |
| `int8` | 8-bit signed | |
| `int16` | 16-bit signed | |
| `int32` | 32-bit signed | |
| `int64` | 64-bit signed | Alias for `int` |
| `float` | 64-bit IEEE 754 | Default float type |
| `float32` | 32-bit IEEE 754 | |
| `float64` | 64-bit IEEE 754 | Alias for `float` |
| `bool` | 1-bit | `true` / `false` |
| `str` | — | UTF-8 string (immutable, heap-allocated) |
| `byte` | 8-bit unsigned | Raw byte |
| `char` | Unicode scalar | Single Unicode code point |

A `+ - * ^` on `int` whose result does not fit panics, and wraps in a release build (§6.6). Integer widening (e.g., `int32` to `int`) is implicit. Narrowing requires an explicit cast.

Float literals widen to `float64` unless the target type is `float32`. In arithmetic between an `int` and a `float` the `int` is widened; `x.toFloat()` says so explicitly.

### 3.2 Nullable Types

Appending `?` to any type makes it nullable: the value may be `nil` or an instance of `T`.

```
let name: str? = nil
let count: int? = 42
```

All types are non-nullable by default. Attempting to assign `nil` to a non-nullable binding is a compile error. The compiler tracks nullability through control flow (see §11).

### 3.3 Collection Types

| Syntax | Description |
|--------|-------------|
| `[T]` | Ordered array of `T`, zero-indexed |
| `[K: V]` | Map from `K` to `V` |
| `[[T]]` | Two-dimensional matrix of `T` |

**Array literals:** `[1, 2, 3]`, empty: `[]`  
**Map literals:** `["a": 1, "b": 2]`, empty: `[:]`  
**Matrix literal:**
```
let M: [[float]] = [
    [1.0, 2.0],
    [3.0, 4.0],
]
```

The empty literals `[]` and `[:]` require a type annotation on the binding (or explicit type parameter) to resolve the element/key-value types.

Array indexing: `a[i]` (zero-indexed). Matrix indexing: `M[row, col]`. Out-of-bounds access panics.

### 3.4 Tuple Types

Positional tuple: `(T, U)`. Named-field tuple: `(x: T, y: U)`.

```
fn minmax(values: [int]) → (int, int)
    → (values.min(), values.max())

fn divmod(a: int, b: int) → (quotient: int, remainder: int)
    → (a ÷ b, a % b)
```

Destructuring at the call site:

```
let (lo, hi) = minmax([3, 1, 4])
let (q, r)   = divmod(17, 5)
let (_, rest) = divmod(100, 7)   // _ discards a field
```

Named fields can be accessed by name: `result.quotient`.

### 3.5 Function Types

Function types are written `fn(T, U) → R`. A function that returns nothing uses the unit type `fn() → ()`.

```
let transform: fn(int) → int       = square
let compare:   fn(int, int) → bool = (a, b) → a < b
let callback:  fn() → ()           = () → print("done")
```

### 3.6 Generic Types

Generic type parameters are written in angle brackets: `List<T>`, `Map<K, V>`. Constraints use `:` for a single bound or a `where` clause for multiple bounds. Associated types (`type Item`) in interfaces create implicit genericity over the element type (see §9.3 and §13.3).

### 3.7 Result and Error Types

`Result<T>` is shorthand for `Result<T, Error>` where `Error` is a built-in interface:

```
interface Error
    fn message() → str
    fn cause()   → Error?   // default: nil
```

`Result<T, E>` holds either `Ok(value: T)` or `Err(error: E)`. `Err("string")` constructs a simple string-backed `Error`.

The `?` suffix operator propagates errors upward (see §12.2).

### 3.8 Type Aliases

```
type Meters = float
type IntPair = (int, int)
```

Type aliases are transparent: `Meters` and `float` are structurally equivalent. For a distinct nominal type, use `@newtype` (§17.3).

---

## 4. Expressions

### 4.1 Operator Precedence

Operators are listed from lowest to highest precedence:

| Level | Operators | Associativity |
|-------|-----------|---------------|
| 1 | `▷` / `\|>` | left |
| 2 | `⇒` / `==>` | right |
| 3 | `∨` / `\|\|` | left |
| 4 | `∧` / `&&` | left |
| 5 | `¬` / `!` | prefix (right) |
| 6 | `==` `!=`/`≠` `<` `>` `<=`/`≤` `>=`/`≥` `∈` `∉` `is` | non-associative |
| 7 | `??` `?▷` / `?\|>` | left |
| 8 | `\|` (bitwise OR) | left |
| 9 | `⊕` / `xor` (bitwise XOR) | left |
| 10 | `&` (bitwise AND) | left |
| 11 | `<<` `>>` | left |
| 12 | `+` `-` | left |
| 13 | `*` `/` `%` `÷` | left |
| 14 | unary `-` `~` | prefix (right) |
| 15 | `^` (exponentiation) | right |
| 16 | `?.` `!` `?` `as?` `as!` | postfix / left |
| 17 | `()` `[]` `.` | left |

`??` and `?▷` bind tighter than a comparison and looser than arithmetic, as the same operators do in
Swift and Kotlin: `count ?? 0 > 5` is `(count ?? 0) > 5`, `a ?▷ f(_) == b` is `(a ?▷ f(_)) == b`, and
`a ?? b + 1` is `a ?? (b + 1)`. A step that compares is written in brackets: `n ?▷ (_ > 2) ?? false`.
`▷` binds loosest of all, so its step is a whole expression: `x ▷ _ + 1 > 2` is `(x + 1) > 2`.

Unary minus binds looser than `^`, as in mathematics: `-x^2` is `-(x^2)`, and a negative base is written `(-x)^2`. The exponent may carry a sign of its own: `2^-1` is `2^(-1)`. Unary minus still binds tighter than `*` and `+`: `-x * y` is `(-x) * y`.

### 4.2 Arithmetic, Comparison, and Logical Operators

Standard arithmetic operators: `+`, `-`, `*`, `/` (float division), `%` (modulo), `^` (exponentiation), `÷` (integer division — the only integer division operator; `//` is a comment).

`÷` rounds down, and `%` is what that division leaves: `a == (a ÷ b) * b + a % b` for every `a` and every `b` but zero. The remainder has the sign of the divisor, so for a divisor above zero it is in `[0, b[`: `-7 ÷ 2` is -4 and `-7 % 2` is 1, and `(i - 1) % n` is an index. Floats do the same. The remainder of the division that rounds towards zero, which is what `%` gives in C and Java, is `a.remainder(b)` on an int and `fmod(a, b)` on floats.

Comparison operators return `bool`: `==`, `!=`/`≠`, `<`, `>`, `<=`/`≤`, `>=`/`≥`.

Comparisons chain as in mathematics: `0 ≤ i < n` is `0 ≤ i ∧ i < n`, with `i` evaluated once. A chain keeps one direction, `<` and `≤` or `>` and `≥`, and `==` may stand among either; one that turns (`a < b > c`) or holds `≠` is the error `chained-comparison`.

Logical operators: `∧` (`&&`), `∨` (`||`), `¬` (`!`). Evaluation short-circuits: `∧` does not evaluate its right operand if the left is `false`, and `∨` does not if the left is `true`. `and`, `or` and `not` are not words of the language.

The built-in constants `π`, `ℯ`, `∞` are of type `float`.

```
fn circleArea(r: float) → float
    → π * r^2

fn clampedDiv(a: int, b: int) → int
    → a ÷ b     // integer division, not float
```

### 4.3 Bitwise Operators

Bitwise operators act on integer values at the bit level:

| Operator | Meaning |
|----------|---------|
| `&` | Bitwise AND |
| `\|` | Bitwise OR |
| `~` | Bitwise NOT (complement) |
| `⊕` / `xor` | Bitwise XOR |
| `<<` | Left shift |
| `>>` | Right shift (arithmetic) |

Compound assignment forms: `&=`, `|=`, `⊕=`/`xor=`, `<<=`, `>>=`.

```
let flags = 0b1010 & 0b1100    // 0b1000
let mask  = 0b1010 | 0b0101    // 0b1111
let xord  = 0b1010 ⊕ 0b1100   // 0b0110
let hi    = 1 << 8              // 256
```

### 4.4 Lambda Expressions

```
// Single parameter — no parens needed
let double  = x → x * 2

// Multiple parameters — parens required
let add     = (x, y) → x + y

// No parameters
let noArgs  = () → print("hi")

// Explicit parameter types (inferred from context when omitted)
let stringify: fn(int) → str = x → "{x}"
```

**Capture semantics:** Closures capture variables from the enclosing scope by reference by default. To snapshot a value at the time the closure is created, use `[name]` in a capture list before the parameters: `[x] y → x + y`. A spawned block must use `[copy name]` to capture a `var`.

### 4.5 Pipeline Operator

`▷` passes the left-hand value as an argument to the right-hand call. `_` is the positional hole that receives the piped value; when `_` is absent the value is passed as the first argument.

```
fn process(raw: [float]) → [float]
    → raw
        ▷ positive                   // positive(raw)
        ▷ scale(_, 2.0)              // _ receives the result so far
```

Desugaring: `a ▷ f(_, b)` ≡ `f(a, b)`.

`?▷` is the same pipe for a value that may be missing: `a ?▷ f(_)` is `f(a)` when `a` has a value and `nil` when it has none, and its type is nullable. It binds as `??` does, tighter than a comparison (4.1), so a default may follow a chain of them and what they come to may be compared: `a ?▷ f(_) == b`. A left-hand side that can never be nil is an error.

On a `Result` it does the same with a failure: `r ?▷ f(_)` is the `Err` of `r` as it is, or `f` of its value. Where `f` gives a value the outcome is `Ok` of it, and where `f` gives a `Result` itself the outcome is that `Result`, which must fail with the same type of error; so steps that can each fail follow one another, and the first error is the one that comes out. A `??` at the end gives the value or another.

A step is run or passed by whole, as `a?.f(x)` does not compute `x` for a nil, so what is to happen either way is written before the pipe. The compiler refuses the case it can see: an `e?` or an `e ?? → …` inside a step, where `e` does not read the value that comes through, would leave the function only when there is a value (`step-passed-by`). `given ?▷ parse(_)?` is accepted: it reads the value, and passes the error of reading it up.

```
let port = read("port") ?▷ parse(_) ?▷ _ + 1000 ?? 8080     // read and parse each give a Result
```

A call of a function that returns nothing has no value: calling a method on it, asking it for a member or putting it in a string is the error `no-value`. (`q.set(k, v).toString()` would otherwise be the text `()`, where the writer took `set` to give the object back.)

```
let width = fields.get(2) ?▷ _.toInt() ?▷ _ * 2 ?? 80
```

### 4.6 Quantifier Expressions

Quantifiers desugar to loops over anything a `for` runs over (§5.4). The binding variable (before `∈`/`in`) is scoped to the quantifier body.

| Form | Result type | Semantics |
|------|-------------|-----------|
| `∀ x ∈ coll: pred` | `bool` | `true` if `pred` holds for every element |
| `∃ x ∈ coll: pred` | `bool` | `true` if `pred` holds for at least one element |
| `∑ x ∈ coll: expr` | numeric | Sum of `expr` over each element |
| `∏ x ∈ coll: expr` | numeric | Product of `expr` over each element |
| `∑ x ∈ coll if cond: expr` | as without `if` | Only the elements `cond` holds for: a term that is left out counts as 0 in `∑` and 1 in `∏`, and is not computed; `∀ … if p: q` claims `q` of those elements only (`p ⇒ q`), and `∃ … if p: q` looks among them only (`p ∧ q`) |
| `∑ coll` | numeric | Direct sum of the collection elements |
| `∏ coll` | numeric | Direct product of the collection elements |

Imperative block form — `∀` and `∃` can open a statement block using `→`. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

```
∀ v ∈ values →          // like: for v in values
    print(v)

∃ v ∈ values: v < 0.0 → // runs body for the first negative value, then stops
    print("First negative: {v}")
```

**Claims.** `∀ x ∈ coll: pred` on a line of its own is a statement that `pred` holds for every element. If it does not, the program panics with the claim as written and the first element that breaks it; inside a `@test` function that fails the test.

```
∀ x ∈ readings: x ≥ 0.0
// panic: ∀ x ∈ readings: x ≥ 0.0 fails for x = -4.5
```

The one exception keeps a quantifier usable as a result: as the last line of a function declared to return `bool`, `∀` is the value returned. `∃` as a statement is not a claim.

`arbitrary<T>()` gives an array of 100 values of `T`, small and simple ones first, and `arbitrary<T>(count: n)` gives `n`. `T` may be `int`, `float`, `bool`, `char`, `str`, an enum, or an array, tuple or nullable of those. The values are the same on every run; in a test file every `@test` function starts from the same point. A claim written directly over `arbitrary<T>()` is a property test: when it finds a counterexample it looks for a simpler one that also fails (a number nearer zero, a shorter array or string) and reports that. A condition that panics counts as false, and the panic is part of the report.

`arbitrary<T>(edges: true)` puts the ends of `int` and their neighbours, and for a float the largest and the smallest magnitudes, among the values. `∃ x ∈ xs: p` on a line of its own is a claim as well and fails saying that `p` holds for no `x`; over `arbitrary` it is the error `claim-not-testable`. An object is made in the claim, from a tuple that is drawn.

```
@test fn sortingTwiceChangesNothing()
    ∀ xs ∈ arbitrary<[int]>(): xs.sorted().sorted() == xs.sorted()

@test fn additionCommutes()
    ∀ (a, b) ∈ arbitrary<(int, int)>(): a + b == b + a
```

### 4.7 Range Expressions

Range notation mirrors mathematical interval notation:

| Syntax | Meaning | Equivalence |
|--------|---------|-------------|
| `[a, b]` | Closed interval | `a ≤ i ≤ b` |
| `[a, b[` | Half-open (left closed) | `a ≤ i < b` |
| `]a, b[` | Open interval | `a < i < b` |
| `]a, b]` | Half-open (right closed) | `a < i ≤ b` |

Ranges are valid in `for` loops, `match` arms, and slice expressions.

```
for i in [0, n[          // 0 … n-1 — standard array traversal
    print(i)

let middle = primes[1, 4[   // slice: elements at indices 1, 2, 3
```

**Disambiguation from array literals:** a leading `[` followed by an expression, `,`, and another expression followed by `[` or `]` is always parsed as a range. A leading `[` followed by comma-separated values is an array literal.

### 4.8 List Comprehensions

```
let squares = [x^2    for x in [1, 10]]            // 1, 4, 9, …, 100
let evens   = [x      for x in primes if x % 2 == 0]
let grid    = [i + j  for i in [0, 3[ for j in [0, 3[]  // nested generators
```

`∈` and `in` are interchangeable in comprehensions. Multiple generators are evaluated as nested loops (leftmost is outermost). An optional `if pred` guard filters elements before the body expression is evaluated.

Each generator may be written with its own `for` and may have its own guard, which is tested before the generators after it run:

```
let pairs = [(a, b) for a in [1, 9] if a % 2 == 1 for b in [a, 9] if a + b == 10]
```

With `key: value` in front the comprehension builds a map, in the shape of the map literal. A key that comes twice keeps its last value:

```
let lengths = [w: w.length for w in words]          // [str: int]
```

### 4.9 Match Expressions

`match` is an expression (and can also be used as a statement). The compiler enforces exhaustiveness.

```
fn classify(n: int) → str
    match n
        0:          → "zero"
        1 | 2 | 3:  → "small"
        [4, 9]:     → "medium"
        [10, 99]:   → "large"
        _:          → "huge"
```

Arm forms:
- **Literal value:** `42:`
- **Range:** `[a, b]:` — uses the same interval notation as §4.7
- **Sealed class variant:** `Dog(name):` (see §10.1)
- **Wildcard:** `_:` matches anything (required when not all cases are covered)
- **Several values or variants:** `1 | 2 | 3:`, `A | B:` — they share one arm body. The separator is `|`, not a comma
- **Guard clause:** `[90, 100] if score ≠ 100:` — arm is selected only if the guard is true
- **Let binding in arm:** `(200, let b):` — binds part of the matched value. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

Each arm body is either an inline `→ expr` or an indented block of statements. Inline arms that span multiple logical lines use an indented block.

### 4.10 Inline If Expressions

The `then` keyword distinguishes the inline (expression) form of `if` from the statement form:

```
fn signum(x: float) → int
    → if x > 0.0 then 1 else if x < 0.0 then -1 else 0

let abs = x → if x < 0.0 then -x else x
```

The `else` branch is mandatory in the inline form. There is no ternary `?:` operator; `?` is reserved for nullable types and error propagation.

### 4.11 Type Tests and Casts

| Operator | Result type | Semantics |
|----------|-------------|-----------|
| `expr is T` | `bool` | Tests whether `expr` has type `T`; narrows the type in the then-branch |
| `expr as? T` | `T?` | Safe cast — returns `nil` if the value is not a `T` |
| `expr as! T` | `T` | Forced cast — panics at runtime if the value is not a `T` |

**Smart cast with `is`:** if `v is Circle` is the condition of an `if` statement, the variable `v` has type `Circle` (not `Shape`) within the then-branch, without an explicit cast.

```
if shape is Circle
    print(shape.radius)   // shape: Circle in this branch
```

### 4.12 String Interpolation

Inside a double-quoted string, `{expr}` embeds the string representation of `expr`. `{expr:spec}` passes a format specifier:

| Specifier | Meaning |
|-----------|---------|
| `:.4f` | Float with 4 decimal places |
| `:.2f` | Float with 2 decimal places |
| `:6d` | Integer padded to width 6 |
| `:s` | String (default for `str`) |

Nested braces inside the interpolated expression are matched by the lexer's interpolation mode stack, so `{"key": value}` works correctly.

A `Result` in a string is the error `result-in-text`: its text would be `Ok(…)` or `Err(…)`, never the value. Write `{r?}`, `{r ?? other}` or a `match`; `r.toString()` and `print(r)` alone show the `Result` itself.

**A literal of a class.** A class marked `@literal("advice")` may be written as a string literal wherever a value of it is wanted (a parameter, a variable declared with the type, a returned value, the other side of `+`). The literal is not a `str`: it is `C.literal()`, then for each piece in order `literalText(text)` for the text between the places and, for each `{expr}`, the method named for the type of the value, `literalInt`, `literalStr`, `literal<Class>` for an object of a class or of one of its parents, and `literalNil()` for a bare `nil`; each gives the value the next is called on. A value whose type has no such method is the error `literal-value`, and a place takes no format. A `str` where the class is wanted is the error `literal-text`, with the annotation's advice: text that was put together elsewhere has its values already in it.

```
@literal("`Html.raw` makes one of markup the program itself made")
class Html
    var text: str = ""
    static fn literal() → Html
        → Html()
    fn literalText(markup: str) → Html
        text += markup
        → self
    fn literalStr(v: str) → Html
        text += escaped(v)
        → self

fn page(title: str) → Html
    → "<h1>{title}</h1>"              // the title is escaped, the markup is not
```

---

## 5. Statements

**A literal as a query.** `Sql` of `std.sql` is a class marked `@literal` (§4.12): where it is wanted, a string literal is not a `str`. Its text is SQL, each `{expr}` is a place in it, and the value is bound to the place and never written into the text. A raw string is a query without places. A value is an `int`, `float`, `bool`, `str`, `Bytes`, `Decimal`, `BigInt`, `Value` or nil (anything else is the error `literal-value`, and a place takes no format); an `Sql` in a place is put in as a part of the query. A `str` where an `Sql` is wanted is the error `literal-text`, so text that was put together elsewhere cannot be a query ([ADR-014](decisions/ADR-014-sql.md)).

```
db.query("select * from docs where owner = {who} and pages > {n}")    // select * from docs where owner = ? and pages > ?
let mine: Sql = "owner = {who}"
db.query("select * from {Sql.name(table)} where {mine}")
```

### 5.1 Variable Declarations

```
let x = 42           // immutable; type inferred as int
let name: str = "Alice"

var count: int = 0   // mutable; type explicit
var label: str       // mutable; must be assigned before use
```

`let` bindings are immutable after initialisation. Attempting to assign to a `let` binding is a compile error. `var` bindings may be reassigned any number of times with values of the same type.

Type inference is bidirectional: the type can be inferred from the initialiser, or the declared type can constrain the initialiser.

A `let` or `var` at the top level of a file is set before `main` runs. Where it is written does not decide when: each is set after the ones its initialiser reads, whether the initialiser names them or calls a function that does, as package variables are in Go. Among those that are ready, the one written first is set first. Two that each need the other first, or one whose initialiser reads itself, have no such order and are the error `initialisation-cycle`.

```
let total = prices.length * rate()      // set last: it reads prices, and rate() reads factor
let prices = [3, 5, 8]
let factor = 2

fn rate() → int
    → factor
```

A field of a type may be marked `weak` (§7.4); a variable takes no such word.

### 5.2 Assignment

Simple assignment: `x = expr`. Compound assignment operators: `+=`, `-=`, `*=`, `/=`, `%=`, `^=`, `&=`, `|=`, `⊕=`, `<<=`, `>>=`, `÷=`.

The left-hand side must be an lvalue: a `var` binding, a field access (`obj.field`), or a subscript expression (`arr[i]`).

Tuple destructuring assignment:

```
(lo, hi) = minmax(values)
(_, rest) = divmod(100, 7)
```

### 5.3 If Statement

```
if condition
    // then block

if condition
    // then block
else
    // else block

if condition
    // then block
else if otherCondition
    // else-if block
else
    // fallback block
```

**`if let`** — unwraps a nullable expression. The binding is non-nullable within the then-block:

```
if let u = findUser(42)
    print("Welcome, {u.name}!")   // u: User (not User?)
else
    print("Not found")
```

Chained `if let` — all bindings must succeed for the block to execute. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

```
if let u = findUser(42), let city = u.address?.city
    print("User in {city}")
```

**`guard let`** — an early-exit pattern. The `else` block *must* exit the current scope (via `return`, `break`, `continue`, or `throw`). The binding remains in scope *after* the guard:

```
guard let u = user else
    print("User not found")
    return
// u is non-nullable here
print("Welcome, {u.name}!")
```

### 5.4 For and While Loops

**For-in loop:**

```
for x in collection
    print(x)

// With range notation
for i in [0, n[
    print(i)

// Tuple destructuring
for (i, v) in values.enumerate()
    print("{i}: {v}")
```

A `for` may end in `if cond`: the body runs for the elements for which the condition holds.

```
for (name, age) in ages if age ≥ 18
    print(name)
```

**While loop:**

```
var x = 1.0
while x < 1000.0
    x *= 2.0
```

**Sequences.** A `for` runs over an array, a map, a string, an interval, a channel, a `Sequence<T>`, and any object with a method `next() → T?` (or `iter()` that returns one): the loop ends when `next()` gives `nil`.

A function declared `→ Sequence<T>` that contains `yield` is a sequence: its body runs as far as the next `yield` each time an element is asked for, and the sequence ends when the body does. `yield` stands in the function itself, not in a lambda inside it.

```
fn naturals() → Sequence<int>
    var n = 0
    while true
        yield n
        n += 1

let firstEvenSquares = naturals().filter(n → n % 2 == 0).map(n → n * n).take(5).toArray()
```

A sequence has the methods of an array under the same names. `map`, `flatMap`, `filter`, `take`, `drop`, `takeWhile`, `dropWhile`, `zip`, `enumerate` and `chunked` return a sequence and compute nothing until an element is asked for; `next`, `first`, `toArray`, `forEach`, `reduce`, `find`, `any`, `all` and `count` ask. `xs.lazy()` is the array `xs` as a sequence. A sequence is consumed by use.

**Labeled loops:** prefix the loop keyword with `@label`:

```
@outer for i in [0, n[
    @inner for j in [0, m[
        if condition
            break @outer
```

### 5.5 Break and Continue

`break` exits the immediately enclosing loop. `continue` skips to the next iteration of the immediately enclosing loop.

`break @label` / `continue @label` target the loop with the corresponding `@label` annotation, allowing early exit from nested loops.

### 5.6 Defer Statement

`defer stmt` schedules `stmt` to run when the enclosing *scope* exits, however it exits (reaching the end, an early `return`, or `?` passing an error up). `defer` followed by an indented block schedules the block.

Multiple `defer` statements in the same scope execute in LIFO (last-in, first-out) order:

```
fn withLocks()
    lockA()
    defer unlockA()   // fires second
    lockB()
    defer unlockB()   // fires first
    // work…
```

Nothing runs when the collector reclaims an object (§16.1), so `defer` is how a file handle, a lock or a connection is released.

### 5.7 Pattern Matching Statements

`match` used as a statement: the result of each arm is discarded. See §4.9 for arm syntax. Exhaustiveness is still enforced.

```
match direction
    North: moveUp()
    South: moveDown()
    East:  moveRight()
    West:  moveLeft()
```

### 5.8 No Try / Catch

There is no `try`, `catch` or `finally`. The three words are reserved so that
the compiler can say so (`no-try-catch`). A failure is a value (section 12):
`match` handles both outcomes of a call, `?` passes a failure to the caller,
and `defer` holds what must run on the way out of a function. One handler for
several calls is a function that holds the calls and one `match` where it is
called:

```
fn load(path: str) throws str → Config
    let text = readConfig(path)?
    → parseConfig(text)?

match load("app.conf")
    Ok(config): process(config)
    Err(e):     print("cannot start: {e}")
```

### 5.9 Throw Statement

`throw expr` returns `Err(expr)` from the function. It is valid only inside a function declared `throws E` or returning a `Result` (`throw-outside-throws` anywhere else); to stop the program, call `panic("…")`.

```
fn validate(age: int) throws ValidationError
    if age < 0
        throw ValidationError("age cannot be negative: {age}")
```

---

## 6. Functions

### 6.1 Function Declarations

```
fn square(x: float) → float
    → x * x

// Return type inferred from → expression
fn cube(x: float)
    → x^3

// Multi-statement body — return type must be annotated if not inferred
fn abs(x: float) → float
    if x < 0.0
        return -x
    return x
```

`→ expr` and `return expr` are interchangeable. `→` without an expression is equivalent to `return` (returns unit). A function body is an indented block of statements.

### 6.2 Parameters

**Positional parameters** must be supplied in order:

```
fn add(a: int, b: int) → int
    → a + b
```

**Default values** make a parameter optional:

```
fn greet(name: str, greeting: str = "Hello") → str
    → "{greeting}, {name}!"
```

**Named arguments** may be supplied in any order at the call site:

```
connect("db.local", port: 5432, secure: true)
greet(greeting: "Hi", name: "Alice")
```

Rule: positional arguments must precede named arguments. After the first named argument, all subsequent arguments must also be named.

**Nullable with nil default** — the caller may omit the argument entirely:

```
fn log(message: str, level: str? = nil)
    let l = level ?? "INFO"
    print("[{l}] {message}")

log("started")            // level = nil → "INFO"
log("warn", level: "W")
```

**Variadic parameters** — `T...` collects remaining arguments into an array. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

```
fn sum(values: int...) → int
    var total = 0
    for v in values
        total += v
    → total

sum(1, 2, 3, 4)   // values = [1, 2, 3, 4]
```

### 6.3 Computed Properties

A function with no parameter list is a *computed property* — called with `obj.name`, not `obj.name()`:

```
class Circle(radius: float)
    fn area → float
        → π * self.radius^2

    fn diameter → float
        → 2.0 * self.radius
```

**Settable properties** use `get` and `set` blocks, each with its body indented under it:

```
class Temperature(var celsius: float)
    fn fahrenheit → float
        get
            → self.celsius * 9.0 / 5.0 + 32.0
        set(f)
            self.celsius = (f - 32.0) * 5.0 / 9.0
```

Assignment to a settable property (`t.fahrenheit = 32.0`) calls the `set` block.

### 6.4 Subscript Operators

`fn []` (getter) and `fn []=` (setter) enable `obj[key]` / `obj[key] = val` syntax on user-defined types:

```
class Grid<T>(rows: int, cols: int, fill: T)
    var data: [T] = [fill for _ in [0, rows * cols[]

    fn [](row: int, col: int) → T
        → self.data[row * self.cols + col]

    fn []=(row: int, col: int, value: T)
        self.data[row * self.cols + col] = value
```

```
let g = Grid<int>(3, 3, fill: 0)
g[1, 1] = 42
print(g[1, 1])     // 42
```

### 6.5 Trailing Lambda Syntax

When the last argument to a function is a lambda, it may be written outside the parentheses using `{ }`. When the lambda is the only argument, the empty `()` may be omitted:

```
let evens = [1, 2, 3, 4, 5].filter { x → x % 2 == 0 }

items.forEach { item →
    print(item.name)
    total += item.price
}
```

Curly braces `{}` are used exclusively for trailing lambda bodies — they are not general block delimiters.

A brace whose line ends after the `→` of its parameters (or after the brace itself, where there are none) holds statements on the lines below, indented as any block is, and the `}` stands under the line the brace is on. What the lambda gives is its last expression, or what `→ value` leaves it with; a `break` or `continue` in it means a loop of its own, never one around the call (`jump-outside-loop`). The block is measured against the line its brace is on, also where that line is an argument inside the brackets of another call:

```
let lengths = words.map { text →
    let n = text.toInt() ?? → -1
    → digitsOf(n)
}
```

A lambda written among the arguments, inside the brackets, is always one expression; statements on the lines below it there are the error `lambda-block`, which says to write this form. `nv fmt` writes a trailing lambda in braces, and without the empty `()` where it is the only argument.

### 6.6 Contracts

A function body may open with `requires` and `ensures` lines. Each takes a `bool` condition.

```
fn isqrt(n: int) → int
    requires n ≥ 0
    ensures result^2 ≤ n ∧ n < (result + 1)^2
    var r = 0
    while (r + 1)^2 ≤ n
        r = r + 1
    → r
```

- `requires` is checked on entry, before the body runs. It may use the parameters and, in a method, the fields.
- `ensures` is checked on every return, before deferred blocks run. `result` names the value being returned; a function that returns nothing has no `result`. Parameters and fields have the values they hold at that moment.
- In a function declared with `throws`, `ensures` applies to a successful return and `result` is the value inside it. In a function declared to return `Result<T, E>`, `result` is the `Result`.
- A condition that is false panics with the function, the clause as written and its line: `isqrt requires n ≥ 0 (line 2)`. For `ensures` the value of `result` follows.
- `nv build --release` checks the types of the clauses and runs none of them. `nv run` and `nv test` always run them.

`requires` and `ensures` are words only in this position; elsewhere they are ordinary identifiers. A function that yields takes `requires`, which is checked when it is called and not when its first element is asked for, and no `ensures`.

The same holds for the other clauses, all checked while the program runs and left out of a release build:

- `old(e)` in an `ensures` condition, a loop `invariant` or an `assert` is the value `e` had on entry to the function, evaluated after the `requires` checks. An array is copied. `old` of a map or of an instance of a class is an error: take `old` of the values the clause needs.
- `example cond` stands with `requires` and `ensures`. It is a use of the function that must hold: `example half(7) == 3`. As a block, its statements run first and its last line is the condition. Examples are type-checked in every build and run by `nv test`, each as a test named after its function and line.
- A declaration without a body (`@extern`, an interface method) takes its clauses as an indented block. A class that implements an interface method, or overrides a method, takes over its `requires` and `ensures`, and must name its parameters the same.
- `invariant cond` lines open the body of a loop. On a `while` they are checked each time the condition is about to be tested. On a `for` they are checked before each iteration and, unless they mention the loop variable, once after the loop; `seen` is an array of the elements already visited and `rest` of those still to come. A loop left by `break` or `return` is not checked again.
- `decreases e` opens the body of a `while`. `e` is an `int` that is not negative when the body runs and smaller each time round.
- `invariant cond` in the body of a class, struct or record is checked at the end of the constructor and on return from every `pub` method, `pub` property setter and `pub` `[]=`. It is not checked after a getter or `[]`, which an invariant may call.
- `requires cond` in the body of a class, struct or record is the precondition of its constructor. It is checked first, before the object exists, so it may name the constructor's parameters and nothing of the object, and the field initialisers may rely on it. A subclass also checks what its superclasses require.
- A computed property, its setter (`set(v)`) and the subscripts `fn [](…)` and `fn []=(…)` take `requires`, `ensures` and `example` at the top of their bodies as a method does; with an explicit `get` block the getter's clauses open that block. A setter takes no `example`. They may be declared `pure`.
- `assert cond` is a statement.
- A `∀ x ∈ xs: p` claim at the top level of a file is a law: type-checked in every build, run by `nv test`.

`x ∈ xs` and `x ∉ xs` (`in` for `∈`) are `bool` expressions at the precedence of the comparisons. The right side is an array, a map (membership of a key), a string (a substring), any value with a `contains` method, or an interval. `[a, b]` there is the closed interval when `x` is an `int`, `float` or `char`, and a two-element array otherwise. Exactly some values, and nothing between them, are written in braces, as a set is on paper: `status ∈ {204, 304}`, `day ∉ {6, 7}`. Braces stand after `∈`, `∉` and `in` only, also where something is iterated (`for port in {80, 443}`, `∑ p ∈ {2, 3, 5}: p`), with one element or many of one type; they are visited in the order written. `p ⇒ q` (`==>`) is false only when `p` is true and `q` is false, does not evaluate `q` when `p` is false, binds looser than `∨` and associates to the right.

`÷` rounds towards negative infinity and `%` takes the sign of its left operand, so `a == (a ÷ b) * b + a % b` holds only when the operands have the same sign or the division is exact. `/` on two `int`s gives a `float`. `÷` and `%` by an `int` zero panic.

#### Pure functions

`pure fn` declares a function that has no effect outside what it is given. It does not read input or write output, does not read a global that can change or assign one, does not start tasks or use channels, has no `unsafe`, `@c` or `@asm`, and calls only pure things. It may change objects it created or was passed, `self` included: purity here is about the world, not about its arguments. A top-level `let` of a number, a string, a record or an enum is a constant and may be read; so may one that holds an array of those, a table, as long as the program only reads it in place (`T[i]`, `T.length`, `x ∈ T`, `for x in T`). An array that is passed on, held by a `var`, a field or a lambda, or written to can change, and reading it is the error `not-pure`.

```
pure fn total(xs: [int]) → int
    var s = 0
    for x in xs
        s = s + x
    → s
```

- A function written with `fn` is pure only when it is declared so. A lambda, a constructor and a derived method are pure when their bodies are.
- A function value may be called when it is a parameter or a local: what is passed in is pure by definition, and a lambda written in a pure function is checked with it.
- `pure` on an `@extern` declaration is taken on trust. On an interface method it binds every implementation, and a method that overrides a pure one must be pure.
- A violation is a compile error that names the effect and the call that leads to it: `'f' is declared pure, but it calls 'helper', which is not declared pure`.

`pure` is a word only before `fn`. It generates no code.

#### Models

In a class, `model → T` followed by an indented body says what an object is, for its contracts:

```
class IntQueue
    var items: [int] = []
    var head: int = 0

    model → [int]
        → items.drop(head)

    pub fn enqueue(item: int)
        ensures model == old(model) + [item]
        items.push(item)
```

A model may be read in `ensures`, `invariant`, `assert`, `example` and laws, in the class and in code that uses it (`q.model`), and nowhere else: not in `requires`, which is checked in every program, and not in code that runs. It must be pure. `nv prove` reasons about an object through its model and the `ensures model == …` and `ensures result == …` clauses of its methods, without reading the fields.

#### Proofs

`nv prove file.nv` translates the pure functions of a file to Lean 4, where their contracts are proved or reported with the goal that is left. A proved contract means: if the function returns, the contract holds. A panic and a loop that does not end are outside it, and overflow is a panic; in a release build, where `int` wraps, the statement is "if it returns, and no `int` operation overflowed". A `while` loop needs `decreases`. A function is called in a proof through its contract, and a library class through its model. A class of the file that states a model is also proved from its body: each `pure` method must do to the fields what its contract says of the model, with the class's `invariant` lines assumed on entry to a `pub` method and proved when it returns. A method with no clause about the model leaves it alone if its body is plainly read-only: it assigns only to its own locals, only reads the arrays and maps it touches, calls no other method of the class and passes no array or object to a function; otherwise it must say `ensures model == …`. The translation is described in `tests/proofs/README.md` and the reasons in `docs/decisions/ADR-005-proofs-in-lean.md`.

#### Which clauses run

`--contracts own` (the default) runs every clause in the program's own files, and only `requires` in the library and in installed packages: a broken precondition is the caller's mistake, a broken postcondition or invariant the dependency's own. `--contracts all` runs everything and is how a library is tested; `--contracts none` runs nothing. The option is taken by `nv run`, `nv build` and `nv test`. `--release` implies `none`.

#### Integer overflow

`int` is 64 bits, and a `+`, `-`, `*`, `^` or negation whose result does not fit panics with `integer overflow`, as a contract that fails does. `nv build --release` leaves the check out with the contracts, and there the operators wrap; `--checked` keeps it in a release build. `a.wrappingAdd(b)`, `wrappingSub` and `wrappingMul` say that wrapping is meant, and `a.checkedAdd(b)`, `checkedSub` and `checkedMul` give `int?`, nil when the result does not fit; the methods are the same in every build ([ADR-012](decisions/ADR-012-language-choices.md)).

### 6.7 Functions and Concurrency

Functions are not divided into synchronous and asynchronous kinds. A call that waits blocks the task it runs on, and any call can be run concurrently with `spawn`.

See §15 for full concurrency documentation.

---

## 7. Classes and Objects

Inside a class, struct or record a bare name is the type's own method, field or property where it has one of that name, and only then a function of the file or of a file it imports.

### 7.1 Primary Constructors

Fields declared on the class line form the primary constructor. The compiler auto-generates an initialiser that accepts those fields:

```
class Point(x: float, y: float)
    fn distance(other: Point) → float
        let dx = self.x - other.x
        let dy = self.y - other.y
        → (dx^2 + dy^2).sqrt()
```

**Body fields** — declared inside the class body with `let` or `var` and an initialiser expression. Every new instance starts with that value. They are NOT constructor arguments:

```
class HttpClient(baseUrl: str, timeout: int = 30)
    var headers: [str: str] = [:]   // per-instance initialiser
    var retries: int = 3
```

**`init` block** — for construction logic beyond the initialisers, add an `init` block (no `fn` keyword, no return type). Body fields are initialised before it runs:

```
class Account(opening: float)
    var balance: float = 0.0
    init
        self.balance = self.opening
```

### 7.2 Inheritance

Single-class inheritance via `:` on the class declaration:

```
class Animal(name: str)
    fn speak() → str
        → "..."

class Dog(name: str) : Animal
    override fn speak() → str
        → "Woof!"
```

`override fn` is required when replacing a superclass method. `super.method(args)` calls the superclass implementation. A subclass names its superclass without arguments: the parameters of its own constructor that have the names of the superclass's are passed on (`class Square(w: float, h: float) : Rect`).

A class may also implement multiple interfaces: `class C(…) : ParentClass, Interface1, Interface2`.

### 7.3 Reference Semantics

`class` is a reference type. An assignment copies the reference, not the object. Two variables may point to the same instance:

```
let a = Point(1.0, 2.0)
let b = a        // b and a refer to the same Point
```

An object lives as long as something refers to it, and is reclaimed by the collector some time after that (§16.1). Nothing runs when an object is reclaimed: release a file, a lock or a connection with `defer`.

### 7.4 Weak Fields

Memory is collected, cycles and all (§16.1), so no word is needed to break one. `weak let` and `weak var` on a field in the body of a type say something else: the field is a reference to an object this one belongs to, and is no part of its value. It is left out of printing, `==`, comparison, hashing and `toValue()`, so two objects that refer to each other can be shown and compared:

```
class TreeNode(value: int)
    var children: [TreeNode] = []
    weak var parent: TreeNode? = nil   // the way back: print(node) shows the children and not the parent
```

It is an ordinary reference in every other way, and keeps what it refers to alive. A variable or a parameter marked `weak` is the error `weak-field`. There is no `unowned`.

### 7.5 Static Functions

`static fn` declares a function that belongs to the type rather than to an instance. It has no `self` and is called on the type name:

```
class Temperature(pub celsius: float)
    static fn ofFahrenheit(f: float) → Temperature
        → Temperature((f - 32.0) * 5.0 / 9.0)

let boiling = Temperature.ofFahrenheit(212.0)
```

`static` is a word only in this position; elsewhere it is an ordinary identifier. The same holds for `override`, and for `get` and `set` inside a computed property.

---

## 8. Value Types: Structs and Records

### 8.1 Structs

`struct` declares a value type. Assignment copies the entire struct:

```
struct Vec2(x: float, y: float)
    fn length() → float
        → (self.x^2 + self.y^2).sqrt()
    fn +(other: Vec2) → Vec2
        → Vec2(self.x + other.x, self.y + other.y)

var a = Vec2(1.0, 2.0)
var b = a          // b is an independent copy
b.x = 10.0
print(a.x)         // 1.0 — a is unchanged
```

Structs:
- May have methods and implement interfaces.
- Cannot inherit from other structs or classes.
- Are held as their fields in a variable, a parameter and a result, with no allocation; in an array, a field, a map or a captured variable a struct is a box that is never changed in place ([ADR-008](decisions/ADR-008-structs-as-values.md)). Taking one out of those is a copy, while `xs[0].x = 1.0` changes the element.
- Fields are mutable (`var` semantics) unless the binding holding the struct is `let`.

Use structs for small, performance-sensitive data (coordinates, colours, spans) where copy semantics are natural.

### 8.2 Records

`record` is an immutable reference type. It auto-generates `==`, `hash()`, and `str()` based on its fields:

```
record Color(r: int, g: int, b: int)
record Point(x: float, y: float)

let red  = Color(255, 0, 0)
let blue = Color(0, 0, 255)
print(red == blue)    // false
print(red)            // Color(r: 255, g: 0, b: 0)
```

Records are heap-allocated, and their fields cannot be changed after construction.

`.copy(field: newValue)` creates a shallow copy with one field changed — requires `@derive(Copy)` or `@derive(All)` (see §17.1).

**`struct` vs `record` vs `class`:**

| | `struct` | `record` | `class` |
|-|----------|----------|---------|
| Allocation | None in a variable; a box inside a collection | Heap (collected) | Heap (collected) |
| Mutability | Mutable fields | Immutable | Mutable fields |
| `==` / `hash()` | Must implement | Auto-generated | Must implement |
| Inheritance | No | No | Single inheritance |
| Copy semantics | By value | By reference | By reference |

---

## 9. Interfaces and Extensions

### 9.1 Interface Declarations

An interface declares a contract — method signatures, optional default implementations, and associated types:

```
interface Shape
    fn area()      → float
    fn perimeter() → float
    fn describe()  → str        // default implementation
        → "Shape with area {self.area():.2f}"
```

A class, struct, or record conforms to an interface by listing it after `:` and implementing all required methods:

```
class Circle(center: Point, radius: float) : Shape
    fn area() → float
        → π * self.radius^2
    fn perimeter() → float
        → 2.0 * π * self.radius
```

Default implementations are inherited automatically unless overridden.

### 9.2 Extension Functions

`extend TypeName` adds methods to an existing type without subclassing or modifying the original source. Extension methods are statically dispatched and cannot access private fields:

```
extend int
    fn isPrime() → bool
        if self < 2
            → false
        → ∀ i ∈ [2, self ÷ 2]: self % i ≠ 0

    fn factorial() → int
        → ∏ k ∈ [1, self]: k

extend str
    fn words() → [str]
        → self.split(" ")
```

Extensions can add methods to any type, including built-in primitives and types from other modules.

**Constrained extensions** — apply only when the element type satisfies a constraint. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

```
extend [T] where T: Comparable<T>
    fn minmax() → (T, T)
        → (self.min(), self.max())
```

**Retroactive conformance** — `extend T : Interface` declares that an existing type satisfies an interface. This conformance is module-scoped: only code that imports the declaring module can use it. Two modules may not declare conflicting conformances for the same type + interface pair. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)).*

```
extend int : Printable
    fn prettyPrint() → str
        → "int({self})"
```

### 9.3 Associated Types

An interface may declare `type Name` — an abstract type filled in by each conforming type. *Designed, not built ([roadmap](roadmap.md#designed-and-not-built)): the declaration parses, and a signature that names the type does not compile.*

```
interface Container
    type Item
    fn add(item: Item)
    fn get(index: int) → Item?
    fn size() → int

class Bag<T> : Container
    type Item = T
    var items: [T] = []
    fn add(item: T)
        self.items.push(item)
    fn get(index: int) → T?
        → self.items.get(index)
    fn size() → int
        → self.items.length
```

`where` clauses may constrain associated types:

```
fn printAll<C: Container>(c: C) where C.Item: Printable
    for i in [0, c.size()[
        print(c.get(i)!)
```

### 9.4 Interface Delegation

`class C : I by expr` forwards all methods of interface `I` to `expr`. Individual methods may still be overridden in `C`:

```
class LoggingList<T>(inner: MutableList<T>) : MutableList<T> by inner
    override fn add(item: T) → bool
        log("add {item}")
        → inner.add(item)
```

All methods of `MutableList<T>` not overridden in `LoggingList` are forwarded to `inner` automatically. Delegation is statically dispatched. A class may delegate several interfaces, each to its own expression: `class C(a: A, b: B) : A by a, B by b`.

---

## 10. Sealed Classes and Enums

### 10.1 Sealed Classes

A sealed class defines a fixed set of variants. The compiler knows the complete set and enforces exhaustive matching:

```
sealed class Shape
    Circle(radius: float)
    Rect(w: float, h: float)
```

Each variant is implicitly a sub-type of the sealed class. Variants may have fields (as shown) or be fieldless:

```
sealed class Animal
    Dog(name: str)
    Cat(name: str, indoor: bool)
    Bird(species: str)

fn describe(a: Animal) → str
    match a
        Dog(name):          → "{name} wags its tail"
        Cat(name, true):    → "{name} lounges inside"
        Cat(name, false):   → "{name} roams outside"
        Bird(species):      → "A {species} takes flight"
```

**Methods.** Below the variants, the body holds the methods of the sealed class, which every variant has; `match self` tells the variants apart. An `extend` of a sealed class (or of any class that is not generic) may hold `static fn`, called on the type:

```
sealed class Shape
    Circle(radius: float)
    Rect(w: float, h: float)

    fn area() → float
        match self
            Circle(r):  → π * r^2
            Rect(w, h): → w * h

extend Shape
    static fn unit() → Shape
        → Circle(1.0)
```

**Where variants meet** the type is the sealed class: the arms of an `if` or a `match`, the two sides of `??`, the elements of an array and the values of a map. `[Circle(1.0), Rect(2.0, 3.0)]` is a `[Shape]`.

**Recursive sealed types** — variants may reference the sealed class itself, enabling linked lists, trees, and expression trees:

```
sealed class Tree<T>
    Leaf(value: T)
    Node(left: Tree<T>, right: Tree<T>)

fn depth<T>(t: Tree<T>) → int
    match t
        Leaf(_):            → 1
        Node(left, right):  → 1 + max(depth(left), depth(right))
```

### 10.2 Enums

Simple enums declare named constants with no associated data:

```
enum Direction
    North, South, East, West

enum Suit
    Clubs, Diamonds, Hearts, Spades
```

**Raw-value enums** associate each case with a compile-time constant of a primitive type:

```
enum HttpStatus: int
    Ok = 200, NotFound = 404, ServerError = 500
```

Access the raw value via `.rawValue`. Raw values must be unique within the enum.

`match` on an enum is exhaustive:

```
fn describe(d: Direction) → str
    match d
        North: → "heading north"
        South: → "heading south"
        East:  → "heading east"
        West:  → "heading west"
```

For variants that need associated data, use a sealed class (§10.1).

---

## 11. Null Safety

### 11.1 Nullable Types and Safe Navigation

All types are non-nullable by default. Adding `?` permits `nil`:

```
fn findUser(id: int) → User?   // may return nil

let user: User? = findUser(42)
```

**Safe navigation `?.`** — short-circuits to `nil` if any step is `nil`:

```
let city = user?.address?.city    // str? — nil if user or address is nil
```

**Null-coalescing `??`** — provides a default when the left side is `nil`:

```
let name = user?.name ?? "Guest"   // str — never nil
```

The right side may instead leave: `→ value`, `return`, `break`, `continue` or `throw e`. The expression then has the value's type, and what follows runs only with a value. The same holds for a `Result` on the left, whose error is dropped unless it is named: `?? e → expr` gives the error the name `e` for the expression, or for the `return`, `break`, `continue` or `throw` that stands there. On a value that may only be nil there is no error, and the form is the error `no-error-to-name`.

```
let user = find(id) ?? → Err("no user {id}")
let n = field.toInt() ?? continue
let page = render(doc) ?? e → errorPage(e)
let rows = db.query("select …") ?? e → throw Failed("the list: {e}")
```

**A chain.** What follows a `?.` in the same chain is passed by with it: in `a?.b.c()` neither `.b` nor `.c()` is reached when `a` is nil, and the whole is a `T?`. Only a step whose own receiver may be nil needs another `?.`.

In a `match`, a binding arm after a `nil:` arm has the value, not a nullable; and when the arms of a match used as a value are values of type `T` and `nil`, the match is a `T?`.

**Forced unwrap `!`** — takes the value; panics at runtime if it is `nil`. On a value that cannot be nil it is a compile error:

```
let name = user!.name    // panics if user is nil
```

Use `!` only when you have out-of-band knowledge that the value is non-nil.

### 11.2 if let and guard let

See §5.3 for the full syntax. Key semantics:

- `if let x = expr` — `x` is bound as a non-nullable value; valid only within the then-block.
- `guard let x = expr else` followed by an indented block — `x` is bound as a non-nullable value; valid in the scope *after* the guard. The `else` block must unconditionally exit (via `return`, `break`, `continue`, or `throw`).

### 11.3 Flow Analysis and Smart Cast

After an `is` check or a successful `if let`, the compiler narrows the type within the controlled scope:

```
if shape is Circle
    // shape has type Circle here — no cast required
    print(shape.radius)
```

Limitations:
- Smart casts do not cross reassignment. If `shape` is reassigned inside the then-block, the narrowed type is lost.
- Smart casts do not apply inside closures that capture the variable (the closure may outlive the narrowing scope).

---

## 12. Error Handling

### 12.1 Result Types

`Result<T, E>` holds either `Ok(value: T)` or `Err(error: E)`.

`Result<T>` is a shorthand for `Result<T, Error>`.

```
fn parseInt(s: str) → Result<int>
    if ∀ c ∈ s: c.isDigit()
        → Ok(s.toInt())
    → Err("'{s}' is not a valid integer")

fn divide(a: float, b: float) → Result<float>
    if b == 0.0
        → Err("division by zero")
    → Ok(a / b)
```

A `Result` must be used. A call that gives one may not stand as a statement,
since a failure would then go unseen; that is a compile error. Pass it on with
`?`, take it apart with `match`, keep it in a variable, or discard it on
purpose:

```
_ = divide(1.0, 0.0)          // the outcome does not matter
```

`_ = expr` evaluates the expression and drops its value.

`todo()` stands for code that is not written yet. It has whatever type its
place needs, so the program around it is checked, and it panics with
`not implemented` if it is reached; `todo("why")` adds the text. `nv check`
lists each one with the type it must have.

`result ?? default` is the value of an `Ok`, or the default; the error is dropped. The right side may also leave (§11.1): `result ?? → fallback`.

### 12.2 The ? Propagation Operator

`expr?` inside a function returning `Result<_, E>` unwraps `Ok` or immediately returns `Err` to the caller. In a function that returns anything else it is the error `nowhere-to-pass`, except in `main` and in a test, which end with the error's message. `f()?.name` is `?` and then the member.

```
fn compute(a: str, b: str) → Result<float>
    let x = parseInt(a)?     // returns Err if a is not a valid int
    let y = parseInt(b)?
    → divide(x.toFloat(), y.toFloat())
```

### 12.3 throws Sugar

`fn f() throws E → T` (the `throws` clause stands before the return type) is syntactic sugar for `fn f() → Result<T, E>`. Inside such a function `→ value` returns `Ok(value)` and `throw e` returns `Err(e)`:

```
fn readConfig(path: str) throws IOError → str
    → File.read(path)
```

The caller sees a `Result` either way, and cannot tell which form was written.

### 12.4 One Error Model

A failure the caller is expected to handle is a `Result` (or `nil`, where
there is nothing to say about why). A mistake in the program (an index out of
range, a broken contract, `todo()`) is a panic, which ends the program with a
trace and is not caught, except by `panicMessage` and `assertPanics` in
`std.test`. There are no exceptions.


---

## 13. Generics

### 13.1 Generic Functions and Classes

Generic type parameters are declared in angle brackets. Type arguments are inferred at call sites:

```
fn identity<T>(x: T) → T
    → x

fn first<T>(items: [T]) → T?
    → if items.isEmpty() then nil else items[0]

class Stack<T>
    var items: [T] = []
    fn push(item: T)
        self.items.push(item)
    fn pop() → T?
        if self.items.isEmpty()
            → nil
        → self.items.pop()
```

Usage:

```
let s = Stack<int>()
s.push(42)
let top = s.pop()   // T inferred as int
```

### 13.2 Type Constraints

A bound, written after `:`, says that the type parameter is an interface or a class. Inside, a value of the parameter has the members of the bound; a type given for the parameter that is not one is the error `bound-not-met`:

```
interface Named
    fn name() → str

fn longest<T: Named>(a: T, b: T) → T
    → if a.name().length ≥ b.name().length then a else b
```

A type takes its bounds the same way, or in a `where` clause, which may give one parameter several:

```
class Shelf<T> where T: Named, T: Priced
    var items: [T] = []
    fn worth() → int
        → ∑ i ∈ items: i.price()
```

`Any`, `Printable`, `Equatable`, `Hashable`, `Comparable` and `Copyable` as a bound ask for nothing: every value is shown, compared and hashed. A bound says nothing of how a `T` is made, and a type parameter has no static members. A static function named without its brackets is a value, so the function that makes one is passed: `Mapped<Doc>("docs", Doc.fromValue)`. A `where` clause on a function, and one over an associated type, are not built.

### 13.3 Associated Types

See §9.3 for associated types in interfaces, which are not built. The `where` clause may constrain an associated type:

```
fn printAll<C: Container>(c: C) where C.Item: Printable
    for i in [0, c.size()[
        print(c.get(i)!)
```

`for x in coll` needs no interface: it runs over anything with a method `next() → T?`, or `iter()` that returns such an object, and ends when `next()` gives `nil` (§5.4).

---

## 14. Modules and Visibility

### 14.1 Module Declarations and Imports

Each `.nv` file optionally begins with a `module` declaration:

```
module geometry
```

Imports:

```
import std.math
import std.io
import myapp.utils as utils     // alias
```

In a package (a directory with an `nv.pkg`, see [the toolchain](toolchain.md#packages)) a module is named `<package>.<path from the package's src/>`, where the package's name is the one its `nv.pkg` gives, and inside the package its own name may be left out. A `module` line in such a file is optional and must say that name. A file in no package imports the files beside it.

Imported symbols are accessed with the module name prefix unless aliased. A bare `import myapp.utils as utils` makes `utils.symbol` available.

### 14.2 Visibility Levels

| Modifier | Visible to |
|----------|-----------|
| `pub` | All importers of this package |
| `pub(pkg)` | All files of the same package: those under one `nv.pkg`, or of one directory where there is none |
| (none) | The current file only |

```
pub class Vector2D(pub x: float, pub y: float)
    pub fn length() → float
        → (self.x^2 + self.y^2).sqrt()

    pub(pkg) fn validate()      // package-internal
        if self.length() == 0.0
            panic("zero vector")

    fn cacheKey() → str         // file-private
        → "{self.x},{self.y}"
```

Individual constructor fields may carry their own `pub`/`pub(pkg)` annotation.

### 14.3 Files and modules

A module is one file, and in a package its place gives it its name. `import pdf.objects` is `src/objects.nv` of the package `pdf`, or `src/objects/mod.nv`; `import pdf.render.glyphs` is `src/render/glyphs.nv`; and `import pdf` alone is `src/pdf.nv` or `src/mod.nv`. Nothing is merged: a file sees its own declarations, then those of the files it imports, then the library's. A name that two imported files both declare is the error `ambiguous-name` where it is used, and `module.name` says which is meant. What a file neither declares nor imports it does not see.

### 14.4 Conditional Compilation

`@if` / `@else` at declaration scope select which declarations are compiled. Each is followed by an indented group of declarations:

```
@if(platform == "linux")
    fn pathSeparator() → str
        → "/"
@else
    fn pathSeparator() → str
        → "\\"
```

Supported predicates:

| Predicate | Values |
|-----------|--------|
| `platform` | `"linux"`, `"macos"`, `"windows"` |
| `arch` | `"x86_64"`, `"arm64"` |
| `debug` | `true` / `false` |
| `release` | `true` / `false` |
| `feature("name")` | `true` / `false` |

---

## 15. Concurrency

Functions are not divided into synchronous and asynchronous kinds. A call that waits (I/O, a channel operation, a lock) blocks the task that makes it. Each task is an operating-system thread.

### 15.1 Data Parallelism (par)

`par` after the collection of a quantifier, comprehension or `for` loop evaluates the body for different elements on different threads:

```
let total = ∑ x ∈ values par: x^2
let ok    = ∀ item ∈ items par: validate(item)
let pages = [render(p) for p ∈ docs par]

for f ∈ files par
    convert(f)
```

Rules:

- The result is the same as without `par`, provided the body does not depend on iteration order. `∑` and `∏` combine partial results in an unspecified grouping, so floating-point sums may differ in the last digits.
- A parallel comprehension preserves element order.
- `∀` and `∃` may stop early; which elements are evaluated is unspecified.
- The body may read captured variables. Assigning to a captured `var` is a compile error. `break` and `continue @label` out of a `par` loop are compile errors.
- The construct returns when all iterations have finished.

### 15.2 Tasks (spawn)

`spawn callExpr` starts `callExpr` on another thread and returns a `Task<T>` immediately, where `T` is the call's result type. `task.wait()` blocks until the task has finished and returns its result:

```
let ta = spawn fetchData(urlA)
let tb = spawn fetchData(urlB)
let (a, b) = (ta.wait(), tb.wait())
```

The arguments of a spawned call are evaluated in the new task, but any `var` they mention is read at the `spawn`: the task works on the values the variables had then.

A `spawn` used as a statement, or whose task is never waited on, is fire-and-forget. `wait()` may be called any number of times and from any task.

`spawn` also takes a block. Used as a value, the block's result is the task's result:

```
spawn
    let data = loadCache()
    warm(data)

let size = spawn
    let data = loadCache()
    → data.length
```

A spawned block may capture `let` bindings freely. Capturing a `var` requires a capture list that copies it:

```
spawn [copy item]
    processItem(item)
```

### 15.3 Structured Concurrency (parallel)

A `parallel` block ends when every task spawned inside it, directly or in functions it calls, has finished. Bindings declared in the block remain in scope after it:

```
parallel
    let user   = spawn loadUser(id)
    let orders = spawn loadOrders(id)
→ Dashboard(user.wait(), orders.wait())
```

If a task panics, the remaining tasks in the scope are asked to stop (their blocking channel and sleep operations return early), the scope waits for them, and the panic then continues from the end of the block. Errors returned as `Result` values are ordinary results and do not cancel anything.

### 15.4 Channels

Channels provide typed message passing between tasks:

```
let ch = Channel<int>(capacity: 5)   // buffered

spawn producer(ch)
consumer(ch)
```

```
fn producer(ch: Channel<int>)
    for i in [1, 10]
        ch.send(i)
    ch.close()

fn consumer(ch: Channel<int>)
    for value in ch        // iterates until channel is closed
        print("Got: {value}")
```

`ch.send(v)` blocks if the channel is full. `ch.receive()` blocks until a value is available and gives `T?`: `nil` once the channel is closed and empty. Iterating `for x in ch` exits when the channel is closed and drained.

### 15.5 Select Statement

`select` multiplexes across channel operations; the first ready branch runs. If several are ready, one is chosen arbitrarily:

```
fn relay(src: Channel<str>, dst: Channel<str>, quit: Channel<bool>)
    @loop while true
        select
            msg from src:   dst.send(msg)
            _ from quit:    break @loop
            after 5000ms:   print("relay: still waiting…")
```

`after <duration>` provides a timeout branch. `default:` is a non-blocking poll: the `default` arm runs immediately if no other channel is ready.

### 15.6 Shared Data

Objects may be shared between tasks. Immutable data (`let` bindings of value types, `record` instances) needs no synchronisation. Mutable data shared between tasks must be guarded by a `Mutex` from `std.concurrent` or, preferably, passed over a channel instead. The compiler does not detect data races on shared class instances.

---

## 16. Memory Management

### 16.1 Garbage Collection

`class` and `record` instances, strings, arrays, maps and closures, and a `struct` wherever it is held inside one of those, are allocated on a heap that is collected automatically (ADR-004). There is nothing to free.

| Kind | Semantics |
|------|-----------|
| `class` | Reference; mutable fields |
| `record` | Reference; immutable |
| `struct` | Value: copied on assignment and when passed; no allocation in a variable, a parameter or a result |

The collector is conservative, non-moving and stop-the-world:

- **Conservative.** A value that looks like the address of an object keeps the object alive, wherever it is found: in a variable, a field, an array, or a `ptr<T>` that points into the middle of an array.
- **Non-moving.** An object never changes address. A `ptr<T>` taken from an array stays valid for as long as it is held.
- **Stop-the-world.** A collection happens during an allocation and suspends every task while it runs. The pause grows with the amount of live data.

Reclamation is not deterministic, and nothing runs when an object is reclaimed. Cycles are reclaimed.

Memory that the program obtains outside the heap, with `malloc` through `@extern` or inside a `@c` block, is invisible to the collector: it is not freed automatically, and a Nordvest object referenced only from such memory may be reclaimed. Keep a reference in a Nordvest variable for as long as C code uses the object.

Three environment variables control the collector of a running program: `NV_GC=off` never collects, `NV_GC=stress` collects at every allocation, and `NV_GC_STATS=1` prints the number of collections and the time spent in them at exit.

### 16.2 Unsafe Code

`ptr<T>` is an address outside the managed heap. `T` is the machine type stored there: `byte`, `int8`, `int16`, `int32`, `uint32`, `int`, `float32` or `float`. A pointer may be passed around and compared with `nil` anywhere. Everything else needs an `unsafe` block:

```
@extern(fn: "malloc")
fn alloc(n: int) → ptr<byte>

fn fill(dst: ptr<byte>, value: int, n: int)
    unsafe
        for i in [0, n[
            dst[i] = value
```

| Operation | Meaning |
|-----------|---------|
| `p[i]` | Read element `i`, widened to `int` or `float` |
| `p[i] = v` | Write element `i`, narrowed to the element type |
| `p + n`, `p - n` | The pointer `n` elements further on or back |
| `p as! ptr<U>` | The same address seen as another element type |
| `p as! int`, `n as! ptr<T>` | Between a pointer and its address |
| `xs.ptr` | The elements of an `[int]` or `[float]`, as `ptr<int>` or `ptr<float>` |
| `s.ptr` | The bytes of a string, as `ptr<byte>` |
| `p.isNull` | Allowed outside `unsafe` |

Nothing checks bounds or lifetimes inside `unsafe`.

`@extern` declares a function resolved at link time from a C library. A symbol that does not start with `nv_` follows the C calling convention: `str` crosses as a NUL-terminated `char*`, and a nullable reference as a pointer that may be NULL.

```
@extern(fn: "stbi_load", lib: "stb_image")
fn loadImage(path: str, w: ptr<int32>, h: ptr<int32>, ch: ptr<int32>, req: int) → ptr<byte>
```

`@c` and `@cpp`, each followed by an indented block, embed C or C++ source in a function. The text of the block is not Nordvest: it is taken verbatim and compiled by Clang.

```
fn sumSquares(xs: [int]) → int
    var total = 0
    @c
        for (int64_t i = 0; i < xs.length; i++)
            total += xs.ptr[i] * xs.ptr[i];
    → total
```

A block sees the Nordvest variables it names:

| Nordvest type | In the block |
|---|---|
| `int`, `char` | an `int64_t` that can be assigned |
| `float` | a `double` that can be assigned |
| `bool` | a `bool` that can be assigned |
| `ptr<T>` | a `T *` that can be assigned |
| `str` | a `const char *` (UTF-8, NUL-terminated, read-only) |
| `[int]`, `[float]` | a view with `.ptr` and `.length` over the array's own elements |

Naming a variable of any other type in a block is a compile error. An assignment to a `let` is not carried back. The headers `<stdint.h>`, `<stdbool.h>`, `<stddef.h>`, `<string.h>`, `<stdlib.h>`, `<stdio.h>` and `<math.h>` are included, and in a `@cpp` block also `<algorithm>`, `<string>`, `<vector>` and `<iostream>`. An error in the C text is reported by Clang at its line in the Nordvest file.

`@include("header.h")` in front of a declaration compiles that header into the program, looked up from the directory of the source file; `<name.h>` in the string names a system header. `@include("lib.h", define: "LIB_IMPLEMENTATION")` defines a macro first, which is how a single-header library is built. Functions the header declares are called from `@c` blocks, or declared with `@extern` and called from Nordvest. `@extern(fn: "name", lib: "z")` also links the library.

### 16.3 SIMD Vectors

`f64x2`, `f64x4`, `f64x8`, `i64x2`, `i64x4` and `i64x8` are vectors of 2, 4 or 8 floats or ints, held in vector registers. Arithmetic works lane by lane, and a scalar operand is repeated in every lane:

```
fn dot(a: [float], b: [float]) → float
    var acc = f64x4.zero()
    var i = 0
    while i + 4 <= a.length
        acc = acc + f64x4.load(a, i) * f64x4.load(b, i)
        i += 4
    var sum = acc.sum()
    while i < a.length
        sum += a[i] * b[i]
        i += 1
    → sum
```

| Form | Meaning |
|------|---------|
| `f64x4(a, b, c, d)`, `f64x4(x)` | From lanes, or one value in every lane |
| `f64x4.zero()`, `f64x4.splat(x)` | Constant vectors |
| `f64x4.load(xs, i)` | Elements `i` to `i + 3` of an array (bounds-checked) |
| `v.store(xs, i)` | Write the lanes back into an array (bounds-checked) |
| `+ - *`, and `/` on float vectors | Lane-wise arithmetic |
| `v[i]` | One lane |
| `v.sum()`, `v.product()`, `v.min()`, `v.max()` | Reductions |
| `v.toArray()`, `v.lanes()` | A new array of the lanes; the lane count |

A vector is a local value or a parameter. It cannot be stored in an array, a field or a variable captured by a closure; use `store` or `toArray` for that. SIMD needs no `unsafe`.

---

## 17. Annotations and Metaprogramming

The annotations are those of this chapter and of chapter 14. A program cannot declare one, and an annotation the compiler does not know is the error `unknown-annotation`.

### 17.1 @derive

`@derive` auto-generates trait implementations at compile time:

| Trait | Generated behaviour |
|-------|---------------------|
| `Show` | `str()` method that prints all fields |
| `Eq` | `==` / `!=` based on structural field equality |
| `Hash` | `hash()` method based on all fields |
| `Compare` | `compareTo()` based on field order |
| `Copy` | `.copy(field: val)` method for shallow-copy-with-override |
| `All` | All five of the above |
| `Value` | `toValue() → Value` and `static fromValue(v: Value) → Result<T, str>`: the type as a `Value` of `std.value` and back |

```
@derive(All)
struct Point(x: float, y: float)

let p1 = Point(1.0, 2.0)
let p2 = p1.copy(y: 9.0)    // Point(x: 1.0, y: 9.0)

@derive(Show, Eq, Hash)
class Color(pub r: int, pub g: int, pub b: int)
```

`@derive(Value)` is for a class, struct or record that is not generic. `toValue()` gives a map from the name of each field to what it holds, and `fromValue` the object such a map describes, or the reason it describes none. A field is an `int`, `float`, `bool` or `str`, a `Value`, a type that has the two methods itself, an array or a map from `str` of those, or any of them with `?`; another type is the error `derive-value`. The fields are those of the constructor and of the body. Reading wants every field of the constructor that is not nullable; a `var` of the body keeps what its initialiser gave where the map does not name it. A type that writes one of the two methods itself keeps its own. A class is also given `field(name: str) → any?`, which is what the field of that name holds (nil for no such field, and for one that holds nil), and `setField(name: str, to: any) → bool`, which sets a `var` of its body by name from a value of its type (false for another name or another type), and is a `Fielded` of `std.value`: that is how a library reaches what an object holds and gives it what it read for it. A field of the body that is `weak` or `unowned` is a reference to what the object belongs to: it is in neither `toValue` nor `fromValue`, and can be set. `Json`, a row of `std.sql` (`Mapped`) and a template read and write a `Value`, so the one derivation serves each.

```
@derive(Value)
class Doc(var name: str, var pageCount: int)
    var id: int? = nil

Doc("a.pdf", 3).toValue().toJson()          // {"name":"a.pdf","pageCount":3,"id":null}
Doc.fromValue(Map(["name": Str("b.pdf")]))  // Err("'pageCount' is missing")
```

### 17.2 @builder

`@builder` generates `Type.build`, followed by an indented block with a line `field = value` for each field that is set. A field without a default must be set:

```
@builder
class Request(url: str, method: str = "GET")

let req = Request.build
    url    = "https://example.com"
    method = "POST"
```

### 17.3 @newtype

`@newtype struct T(U)` — a zero-cost nominal wrapper around `U`. It has the same memory layout as `U` but is a distinct type. `.value` unwraps to `U`. Auto-derives `Eq`, `Hash`, `Compare`, and `Show` from the inner type:

```
@newtype struct UserId(int)
@newtype struct Seconds(float)

let id: UserId = UserId(42)
let raw: int   = id.value

// UserId and int are not interchangeable:
// fn process(id: UserId) — cannot pass an int directly
```

### 17.4 @lazy

`@lazy let field: T = expr` — the field is computed once on first access, then cached. Subsequent accesses return the cached value:

```
class Parser(source: str)
    @lazy let tokens: [Token] = tokenize(source)
```

`@lazy var field: T = expr` — computed once on first access, but setting the field to `nil` causes it to be recomputed on the next access.

`@lazy` is valid on body fields only, not constructor parameters.

### 17.5 Configuration

There is no annotation for configuration. `Settings` of `std.toml` lays a file, the environment and the command line over defaults written as TOML, which are the schema: `Settings.of(defaults)?`, `s.file("app.toml")?`, `s.env("APP")?`, `s.args(args())?`, then `s.int("server.port")`, `s.text("server.host")`, `s.flag("verbose")`. `@config` and `@env` are the error `unknown-annotation`, which says so.

### 17.6 @extern, @c, @cpp, @asm, gpu

`@extern` — link-time C symbol binding (see §16.2).

`@c` / `@cpp` — inline C or C++ blocks; `@include` — a C header compiled into the program (see §16.2).

`@asm[arch]` — inline native assembly. The block is used when the program is compiled for that architecture. Each instruction is a string. `{name}` is an operand: a local `int`, `float` or `bool`, which the compiler places in a register. `{ret}` is the register holding the function's result; a block that mentions it returns that value, and the code below it does not run. `{name:m}` adds a register modifier (`{x:w}` for the 32-bit view on arm64, `{x:d}` for the scalar float view). On every other architecture the Nordvest code below the blocks runs, so a function with `@asm` always has a portable body:

```
fn addMul(a: int, b: int, c: int) → int
    @asm[arm64]
        "madd {ret}, {a}, {b}, {c}"
    @asm[x86_64]
        "mov  {a}, {ret}"
        "imul {b}, {ret}"
        "add  {c}, {ret}"
        clobbers: ["cc"]
    → a * b + c
```

x86_64 instructions are written in AT&T syntax. A register that an instruction names directly, and the flags when they change, are listed in `clobbers`. An instruction that is not a string is a parse error.

`@asm[arch, feature]` — records a CPU feature the block needs (e.g. `avx2`, `neon`).

`@bytes[arch]` — embed raw machine code bytes:

```
fn nopSled()
    @bytes[x86_64]
        0x90, 0x90, 0x90
```

`gpu` is not an annotation but a word after a collection, where `par` may stand: `[e for i ∈ [a, b[ gpu]`, `[e for y ∈ … for x ∈ … gpu]` and `∑ ∏ ∀ ∃ i ∈ [a, b[ gpu: e`. The expression becomes a kernel that runs for every index at once, on the graphics processor where the system has a back end (Metal on macOS) and on all cores elsewhere, with the same result ([ADR-007](decisions/ADR-007-gpu-expressions.md)).

- Inside the expression `float` has 32 bits; `int` has 64 and wraps in every build, since a kernel cannot panic.
- A comprehension gives a `Buffer<f32>`, `Buffer<i32>` or `Buffer<f32x4>` for elements of type `float`, `int` and `f64x4`. A `Buffer` is memory the device shares: `Buffer<T>(n)`, `Buffer.from(array)`, `b[i]`, `b[i] = v`, `b.length`, `b.toArray()`.
- A kernel may contain numbers, bools, vectors, structs whose fields are numbers or bools, `if`, loops, quantifiers over intervals, calls of functions that hold to the same rules, and reads of Buffers, enclosing variables and numeric globals. Anything else is the error `gpu`.
- What would panic sets a flag, and the panic is raised when the kernel has finished.

```
let picture = [escape(3.0 * x / w - 2.2, 2.4 * y / h - 1.2) for y ∈ [0, h[ for x ∈ [0, w[ gpu]
let inside  = ∑ i ∈ [0, w * h[ gpu: if picture[i] == LIMIT then 1 else 0
```

There is no `@CLayout` and no `@extern(cxx: …)` (errors `no-c-layout` and `no-cxx-extern`): a struct of the program is never the bytes of a C struct, so its fields go to an `@c` block as separate variables, and C++ is called from a `@cpp` block.

### 17.7 Conditional Compilation Annotations

`@if(predicate)` / `@else` select declarations at compile time (see §14.4). Predicates are evaluated by the compiler before code generation; only the selected branch is compiled into the binary.
