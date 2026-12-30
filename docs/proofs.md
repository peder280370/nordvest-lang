# Contracts and proofs

A Nordvest function can say what it needs from its caller and what it promises back. Those lines are written once, in the notation of the rest of the language, and are used at three levels of assurance: checked while the program runs, tested on generated values, and proved for every input by Lean 4.

```mermaid
flowchart LR
    contract["requires · ensures · invariant<br/>example · ∀ claims"]
    contract --> run["<b>Checked</b><br/>nv run<br/>this run, these inputs"]
    contract --> test["<b>Tested</b><br/>nv test<br/>a hundred generated inputs,<br/>counterexamples shrunk"]
    contract --> prove["<b>Proved</b><br/>nv prove<br/>every input, by Lean 4"]
```

Each level costs more and says more. A program that uses none of it compiles to the same code as before, and Lean is needed only by those who run `nv prove`.

## Contracts

```
/** The largest r with r² ≤ n. */
pure fn isqrt(n: int) → int
    requires n ≥ 0
    ensures result^2 ≤ n ∧ n < (result + 1)^2
    example isqrt(99) == 9
    var r = 0
    while (r + 1)^2 ≤ n
        invariant r ≥ 0 ∧ r^2 ≤ n
        decreases n - r^2
        r = r + 1
    → r
```

| Clause | Where | Meaning |
|---|---|---|
| `requires cond` | Opens a function body | What the caller must provide |
| `ensures cond` | Opens a function body | What the function promises; `result` is the value returned and `old(e)` what `e` was on entry (also in a loop `invariant` and an `assert`) |
| `example cond` | Opens a function body | A use that must hold; run by `nv test` |
| `invariant cond` | Opens a loop body | Holds before the loop and after each iteration; in a `for`, `seen` and `rest` are the items passed and those to come |
| `decreases e` | Opens a `while` body | A measure that shrinks, so the loop ends |
| `invariant cond` | In a class body | Holds after construction and after every `pub` method |
| `assert cond` | A statement | Holds here |

All of these are checked at run time. A failed clause panics with its text and line: `isqrt(-1)` gives `isqrt requires n ≥ 0 (line 3)`. `nv build --release` leaves every check out.

**Which contracts run.** In your own files, all of them. In a dependency (the library, a package), only `requires`: a broken precondition is the caller's mistake, while a broken postcondition is the dependency's own and is found when the dependency is tested. `--contracts all` and `--contracts none` change this. It is Eiffel's rule, and it is what lets a library state rich contracts at no cost to the programs that use it.

## Claims

A `∀` on a line of its own is a claim. It panics with a counterexample when it is false.

```
fn main()
    ∀ n ∈ arbitrary<int>(): n < 0 ∨ isqrt(n * n) == n
    ∀ xs ∈ arbitrary<[int]>(): sorted(sorted(xs)) == sorted(xs)
```

Over a collection, a claim is a loop. Over `arbitrary<T>()` it is a property test: the runtime generates values of the type, and when one breaks the claim it looks for the simplest value that still does, and reports that. At the top level of a file a claim is a law, and `nv test` runs it together with the `example` clauses.

## Proofs

`nv prove` writes each `pure` function of a file as a Lean 4 definition that carries its contract, and Lean proves the contract when it compiles the definition.

```
$ nv prove isqrt.nv
proved    isqrt     requires n ≥ 0; ensures result^2 ≤ n ∧ n < (result + 1)^2
nv prove: 1 proved, 0 unproved, 0 skipped
```

The Lean stays close to the source: the same words and the same loops. This is what `nv prove --emit` prints for `isqrt`:

```lean
def isqrt (n : Int) : Id Int
  requires 0 ≤ n
  ensures (result : Int) => result ^ 2 ≤ n ∧ n < (result + 1) ^ 2
:= do
  let mut r : Int := 0
  while (r + 1) ^ 2 ≤ n
    invariant exit => (0 ≤ r ∧ r ^ 2 ≤ n) ∧ (exit → ¬ (r + 1) ^ 2 ≤ n)
    decreasing (n - r ^ 2).toNat
  do
    r := r + 1
  return r
```

```mermaid
flowchart TD
    src["file.nv"] --> front["Lexer → Parser → Elaborator<br/>the typed syntax tree"]
    front --> emit["<b>LeanEmitter</b><br/>one function at a time, callees first"]
    emit -->|"a construct with no model"| skipped["skipped, with the reason"]
    emit --> lean["Lean 4 text"]
    prelude["Prelude: Nordvest.lean<br/>built once per compiler build"] --> lake
    hints["file.hints.lean<br/>written by hand, optional"] --> lake
    lean --> lake["<b>lake env lean</b>"]
    lake --> report["proved / unproved, by the lines of each item"]
```

When a contract is false, or Lean cannot finish, the report gives the clause and the goal that is left:

```
$ nv prove abs.nv
unproved  abs       abs.nv:2
            ensures result ≥ 0
            ensures result == x ∨ result == -x
          | case vc1
          | x : Int
          | ⊢ 0 ≤ if 0 < x then x else x
```

What automation cannot finish goes in a hints file, `<file>.hints.lean`, that you own. Nordvest itself gets no tactic syntax.

### What `pure` means

