# ADR-006 — The language is built to be written by coding agents as well as people

**Status**: Accepted; implemented (see "Not built" for what is left)
**Date**: 2026-12-19
**Replaces**: `AI_SUPPORT.md`, the analysis and plan this record condenses

## Context

A model that writes Nordvest has seen almost none of it. It writes the habits of Python,
Rust and Kotlin, and learns the language from what the compiler says back. The question
was what a language and its tools should do about that.

Evidence on language design for agents is thin. What exists is about feedback and
documentation, and it points the same way.

| Finding | Source |
|---|---|
| A language with no training data fails on syntax first: roughly two-thirds of failures are syntactic, against under 10% for mainstream languages. A condensed manual in context roughly tripled pass rates for a small model (MoonBit HumanEval 11% → 32%, Gleam 6% → 16%). | Giagnorio et al. 2026 [1] |
| Type errors are better feedback than test failures, and detail helps. In 2,400 trials, 97.9% of the runs that fixed the type error also passed every semantic test. Repair rates rose with more error context and with a location. | Krishnamurthi and Flatt 2026 [2] |
| Vague diagnostics do harm. Precise compiler remarks gave a 3.3× success rate; ambiguous ones triggered semantics-breaking hallucinations. | Deo et al. 2026 [3] |
| Unfamiliar languages cost more even when the agent succeeds. OCaml cost 1.4 to 1.7 times the tokens of Python, mostly from repeated non-compiling attempts. | Wu et al. 2026 [4] |
| Constraining generation by the type system cut compilation errors by more than half. | Mündler et al. 2025 [5] |

Cautions:

- The syntax-share and manual-in-context figures of [1] and the per-condition
  repair rates of [2] were read from a summary of the papers, not the tables
  themselves. Treat them as approximate.
- The languages built for agents (Zero, Vow, Aver [7–9]) report their own
  results only. None has an independent evaluation.
- No study was found that compares doc-comment formats for agents, or that
  measures the cost of a handful of Unicode operators.

Where the compiler stood on 2026-12-18, from a dozen small programs written with those
habits: `7 // 2` printed 7 with no diagnostic; a `Result` could be ignored silently;
`c ? a : b`, `0..10`, `async fn` and `"{}"` gave two to four errors each, none naming the
Nordvest form; one parse error hid every type error in the file; a misspelt member got no
suggestion; a panic had no file, line or stack; `nv fmt --ascii` wrote text that did not
parse; and nothing checked a file without linking it.

## Decision

Four rules, in the order they pay.

1. **A diagnostic names the Nordvest form.** One error for one mistake; the idiom of
   another language is recognised and answered with what to write instead; every error
   has a code that `nv explain` describes with a wrong program and the right one; a fix
   that is safe to apply is carried as an edit. A panic says where, with the calls that
   led to it.
2. **Answers come from commands, not from memory.** `nv check --json` (errors, and each
   `todo()` with the type it needs), `nv guide` (the language as it runs, opening with
   what differs from other languages), `nv api` (the library, searchable by the names
   things have elsewhere), `nv outline` (a file without its bodies), `nv example` (a
   program that is known to run, for a feature), `nv explain`. The guide's programs and
   the explanations' programs are compiled and run by the tests, so none of it can drift
   from the compiler.
3. **What can be checked is code.** A doc comment is a summary, paragraphs, and fields
   from a closed set (`nil:`, `Err:`, `panics:`, `aka:`, `see:`). There is no `@param`
   or `@return`: the signature says those, and behaviour is written as `requires`,
   `ensures` and `example` clauses, which run. `nv doc --check` requires a summary on
   every public declaration and `nil:` or `Err:` where the type says a function can fail,
   and a test holds the library to it.
4. **No mistake passes in silence.** A dropped `Result` is an error. There is one error
   model: `Result` with `?` and `match`, and panics; no `try` / `catch` ([ADR-012](ADR-012-language-choices.md)).
   Every symbol has an ASCII spelling that `nv fmt` turns into the symbol.
   `todo()` lets a design be checked before it is implemented.

Decided against, because each would trade an error that explains itself for a silent
mistake:

- **Accepting `a..b`.** It includes `b` in Kotlin and Ruby and leaves it out in Rust and
  in Python's `range`, so either reading is off by one for half of those who write it.
  It stays an error that names both interval forms.
- **`{}` in a string as text.** `print("value {}", x)` would compile and print
  `value {}`.
- **Removing the Unicode operators.** No evidence was found that a handful of symbols
  hurts; they are the language's identity, and each can be typed in ASCII.

## Consequences

- A new kind of error needs a code, a pattern and an explanation (`Diagnostics.kt`); a
  new language feature needs a conformance program, a row in `docs/status.md` that names it
  (which `nv example` reads) and a place in the guide; a new library function needs a
  doc comment that passes the lint. `CLAUDE.md` says where each lives.
- `try`, `catch`, `finally`, and words such as `forall` and `div` in the places they are
  read, are taken from the names a program may use.
- `^` is exponentiation (`5 ^ 3` is 125) and `//` is always a comment. No diagnostic can
  catch every case of either, so both stand at the top of `nv guide`.

## Not built

- `example` clauses in the library, and something that runs them: `nv test` runs the
  examples of a program's own files, and a library module is not a program.
- `nv api` saying whether `nv prove` proved a contract or trusts it; `nv prove` proving
  callers against the contract of a function whose body is `todo()`; an unproved
  contract reported at the one clause that failed (the [roadmap](../roadmap.md)).
- Doc comments are read by the tools from the comments in front of a declaration
  (`doc/Outline.kt`); the parser does not attach them. Hover, `nv api`, `nv doc` and
  "did you mean" all go through the outline, so nothing waits for this.

Dropped: `panics:` generated from `requires` (`nv api` prints the clauses themselves);
an enum for `json.kind` (the codes belong to the functions over raw text, and the `Json`
class, which is what a program uses, has `isNull`, `asStr` and their kin); a CI step for
the doc lint (`OutlineTest` runs it in the build).

## Sources

1. Giagnorio, Martin-Lopez, Bavota. No Resource, No Benchmarks, No Problem? Evaluating and Improving LLMs for Code Generation in No-Resource Languages. 2026. https://arxiv.org/abs/2606.16827
2. Krishnamurthi, Flatt. Type-Error Ablation and AI Coding Agents. 2026. https://arxiv.org/abs/2606.01522
3. Deo, Campanoni, McMichen. AI Coding Agents Need Better Compiler Remarks. 2026. https://arxiv.org/abs/2604.13927
4. Wu, Anderson, Guha. The Best Programming Language for Tokenmaxxing. 2026. https://arxiv.org/abs/2607.22807
5. Mündler, He, Wang, Sen, Song, Vechev. Type-Constrained Code Generation with Language Models. 2025. https://arxiv.org/abs/2504.09246
6. Mündler-Sasahara, Venev, Song, Vechev, He. Generative Compilation: On-the-Fly Compiler Feedback as AI Generates Code. 2026. https://arxiv.org/abs/2607.13921 (abstract only; no figures taken from it)
7. Zero, Vercel Labs. https://www.marktechpost.com/2026/05/17/vercel-labs-introduces-zero-a-systems-programming-language-designed-so-ai-agents-can-read-repair-and-ship-native-programs/
8. Vow. https://vow-lang.vercel.app/
9. Aver. https://jasisz.github.io/aver-language/
10. agentlanguages.dev. https://agentlanguages.dev/
