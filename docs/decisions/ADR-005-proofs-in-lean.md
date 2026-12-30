# ADR-005 — Contracts are proved in Lean, and libraries are reasoned about through models

**Status**: Accepted; implemented in part (see "Not built")
**Date**: 2026-12-18
**Replaces**: the SMT-backed `nv verify` that was first sketched

## Context

Nordvest has `requires`, `ensures` and `∀` claims ([ADR-012](ADR-012-language-choices.md)), checked while a
program runs and by property tests. The question was whether the same lines could also
be proved, simply, without a second specification language and without making programs
run worse.

What others do:

| Project | What it shows |
|---|---|
| Lean 4.37 | `requires`, `ensures`, `throws` on a `def`; `invariant`, `decreasing`, `assert` in `do` blocks. A specification theorem is generated and proved when the definition is compiled. Marked experimental. |
| Aeneas (Rust → Lean) | Safe Rust becomes pure functions in a `Result` monad, with fallible arithmetic. It works because ownership rules out aliasing. |
| Velvet, on Loom | A Dafny-style verifier inside Lean. The first draft leaned on it; Lean's own clauses made it unnecessary. |
| Verus `vstd`, Creusot | Library types have a `View`: `Vec<T>` is viewed as the mathematical `Seq<T>` and methods are specified over the view. |
| Lean's `Array` | Logically a structure holding a `List`; compiled code uses a real array. |
| Cedar (AWS) | The Lean model is the reference and Rust is production; random inputs go to both. That found 21 bugs; proofs found 4. |
| Rust | Overflow is a program error: debug builds panic, release wraps, intended wrapping is explicit. |
| SPARK, Swift, Hylo | A verifiable subset comes from restricting observable aliasing, not from forbidding mutation. |

Cautions from 2026 reports: a Rust-to-Lean experience report found semantic gaps
between extracted Lean and the source, and drift between toolchains. Verina measured
one-shot AI proof success at 3.6%: proofs are the bottleneck, not specifications.

The constraint on the whole decision: **no Nordvest program may run worse for it.**

## Decision

1. **Lean 4 is the prover, through its own contract clauses.** `nv prove file.nv` writes
   each `pure` function as a Lean definition carrying its contract, and Lean proves the
   contract when it compiles the definition. The Lean stays close to the source: the
   same words, the same loops. Nordvest gets no tactic syntax; what automation cannot
   finish is finished in a hints file (`<file>.hints.lean`, `hint f => tactics`) that the
   user owns. The Lean toolchain is pinned (`lean-toolchain`), because the clauses are
   experimental.

2. **The translation reads the typed syntax tree, not NIR**, which has already turned
   matches into jumps and fields into offsets. The elaborator supplies the type of each
   expression. The rules are listed in `tests/proofs/README.md`.

3. **What a proof means (tier 1).** `int` is Lean's `Int`, with no overflow and no
   bounds obligations. The theorem is: *if the function returns and no `int` operation
   overflowed, its contract holds.* The argument: wherever the mathematics and the
   machine could otherwise disagree, the program panics instead (an index out of
   bounds, `x!` on nil, a failed `as!`, division by zero), so a run that returns
   without overflow took the same path and computed the same values as the Lean
   definition. Since overflow became a panic in every build but a release one
   (decision 7), the theorem of a checked build is "if it returns, the contract
   holds". `while` loops need `decreases`; a `for` loop needs
   none.

4. **`pure` is weak purity, declared.** No input or output, no global that can change,
   no tasks, no `unsafe`, `@c` or `@asm`, calls only to pure things. A pure function may
   change what it created or was passed. Only pure functions are translated. No effect
   appears in a type.

5. **A library is reasoned about through a model, not its body.** A class states
   `model → T`: what an object is (a queue is a list). Methods are specified by
   `ensures model == …` and `ensures result == …`, and those equations are the
   definitions Lean sees; a function is likewise the right-hand side of its
   `ensures result == …`. Reasons: the core collection operations are C and have no
   body; where there is a body (an array, a head index, a compaction rule) it is the
   wrong thing to reason about; and `List.map` comes with hundreds of proved lemmas
   where a freshly emitted recursion has none. A model must capture everything a
   caller can observe: `Set` shows insertion order, so its model is a list without
   duplicates, not a mathematical set.

6. **In a dependency a program checks `requires` only** (`--contracts own`, the
   default). A broken precondition is the caller's mistake; a broken postcondition or
   invariant is the dependency's own, and is checked when the dependency is tested
   (`--contracts all`). This is Eiffel's rule, and it is what lets a library state a
   model at no cost to the programs that use it.

7. **Overflow panics, and a release build wraps.** This is Rust's default, declined
   here at first because it changes how programs run and adopted on 2026-12-30
   ([ADR-012](ADR-012-language-choices.md)): `--checked` became the default outside
   release builds, and keeps the check in one. `wrappingAdd` and `checkedAdd` and
   their kin say what is meant in every build.

