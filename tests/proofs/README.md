# tests/proofs

Programs for `nv prove`, and for eleven of them the Lean they were first
written out as by hand, before the emitter existed. See `docs/decisions/ADR-005-proofs-in-lean.md`
for the design.

```
lean-toolchain, lakefile.toml   Lean 4.37.1, no dependencies (no Mathlib)
cases/<name>.nv                 a Nordvest program
cases/<name>.lean               the Lean it was written out as by hand (eleven cases)
cases/<name>.hints.lean         proof hints for <name>.nv, read by `nv prove`
unproved/<name>.{nv,lean}       a contract that is false (`class_queue_no_invariant` has no `.lean`)
unproved/<name>.expected        lines the failure must contain
rejected/<name>.nv              a program `nv prove` must refuse
rejected/<name>.expected        the refusal
run.sh                          builds the hand-written Lean, checks unproved/; skips without Lean
```

The prelude, `Nordvest.lean`, is not here: it ships with the compiler
(`compiler/src/main/resources/nv/lean/`) and `lakefile.toml` points at it, so
the hand-written cases and `nv prove` build against the same file.

Two things check this directory:

- `LeanProofTest` (in `./gradlew build`) runs `nv prove` on every program in
  `cases/` that compiles and requires each contract and law to be proved, with
  no `sorry` underneath; and on `unproved/`, requiring the failure. It skips
  those tests when Lean is not installed.
- `./run.sh` builds the hand-written `.lean` files. They are kept as the
  record of what the emitter was aimed at; what `nv prove --emit` prints is
  close to them and differs in places (`xs[i]? = some v` in specifications,
  `idiv` and `imod` for `÷` and `%`, a `throws` clause of `True`).

Lean comes from `elan` (`brew install elan-init`), which reads
`lean-toolchain`.

One program does not compile yet and waits for models on interfaces:
`iface_collection`. `rejected/` has no Lean and nothing checks it yet; it
records what the aliasing rule must do. `LeanProofTest` also runs `nv prove`
on `stdlib/std/collections.nv` and requires every method of `Stack`, `Queue`
and `Set` to be proved from its body, and on `stdlib/std/encoding.nv` for
`isBytes`. `Bytes` of `stdlib/std/bytes.nv` keeps its bytes in the runtime, a
byte to a byte, so its body is the runtime's: its contract (the model and each
`ensures`) is what a client reasons with, taken on trust, and nothing of it is
proved or left unproved.

## Cases

| Case | Shows | Proof |
|---|---|---|
| `arith_isqrt` | `while`, `invariant`, `decreases` | automatic, termination included |
| `arr_sum_for` | `for` over an array, `∑` in the postcondition | automatic |
| `arr_index_of` | index loop, bounds, `int` against `Nat` | automatic; relies on three prelude lemmas registered with `grind` |
| `arr_find_return` | early `return` inside a `for` loop | automatic |
| `opt_result_throws` | `throws`, `÷` | automatic |
| `data_sealed_match` | sealed class, recursion, `match` | one line: induction on the function, then `grind` |
| `lib_fold_map` | `@lean` mappings to `List.map` and `List.foldl` | a short manual induction for `result ≥ 0` |
| `lib_queue_model` | a class body proved against its `model`, with a class invariant; the class used through the model | automatic from `nv prove`; by hand, about 30 lines for three methods |
| `lib_set_order` | a class over a map, proved against a model that keeps insertion order | automatic from `nv prove`; the `.lean` states an invariant of the model by hand |
| `law_reverse` | top-level claims as theorems | `simp` |
| `iface_collection` | an interface model as a type class; one generic proof | `simp` |
| `unproved/arith_broken_abs` | a false contract | fails with the goal `¬100 < x ⊢ 0 ≤ x` |
| `unproved/class_queue_no_invariant` | a class body that needs an invariant it does not state | fails with the goal `⊢ some x = self.model.head?` |
| `loop_range_sum` | a `for` over an interval; `seen` | automatic (no `.lean`: emitted only) |
| `call_contracts` | one contract proved from another's, not from its body | automatic |
| `data_record_methods` | a record with pure methods, an enum | automatic |
| `arr_build_push` | an array built with `push`; a nullable result; a `bool` result against a `∀` | automatic |
| `lib_model_client` | `Queue`, `Stack` and `Set` of the library through their `model` and contracts | automatic |
| `extern_contract` | a function declared without a body, known by its `ensures result == …` | automatic |

## What the emitter must do, learned here

Lean 4.37 has `requires` / `ensures` / `throws` on a `def`, and `invariant` /
`decreasing` / `assert` inside `do` blocks. A definition that carries them
gets a theorem `f.spec`, proved by Lean's verification-condition generator
when the definition is compiled. Both are marked experimental and are switched
on in `lakefile.toml`. Emitted Lean can therefore stay close to the source.

1. A function with a contract becomes `def f … : Id T`, or `Except E T` for
   `throws`. The clauses need a monad.
