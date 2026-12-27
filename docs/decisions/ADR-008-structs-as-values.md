# ADR-008 — A struct is a value in the generated code too

**Status**: Accepted; implemented.
**Date**: 2026-12-27
**Changes**: the rule "one representation per type" of `CLAUDE.md` for `struct`, and what a compiled package assumes (`Package.ABI` 3)

## Context

The language says a `struct` is a value type, copied on assignment. The compiler built one as it
builds an object of a class: a block on the collected heap with a header, reached by a pointer.
Value semantics were kept by copying the block (`nv_clone`) wherever a struct was bound, passed or
stored.

Measured on a program that adds and scales a `struct Vec2(x: float, y: float)` fifty million
times, that cost 2.05 s where the same program in C takes 0.107 s: every `Vec2(…)` was an
allocation, every argument a copy, and the collector ran 379 times. No program of
`tests/performance` used a struct, so the suite never showed it.

Two places also kept the pointer where they should have copied: `let c = xs[0]` gave the element
itself, so a later `xs[0].y = 8.0` changed `c`.

## Decision

1. **In a local, a parameter and a result a struct is an LLVM aggregate of its fields.** The
   optimiser takes it apart into registers. `Vec2(a.x + b.x, a.y + b.y)` allocates nothing, and a
   function that takes and returns structs is as cheap as one that takes and returns their fields.

2. **Where a word is wanted, a struct is in a box.** An array element, a field of an object, a
   map, a captured variable, a global, a tuple, a value of a type parameter or of `any`, and a
   `T?` each hold one word. There the struct is the heap object it always was: the same layout,
   the same descriptor, so the runtime prints, compares, hashes and dispatches on it unchanged.
   Putting a struct in such a place makes the box; taking it out reads the fields.

3. **A box is never changed.** So two places may hold the same box, and code that moves words
   without knowing their type (a generic function, the runtime's `filter` or `slice`) cannot make
   two structs share a change. `xs[i].x = 5.0` and `body.pos.x = 7.0` take the struct out, change
   the field and put a new box back; the array and the index are worked out once.

4. **A method of a struct is given the address of the struct it is called on.** `v.grow(2.0)`
   changes `v`. Called on a struct in a box (`xs[1].grow(3.0)`), the method works on what was taken
   out, and it is put back if the method changes its fields, which the compiler reads from the
   method's body. Called through an interface or as a function value, the method works on a copy.

5. **A struct in no place cannot be assigned through.** `f().x = 1.0` and `m[k].x = 1.0` are the
   error `struct-copy`: what a call or a map gives is a value of its own, and the change would be
   made to it and lost.

6. **A struct that contains itself, directly or through other structs, stays a reference**, since
   it has no size as a value. Nothing else about it changes.

The elaborator and the NIR are as they were: a struct-typed expression means the struct, `XLoad`
and `SStore` name a field by its index, and `nv_new` and `nv_clone` of a struct are its zero and
itself. Only `backend/LlvmEmitter.kt` knows the two forms (`rep`, `box`, `unbox`, `Place`), which
is why `backend/Kernels.kt`, `nir/Purity.kt` and `nv prove` needed no change.

## Consequences

- The program above takes 0.107 s, as the C does.
- `let c = xs[0]` is a copy. A program that relied on the element and the variable being one
  object changes meaning; none of the conformance programs, examples or outside projects did.
- A mutating method called through an interface no longer changes the struct the interface value
  was made from. (It changed the box before, which nothing else could see unless it shared it.)
- Changing one field of a struct in an array allocates a box, where it was one store. A loop that
  does that for every element is slower than it was; taking the struct out, changing several
  fields and storing it back costs one box.
- A debugger shows a struct in a variable as its fields (`DebugTypes.value`); in an array or a
  field it is an object as before.
- A compiled package passes structs by value: `Package.ABI` is 3, and a package built before is
  refused.

## Not done

**Arrays of structs are arrays of boxes.** `[Vec2]` holds a pointer for each element. Holding the
fields in the array itself would make `xs[i].x = 5.0` one store again and halve the memory, and
is what closes the last 7% between `nbody` and C. It needs the runtime's arrays to have elements
of more than one word, and every function over arrays (some eighty) reads and writes words. It
is a [known limit](../status.md#known-limits), to be taken up when a program needs it.