8. **`÷` and `%` follow the runtime**: `÷` rounds down (`Int.fdiv`) and `%` is what
   that division leaves (`Int.fmod`), so `a = (a ÷ b) * b + a % b`. Until 2026-12-30
   `%` truncated (`Int.tmod`) and the two disagreed for operands of different sign.

No existing syntax changed. `←`, `:=` and `fun x =>` in Lean solve problems Nordvest
does not have, and the emitter bridges them. Added for specifications: `⇒`, `∈` as an
expression, `assert`, `old`, `seen` and `rest`, loop and class `invariant`,
`decreases`, `pure`, `model`.

## Consequences

- A program that uses none of this compiles to the same code. `pure` and `model`
  generate nothing; `nv run` gains one tree walk for the purity check; Lean is needed
  only by those who run `nv prove`.
- **Every construct in the provable fragment has a second meaning that must agree with
  the compiled one.** The guard is `tests/proofs/` and the run-time checks. This is a
  permanent cost and the reason to keep the fragment small.
- **A wrong model is a silent hole**: proofs about a fiction still check. A library
  contract is *trusted* unless it has been run with `--contracts all` over generated
  inputs (*tested*) or its body has been proved against it (*proved*: `nv prove` on the
  file that declares the class, see below). `nv prove --assumptions` lists every contract
  a proof relied on and that the same run did not prove.
- `float` stays outside: a model over real numbers would prove what the program does
  not satisfy.

## Built since: a class body against its model (2026-12-19)

`nv prove` on the file that declares a class with a `model` proves each pure method
from its body. For `Queue` it writes:

- `structure Queue.Impl` with the fields, `Queue.Impl.model` and, when the class has
  `invariant` lines, `Queue.Impl.inv`. Nothing else in the Lean text refers to them:
  where the class is used, an object is still its model.
- One definition per method, in `Id`, carrying a contract as any function does. A field
  the method changes is a variable that starts as `self` has it, and the method returns
  the object as it is at the end, beside its value. In the `ensures` clauses `model` is
  the model of the object returned and `old(model)` that of `self`; a field name is the
  field afterwards and `old(field)` the field on entry.
- For a `pub` method the invariant is a `requires` and, when the method changes a field,
  an `ensures`. A theorem says that a new object meets it.

A proof is the same statement as for a function: if the method returns and no `int`
overflowed, it did to the fields what its contract says of the model. The hand-written
refinement theorems of `tests/proofs/cases/lib_queue_model.lean` took about 30 lines;
the emitted contracts are closed by Lean's automation and a handful of lemmas about
`drop`, `take` and the last element in the prelude, and are false without the invariant
`0 ≤ head ∧ head ≤ len(items)` (`tests/proofs/unproved/class_queue_no_invariant.nv`).
A map field is a list of entries with `mapSet` and `mapRemove` of the prelude, which is
as far as maps go.

Decided with it: **a method that says nothing about its model leaves it alone when its
body is plainly read-only**, and otherwise must say `ensures model == …`. Read-only is
found from the body by `nv prove` (`leavesAlone` in `LeanEmitter.kt`), with the types
the elaborator recorded: the method is `pure`; it assigns only to locals of its own; on
an array or map it calls only what reads (`len`, `has`, `first`, `map`, …), on a string
or number anything, on any other object nothing; it calls no other method of its class;
and it hands no array or object to a function. What the check cannot see through counts
as a change, so `let xs = items` followed by `xs.clear()` is one. `--assumptions` says
of such a method that "the model is left alone (found from its body, which only reads)".

The alternatives:

| Rule | Why not |
|---|---|
| The clause is always required | Sound and explicit, but every reader (`size`, `isEmpty`, `contains`) repeats a line that says nothing, and it is the line most easily forgotten. The first sketches of `Queue` and `Set` left it out. |
| Silence is a promise that the model is kept (Dafny's default `modifies`) | Sound only where every body is proved against it. Here a contract in a dependency is trusted unless someone ran `nv prove` on it, and a method that is not `pure` is never proved: a promise nobody wrote would be the thing taken on trust. Checking it at run time would also make existing programs panic. |
| Found from the body (chosen) | Sound without trust and costs a program nothing. It is what SPARK does for a subprogram that states no `Global`, and it is the kind of fact this record already plans for aliasing ("one fact per function"). The cost: a client's proof depends on a library body staying read-only. A reader that starts to cache must add the clause, or its clients are skipped with a message that names it. |

A method without a body (an interface method, an `@extern`) has nothing to read and must
say.

Not covered, and reported as skipped: a method that calls another method of its class,
one that `throws` or calls itself, a class that inherits fields, a method that is not
`pure`. An invariant over the model that clients may rely on (for `Set`: no value twice)
is still not handed to them.

## Not built

These are designed here and not implemented. The [roadmap](../roadmap.md#proofs) lists them as work.

- **Models on interfaces.** `interface Collection<T>` with `model → [T]` becomes a type
  class with `model : C → List α`; generic code is proved once against the list
  (`iface_collection.lean`).
- **`@lean("… {arg} …", import: "…")`**, naming an existing Lean definition, for a
  package that ships its own Lean. A package would carry a `lean/` directory, and
  `nv prove` would build one Lean library per package. A project would set the weakest
  level it accepts (trusted, tested, proved) in `nv.pkg`.
- **Aliasing: freeze on share.** A model treats a mutable object as a value, which is
  sound only while one name refers to it. Today `nv prove` takes the narrowest case: a
  local the function created that never gets a second name. The intended rule: an
  object is *unique* when created and may be changed through its name; it is *frozen*
  once a second reference exists (another name, a field, an array, a closure, a
  function that may return its argument) and then changed through none; a call that
  changes an argument needs it unique; a private field is *owned* when everything
  assigned to it is unique and it is never handed out. A violation means "not
  provable", naming the line, and is never a compile error. It is a flow analysis
  within one function plus one fact per function (does it return a fresh object).
  Untested: measure it over `stdlib/std` and the examples before relying on it.
- **Tier 2: "never panics".** Arithmetic and indexing become fallible in the emitted
  Lean, as in Aeneas, and absence of overflow and of every panic is proved. This is
  where the hard arithmetic is (`isqrt` overflows near 2^63 unless `n` is bounded).
- **Loops.** A `return` inside a `while`, or inside nested loops; `break` in a `for`
  (Lean wants the invariant after a `break` to hold as if every element had been
  visited, which one over `seen` does not).
- **Equality and hashing**: a hand-written `==` on a type used in a specification is an
  obligation (lawfulness) that nothing states yet.

## Sources

- [Verifying Imperative Programs Using vcgen (Lean 4.37 tutorial)](https://lean-lang.org/doc/tutorials/4.37.0-rc2/vcgen/)
- [The mvcgen tactic, Lean reference](https://lean-lang.org/doc/reference/latest/The--mvcgen--tactic/Overview/)
- [The grind tactic, Lean reference](https://lean-lang.org/doc/reference/latest/The--grind--tactic/)
- [Arrays, Lean reference](https://lean-lang.org/doc/reference/latest/Basic-Types/Arrays)
- [implemented_by attribute, Lean API](https://lean-lang.org/doc/api/Lean/Compiler/ImplementedByAttr.html)
- [Aeneas repository](https://github.com/AeneasVerif/aeneas)
- [Aeneas use case, lean-lang.org](https://lean-lang.org/use-cases/aeneas)
- [A Rust-to-Lean Verification Pipeline with AI Provers (arXiv 2605.30106)](https://arxiv.org/abs/2605.30106)
- [Scaling Verification of Cryptographic Software with Aeneas, Rust, and Lean (arXiv 2609.15648)](https://arxiv.org/pdf/2609.15648)
- [hax Lean quick start](https://hax.cryspen.com/manual/lean/quick_start/)
- [Velvet repository](https://github.com/verse-lab/velvet)
- [Loom on Reservoir](https://reservoir.lean-lang.org/@verse-lab/Loom)
- [Certified Program Synthesis with a Multi-Modal Verifier (arXiv 2604.16584)](https://arxiv.org/pdf/2604.16584)
- [Strata repository](https://github.com/strata-org/Strata)
- [Plausible on Reservoir](https://reservoir.lean-lang.org/@leanprover-community/plausible)
- [Verina: Benchmarking Verifiable Code Generation (arXiv 2505.23135)](https://arxiv.org/abs/2505.23135v2)
- [Rust RFC 560: integer overflow](https://rust-lang.github.io/rfcs/0560-integer-overflow.html)
- [The Rust Reference: overflow](https://doc.rust-lang.org/reference/expressions/operator-expr.html#overflow)
- [Verus: assume_specification](https://verus-lang.github.io/verus/guide/reference-assume-specification.html)
- [Verus vstd: the View trait](https://verus-lang.github.io/verus/verusdoc/vstd/view/trait.View.html)
- [Verus vstd: specifications for Vec](https://docs.rs/crate/vstd/latest/source/std_specs/vec.rs)
- [Creusot: the View trait](https://docs.rs/creusot-std/latest/creusot_std/model/trait.View.html)
- [Creusot: specifications for Vec](https://docs.rs/creusot-std/0.10.0/src/creusot_std/std/vec.rs.html)
- [How We Built Cedar: A Verification-Guided Approach (arXiv 2407.01688)](https://arxiv.org/pdf/2407.01688)
- [Lean Into Verified Software Development, AWS Open Source Blog](https://aws.amazon.com/blogs/opensource/lean-into-verified-software-development)

The Rust overflow rules and the SPARK, Swift and Hylo precedents are stated from memory
and were not looked up for this record.
