# Influences

Nordvest takes the construct it judges best for each job, once. Most of its parts will look familiar from somewhere. This page says where each came from, and where Nordvest goes its own way.

```mermaid
flowchart LR
    py["Python"] -->|"indentation, comprehensions"| nv(("Nordvest"))
    kt["Kotlin"] -->|"null safety, primary constructors,<br/>sealed classes, delegation"| nv
    sw["Swift"] -->|"struct and class, guard let,<br/>if let, defer"| nv
    go["Go"] -->|"channels, select,<br/>one tool for everything"| nv
    ml["Haskell and ML"] -->|"exhaustive matching, Result,<br/>type inference"| nv
    math["Mathematics"] -->|"∀ ∃ ∑ ∏ ∈, intervals,<br/>^ for powers"| nv
    spec["Eiffel, Lean, Verus"] -->|"contracts, proofs, models"| nv
```

## From other languages

| From | What Nordvest takes |
|---|---|
| **Python** | Indentation as block structure, comprehensions (`[x^2 for x ∈ xs if x > 0]`), string interpolation, and the wish that code read easily. |
| **Kotlin** | Nullable types `T?` with `?.` and `??`, primary constructors on the declaration line, sealed classes, smart casts after `is`, extension methods, and delegation with `by`. |
| **Swift** | The split between `struct` (a value, copied on assignment) and `class` (a reference); `guard let` and `if let`; `defer`; named arguments. |
| **Go** | Channels and `select`; one tool that builds, tests and formats; one canonical format; tuples for several results. |
| **Haskell and ML** | Exhaustive pattern matching over closed sets of cases, `Result` in place of exceptions, type inference, and the pipeline operator `▷` (`|>`) from the ML family. |
| **Mathematics** | Quantifiers and big operators as syntax, interval notation for ranges, `^` for exponentiation, `π` and `∞`, `∧ ∨ ¬ ⇒`. |

## For contracts and proofs

These are named in [ADR-005](decisions/ADR-005-proofs-in-lean.md), which compares the approaches at more length.

| From | What Nordvest takes |
|---|---|
| **Eiffel** | Contracts as part of a routine, and the rule that a program checks only the preconditions of its dependencies. |
| **Lean 4** | The prover itself, through its own `requires` and `ensures` clauses on definitions. Nordvest adds no tactic language. |
| **Verus and Creusot** | Library types have a view: a vector is reasoned about as a mathematical sequence. In Nordvest that is `model → T`. |
| **SPARK, Swift, Hylo** | A verifiable subset comes from restricting observable aliasing, not from forbidding mutation. |
| **Cedar** | Random inputs find bugs that proofs do not, so testing a model against the code stays worthwhile. |
| **Rust** | Intended wrapping is explicit (`wrappingAdd`, `checkedAdd`). Rust's default of panicking on overflow in debug builds was considered and declined, because it changes how existing programs run. |

## Where Nordvest goes its own way

**Symbols, with an ASCII spelling for each.** Most languages with mathematical ambitions keep to ASCII or leave notation to libraries. Nordvest puts `∀ x ∈ xs: p` in the grammar, accepts `forall x in xs: p` as well, and has the formatter turn the second into the first.

**Intervals, not ranges.** `[a, b]` is closed and `[a, b[` is half-open, as in a mathematics text, where most languages have `a..b` and a convention to remember.

**`^` is exponentiation.** Exclusive or is `⊕` or `xor`. `//` always starts a comment, and integer division is `÷`.

**No coloured functions.** There is no `async` or `await`. A waiting call blocks its task, and `spawn` runs a call alongside. `par` is a word after the collection of a loop or a quantifier, not a separate API.

**No exceptions.** There is no `try`, `catch` or `finally`. A `Result` that is dropped is a compile error.

**One set of lines for checking, testing and proving.** A contract is written once and used at all three levels.

**A garbage collector, with the door open below.** Memory is collected, where the low-level features (`unsafe`, `ptr<T>`, inline C, SIMD) might suggest manual management. The collector does not move objects, so those features can hold on to them.

**Built for coding agents too.** Diagnostics carry codes, expected and found types, and fixes safe to apply; and `nv guide`, `nv api`, `nv example` and `nv explain` let a writer ask before guessing. [ADR-006](decisions/ADR-006-coding-agents.md) sets this out.

## The principles behind the choices

From [`PLAN.txt`](PLAN.txt), section 2:

1. **Small core.** Take the best construct for each job, once. Two features that solve the same problem are one too many.
2. **Working means running.** A feature is done when a program using it prints the right output.
3. **Never miscompile silently.** What the back end cannot compile is a compile error that names the construct.
4. **Library before language.** If a feature can be a library given a small general mechanism, build the mechanism.
5. **Platform code lives in one place.**