Only pure functions are translated. A `pure fn` has no effect outside what it is given: no input or output, no global that changes, no tasks, no `unsafe`, `@c` or `@asm`, and calls only to pure things. It may change what it created or was passed. The compiler checks this after elaboration, when it knows what each call resolved to.

### What a proof means

`int` is Lean's `Int`, which does not overflow. The theorem is:

> If the function returns, its contract holds.

The argument: wherever the mathematics and the machine could otherwise disagree, the program panics instead (an index out of bounds, `x!` on nil, a failed `as!`, division by zero, an `int` that overflows). So a run that returns took the same path and computed the same values as the Lean definition. A release build leaves the overflow check out with the contracts and wraps, unless it is built with `--checked`; of such a build the theorem is "if it returns and no `int` operation overflowed".

`float` stays outside: a model over the real numbers would prove what the program does not satisfy.

## Models: reasoning about a class

A class states what an object *is*, for the purpose of its contracts. This queue is an array and a head index to its own code, and a plain list of integers to anyone reasoning about it.

```
class IntQueue
    var items: [int] = []
    var head: int = 0

    model → [int]
        → items.drop(head)

    invariant 0 ≤ head ∧ head ≤ len(items)

    pub pure fn enqueue(item: int)
        ensures model == old(model) + [item]
        items.push(item)

    pub pure fn dequeue() → int?
        ensures model == old(model).drop(1)
        if head ≥ len(items)
            → nil
        let x = items[head]
        head = head + 1
        → x

    pub pure fn size() → int
        ensures result == len(model)
        → len(items) - head
```

A model is read only in clauses, never in `requires` and never in code that runs, so nothing a program does can depend on it.

There are two sides to a model, and `nv prove` handles each.

```mermaid
flowchart LR
    subgraph lib["The file that declares the class"]
        body["Fields and method bodies"] -->|"proved against"| spec["model and ensures"]
    end
    subgraph client["A program that uses the class"]
        code["pure fn using Queue"] -->|"reasons from"| spec2["model and ensures only"]
    end
    spec -.->|"the contract is the interface"| spec2
```

**The class against its model.** On the file that declares the class, each pure method is proved from its body: it does to the fields what its contract says of the model, and it keeps the invariant.

```
$ nv prove queue.nv
proved    IntQueue()        invariant 0 ≤ head ∧ head ≤ len(items)
proved    IntQueue.enqueue  ensures model == old(model) + [item]; invariant 0 ≤ head ∧ head ≤ len(items)
proved    IntQueue.dequeue  ensures model == old(model).drop(1); invariant 0 ≤ head ∧ head ≤ len(items)
proved    IntQueue.size     ensures result == len(model); invariant 0 ≤ head ∧ head ≤ len(items)
nv prove: 4 proved, 0 unproved, 0 skipped
```

`nv prove stdlib/std/collections.nv` proves every method of the library's `Stack`, `Queue` and `Set` this way, without hints.

**A client against the contract.** In a program that uses the class, an object is its model and a method is what its contract says. The library's code is not read past its `model` and `ensures` lines.

```
import std.collections

pure fn firstIn(a: int, b: int) → int
    ensures result == a
    let q = Queue<int>()
    q.enqueue(a)
    q.enqueue(b)
    let x = q.dequeue()
    → x ?? -1
```

Reasoning through a model has three advantages over reasoning through the body: core collection operations are C and have no body to read; where there is a body, the head index and the compaction rule are the wrong things to reason about; and a list comes with hundreds of proved lemmas in Lean.

A model must capture everything a caller can observe. `Set` shows insertion order, so its model is a list without duplicates, not a mathematical set.

### Trusted, tested, proved

A wrong model is a silent hole: proofs about a fiction still check. So every contract a proof relies on has a level, and `nv prove --assumptions` lists them.

```
$ nv prove client.nv --assumptions
proved    firstIn   ensures result == a

Assumptions
  Every proof: if the function returns, and no int overflowed, its contract holds.
  trusted   Queue.enqueue (collections.nv): model == old(model) + [item]; taken from its contract, not proved here
  trusted   Queue.dequeue (collections.nv): model == old(model).drop(1); result == old(model).first(); taken from its contract, not proved here
```

| Level | How a contract gets there |
|---|---|
| Trusted | It is written down |
| Tested | It was run with `--contracts all` over generated inputs |
| Proved | `nv prove` proved the body against it |

## What is not built

From [ADR-005](decisions/ADR-005-proofs-in-lean.md), which designs each of these:

- **Models on interfaces**, so that generic code is proved once against the model.
- **Aliasing.** A model treats a mutable object as a value, which is sound only while one name refers to it. Today `nv prove` accepts the narrowest case: a local that the function created and that never gets a second name. The intended rule, freeze on share, is not implemented.
- **Never panics.** A second tier that proves a function never panics and never overflows.
- **More of the language**: maps, strings, functions that change a parameter, `return` inside a `while`, `break`.
- **In a class**: a method that calls another method of its class, one that throws, a class that inherits fields.

## Further reading

- [ADR-005](decisions/ADR-005-proofs-in-lean.md): the decision, what other projects do, and the alternatives.
- [`tests/proofs/README.md`](../tests/proofs/README.md): the rules of the translation, construct by construct.
- [`examples/contracts.nv`](../examples/contracts.nv): contracts and claims in one runnable program.