2. The `ensures` binder is typed: `ensures (result : Int) => …`. Untyped, Lean
   may infer `Nat` from a comparison with a length.
3. A `while` invariant takes the loop's exit flag. The emitter adds
   `exit → ¬condition`, which Lean does not assume by itself:
   `invariant exit => (I) ∧ (exit → ¬c)`. This is sound for a loop without
   `break`.
4. `decreases e` becomes `decreasing (e).toNat`.
5. A `for` invariant takes the elements visited and the elements remaining:
   `invariant pref _ => …`.
6. `xs[i]` becomes `xs[i]!`, with no bounds obligation: an index out of
   bounds panics at run time, and the theorem is about runs that return
   (ADR-005, decision 3).
7. `÷` is `idiv` (`Int.fdiv`) and `%` is `imod` (`Int.tmod`), as the runtime
   rounds; by a positive literal `÷` is Lean's `/`. (The hand-written
   `opt_result_throws.lean` still has `Int.tdiv`.)
8. A recursive function without loops is a plain `def` and a separate theorem.
9. An early `return` in a loop becomes a `ret` variable and a `break`; the
   invariant gains "a value returned early meets the postcondition" and
   `rest = []` (see `arr_find_return.lean`).
10. Every contract ends in `where finally | spec => nv_hint f`, the hook that
    `hint f => tactics` in a hints file attaches to.
11. A local object of a class with a `model` is its model, and a method call
    on it is what the method's `ensures model == …` and `ensures result == …`
    clauses say. A method without a clause about the model leaves it alone
    when its body is plainly read-only (ADR-005 gives the rule).
12. A plain definition that is not recursive is marked `@[simp, grind =]`:
    it has no contract, so its body is what the automation must see.
13. A `bool` is a `Prop` wherever a condition is wanted and `decide (…)`
    where a value is; `b == (p)` between the two is `b = true ↔ p`.
14. The prelude tells the automation what a loop is visiting:
    `mem_of_visit` (it is one of the things ranged over) and `range_visit`
    (over an interval from `a` it is `a` plus the number visited).

15. A class of the file that states a `model` is also written from its body:
    `structure C.Impl` with the fields, `C.Impl.model`, `C.Impl.inv` from its
    `invariant` lines, and `C.Impl.new` with a theorem that a new object
    meets the invariant. Nothing else refers to these.
16. A pure method is `def C.Impl.m (self : C.Impl) … : Id R` when it changes
    no field, `Id C.Impl` when it changes one and returns nothing, and
    `Id (R × C.Impl)` otherwise. A changed field is `let mut f := self.f`,
    and each `return` gives the object as the variables have it:
    `return (x, ⟨items, head⟩)`.
17. In a method's `ensures`, `model` is `result.2.model` and `old(model)` is
    `self.model`; a field is `result.2.f` and `old(f)` is `self.f`. For a
    `pub` method `self.inv` is a `requires`, and `result.2.inv` an `ensures`
    when a field changes. The hint of a method is `hint C.m => tactics`.
18. A map is the list of its entries: `m[k] = v` is `mapSet m k v`,
    `m.remove(k)` is `mapRemove m k`, `m.has(k)` is `k ∈ m.map Prod.fst`.
    `xs.pop()` takes `xs.getLast!` and leaves `xs.dropLast`.
19. `let b = a` or `var b = a` for an array or map is refused when either
    name can be changed: the two would not change together in Lean.
20. A `for` loop without an `invariant` gets `True`, so that what Lean reports
    is the goal the missing invariant would have closed.

21. `old(e)` in a loop invariant is `e` as the function was entered: in a
    method a field is `self.f`, as in rule 17; in a function its argument.
22. A name that is a word of Lean (`prefix`, `from`, `end`, `notation`, …)
    is written `«name»` (`reserved` in `LeanEmitter.kt`).
23. `xs[i] = v` on a field is `List.set`; the prelude's
    `set_toNat_eq_take_drop` says it is `take i ++ [v] ++ drop (i + 1)`,
    which is how a contract states it.
24. A computed property, a setter and the subscripts `[]` and `[]=` are
    methods: `C.Impl.name`, `C.Impl.set_name`, `C.Impl.get_index` and
    `C.Impl.set_index` (the names a hint uses), proved from their bodies.
    On an object that is its model, `o.name` and `o[i]` are the right-hand
    side of `ensures result == …`, and `o.name = v` and `o[i] = v` make the
    model the right-hand side of `ensures model == …`.
25. `requires p` in a class body is a hypothesis of `C.Impl.new.spec`: a new
    object meets the invariant given what the constructor requires. A
    constructor parameter left to its default is the default's value.
26. A function declared without a body (`@extern`, and so the interface of a
    compiled package) is the right-hand side of its `ensures result == …`,
    as a library function is, and is listed as trusted. Without that clause
    it has no model.

## Open questions

`docs/roadmap.md` and ADR-005 ("Not built") hold what is left. No case covers overflow,
`break` or the aliasing rule yet.
