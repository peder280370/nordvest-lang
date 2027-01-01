# Status

What runs today, feature by feature. Each row names the program in [`tests/conformance/`](../tests/conformance/) that shows it: the program is compiled, run and compared with its expected output, on every build. [`language.md`](language.md) specifies the language as designed, and not all of it runs; a feature without a row here has not been shown to. What is still to be built is in the [roadmap](roadmap.md).

| | Passing | Run by |
|---|---|---|
| Conformance programs | 220 of 220 | `tests/conformance/run.sh` |
| Unit tests | 1466 | `./gradlew build` |
| Examples | 32 of 32 | `examples/run.sh` |

Last measured on 2027-01-01, on macOS arm64 with Apple Clang 21. [Platforms](#platforms) says what has run elsewhere. These counts are kept here and nowhere else.

| Mark | Meaning |
|---|---|
| ok | Prints the expected output. |
| WRONG | Compiles and runs, and prints something else. |
| ERROR | Rejected with a compile error that says so. |
| - | Not started. |

A row marked "unit test only" has no conformance program: a program that is rejected or panics cannot be one. `nv example` reads the tables of this page from inside the compiler, so a row is one line of a table: the mark, the feature (with notes after a `<br>`), and the programs.

To update this page, run `tests/conformance/run.sh`, change the rows whose result changed, and correct the counts above. When adding a feature, add its conformance program first.

## Language

### Basics

| | Feature | Program |
|---|---|---|
| ok | let / var, int, float, bool, str | `var_float` |
| ok | Top-level let | `var_top_level_let` |
| ok | The order top-level lets are set in<br>Each after the ones its initialiser reads, itself or through the functions it reaches, wherever in the file each is written (as in Go); among those that are ready, in the order written. Two that need each other first are the error `initialisation-cycle`. | `var_init_order` |
| ok | String interpolation, format specifiers | `str_concat_eq`, `str_format_spec` |
| ok | A string literal where an `Sql` of std.sql is wanted is a query<br>Its `{value}` are places, and the values are bound and never part of the text; an `Sql` in a place is a part of the query; a raw string is one without places. A `str` given as a query is the error `literal-text`, a value that cannot be bound `literal-value` ([ADR-014](decisions/ADR-014-sql.md)). | `lib_sql` |
| ok | `@literal` on a class: a string literal where the class is wanted<br>The class is given the text between the places (`literalText`) and each `{value}` by its type (`literalInt`, `literalStr`, `literal<Class>`, `literalNil`), so a value is never read as text; a `str` in that place is the error `literal-text` with the advice the annotation states. `Sql` is such a class and the compiler names no type. A literal takes its type from the other side of `+` too. | `cls_literal` |
| ok | A `Result` in a string is the error `result-in-text`<br>`{r?}`, `{r ?? other}` or a `match` say what is meant; `r.toString()` and `print(r)` alone show the Result itself. | `opt_flow`, unit test |
| ok | + - \* / ÷ % and bitwise & \| ⊕ << >><br>>> keeps the sign. Shifts bind tighter than & and \|. | `ops_intdiv_bitwise` |
| ok | ∧ ∨ ¬ and comparisons | `ops_logic_unicode` |
| ok | Chained comparisons: `0 ≤ i < n`<br>Each comparison holds, and an operand in the middle is evaluated once. A chain runs one way (`<` `≤`, or `>` `≥`, with `==` among either); one that turns, or holds `≠`, is the error `chained-comparison`. `nv prove` is given the conjunction. | `math_chained_comparison` |
| ok | The constant is `ℯ` (`math.e`), and `e` is a name<br>A bare `e` that names nothing says where the constant is, with a fix. `nv fmt` writes `math.pi`, `math.e` and `math.inf` as π, ℯ and ∞. | `var_named_e` |
| ok | ÷ % / with negative operands and zero<br>÷ rounds down (-7 ÷ 2 is -4) and % is what that division leaves (-7 % 2 is 1), so a == (a ÷ b) \* b + a % b always and the remainder has the sign of the divisor; floats and `BigInt` do the same. `a.remainder(b)` and `fmod` are the remainder that goes with rounding towards zero. / on two ints gives a float. ÷ and % by an int zero panic. Both are emitted in place, so a known divisor costs a shift or a multiplication. | `arith_division` |
| ok | x ∈ xs, x ∉ xs, p ⇒ q<br>∈ takes an array, a map, a string, anything with `contains`, or an interval. `[a, b]` after ∈ is the closed interval when x is a number or a char, and a two-element array otherwise. ⇒ is `==>` in ASCII, binds looser than ∨, to the right. ∉ is `!in`. | `expr_membership_implies` |
| ok | An ASCII spelling for every symbol<br>`forall` `exists` `sum` `product` before a binding and `in`, `div` and `div=` after an operand, `xor=`, `!in`, `math.pi`, `math.inf`, beside `->` `>=` `<=` `!=` `&&` `\|\|` `!` `in` `==>` `xor`. The five words are names anywhere else. `sum (a, b) in ps: e` is told from a call by its colon. There is no ASCII form of `∑ xs` without a binding: write `sum x in xs: x`. | `syntax_ascii` |
| ok | ^ on ints and floats | `ops_int_pow`, `ops_float_pow` |
| ok | -x^2 is -(x^2); 2^-1; a^b^c is a^(b^c) | `ops_neg_pow` |
| ok | Floats always print with a decimal point | `math_quantifiers` |
| ok | countOnes, leadingZeros, trailingZeros, byteSwap, mulHigh on int | `int_bit_methods` |
| ok | Overflow panics; wrappingAdd/Sub/Mul, checkedAdd/Sub/Mul<br>A `+ - * ^` or negation on int whose result does not fit panics with "integer overflow", as a contract that fails does; `--release` leaves the check out and the operators wrap, unless `--checked`. The wrapping methods wrap and the checked ones give nil in every build. A release build has no overflow tests in it. The least int `÷ -1` is not covered, and a kernel wraps. | `int_overflow_methods` |

### Control flow

| | Feature | Program |
|---|---|---|
| ok | if / else, inline if-then-else | `ctl_inline_if` |
| ok | while, for, break, continue, labels | `ctl_labeled_for`, `ctl_nested_for` |
| ok | for i in [0, n[ with a variable bound | `ctl_for_halfopen_var_bound` |
| ok | `for (i, x) in xs.enumerate()`<br>An index loop with no array of pairs made for it; it goes through the array as it was when the loop began | `ctl_for_enumerate` |
| ok | A literal of two elements after `in`<br>`[a, b]` is the closed interval, unless an element is written as a string, float, bool, nil, tuple, array, map or lambda: then it is the array, so `for s in ["a", "b"]` visits two strings. Two names still read as an interval; if they are not ints the error (pair-is-interval) says so and how to write the two. | `ctl_for_pair_literal` |
| ok | `x ∈ {a, b}`: exactly these values<br>Braces after `∈`, `∉` and `in`, in a condition and wherever something is iterated (`for port in {80, 443}`, `∑ p ∈ {2, 3, 5}: p`, a comprehension): the values written and nothing between them, of any type and any number, where `[204, 304]` is every number from 204 to 304. | `ctl_these_values` |
| ok | An interval in the condition of an inline `if`<br>`if x ∈ [a, b[ then … else …`, also as the term of `∑ …:` and inside a comprehension: the brackets of the interval are not taken for those of a list. | `ctl_if_interval` |
| ok | defer | `ctl_defer` |
| ok | A filter on a for: `for x in xs if cond` | `coll_building` |

### Functions

| | Feature | Program |
|---|---|---|
| ok | Functions, recursion, return, → | `fn_recursion` |
| ok | Named and default arguments | `fn_named_arg`, `fn_default_arg` |
| ok | Pipeline ▷ (ASCII \|>) with _ | `fn_pipeline` |
| ok | The hole as an index<br>`i ▷ xs[_]`, `m[k] ?▷ xs[_]`. | `fn_pipeline_index` |
| ok | Tuple return and destructuring | `fn_tuple_destructure` |
| ok | A lambda that takes a tuple apart, `(a, b) → …`; assignment to a tuple of variables, `(a, b) = (b, a + b)` | `coll_building`, `seq_combinators` |
| ok | Lambdas, closures, functions as arguments<br>A one-line body `fn f() → T → expr` is not supported. | `fn_closure_capture` |
| ok | A lambda of several statements<br>After the brackets of the call, in braces, the statements on the lines below: `xs.forEach { x →`, with `}` under them. Its last expression or `→ value` is what it gives; with several parameters, with none (`run {`), one inside another, and as an argument inside another call. `nv fmt` writes it so, and a one-line trailing lambda as `xs.map { x → x * 2 }`. Statements under a lambda inside the brackets are the error `lambda-block`. | `fn_lambda_block` |
| ok | A lambda where a function that may be missing is wanted<br>`var on: ((int) → bool)? = nil` and then `on = x → x > 0`: the parameters have the types the place says, as for a function that cannot be nil. | `fn_lambda_nullable` |
| ok | todo() where code is still to be written<br>Takes the type its place needs and panics "not implemented" if reached; `todo("why")` adds the text. nv check lists each one as a note with that type (code `hole`), and they are not errors. nv prove does not yet prove callers against the contract of a function whose body is todo(). | `fn_todo_hole` |
| ok | requires and ensures, with `result`<br>Checked while the program runs; a broken clause panics and names it. nv build --release type-checks the clauses and runs none. In a `throws` function, ensures applies to a successful return. | `contract_requires_ensures` |
| ok | `requires` on a function that yields<br>Checked when the function is called, before any element is asked for. It takes no `ensures`. | `contract_sequence` |
| ok | old(e) in ensures<br>e is evaluated on entry, after the requires checks. An array is copied; a map or an instance of a class is a compile error (take old of the values needed). Not inside a lambda. | `contract_old` |
| ok | old(e) in a loop invariant and in assert<br>The same value: what e was when the function was entered. | `contract_old_loop` |
| ok | example clauses<br>`example f(2) == 4`, or a block whose last line is the condition. Type-checked in every build, run only by nv test, where a failed `==` reports what the left side was. A program does not run the examples of the library it uses; `nv test --std [module…]` runs them (153 in 14 of the 22 modules), and a unit test keeps them passing. | `contract_example` |
| ok | assert p<br>A statement when a condition follows the word; `assert(p)` and `assert(p, "why")` are still the calls of std.test. | `contract_assert` |
| ok | invariant and decreases on a while loop<br>The invariant is checked before each test of the condition, not after a break. The measure is an int. | `contract_loop_invariant` |
| ok | invariant on a for loop, with seen and rest<br>Checked before each iteration, and after the loop unless it mentions the loop variable. With seen or rest the collection is first put in an array, and each check costs O(n). | `contract_loop_invariant` |
| ok | invariant in a class, struct or record<br>Checked at the end of the constructor and on return from every `pub` method, `pub` setter and `pub` `[]=`; not assumed or checked on entry, and not after a getter or `[]`. | `contract_class_invariant` |
| ok | requires in a class, struct or record<br>The precondition of the constructor: checked before the object exists, so over its parameters (naming a field is an error), and in a dependency too. A subclass checks its superclasses' as well. | `contract_constructor` |
| ok | Clauses on properties, setters, subscripts<br>requires, ensures and example at the top of the body of a computed property (or of its `get` block), a setter (no example) and `fn []` / `fn []=`. They may be `pure`. | `contract_property_subscript` |
| ok | Contracts on interface methods, inherited<br>Also from a method to what overrides it. The implementation must use the same parameter names. | `contract_interface` |
| ok | requires and ensures under @extern<br>The function becomes the checks around the C call. Not on a generic @extern function. A release build does not type-check these clauses. | `contract_extern` |
| ok | A claim at the top level: a law<br>Type-checked in every build, run only by nv test. | `claim_law` |
| ok | pure fn<br>No input or output, no global that can change, no tasks, no unsafe, @c or @asm, and calls only to pure things; it may change what it made or was passed, `self` included. Declared, not inferred: a function written with `fn` is pure only when it says so, while a lambda, a constructor or a derived method is pure when its body is. `pure` on an @extern function is taken at its word. A method that replaces a pure one must be pure. The error names the effect and the call that leads to it (not-pure). | `pure_functions` |
| ok | A top-level `let` array as a table<br>A pure function may read a top-level `let` of a number, a string, a record or an enum, and of an array of those (or of such arrays) that the whole program only reads in place: `T[i]`, `T.length`, `x ∈ T`, `for x in T`, `∑ x ∈ T`, a `let row = T[i]`, and get, first, last, contains, indexOf, slice, min, max. An array that is passed to a function, held by a `var`, a field or a lambda, or written to is an ordinary array, and the error says where that happens. No word marks a table. Not for an array declared in a compiled package, nor for maps. | `pure_tables` |
| ok | model → T in a class<br>What an object is, for its contracts. Read only in ensures, invariant, assert, example and laws, never in requires or in code that runs; it must be pure. Stack, Queue and Set of std.collections state one, with their methods specified over it. Not in an interface. nv prove proves a pure method's body against the model. | `contract_model` |
| ok | Which clauses run: --contracts<br>own (the default): all of them in the program's files, and only `requires` in the library and in installed packages, so a program does not pay for a library checking itself. all: everything (how the library is tested). none: nothing. On run, build, test. | unit test only |

Every contract clause is left out of a release build, and the contract words are words only in their position. Not done: `break` and an early return leave a loop without a last check of its invariant; a function that yields takes no clauses; nothing checks that a condition is free of side effects.

### Types

| | Feature | Program |
|---|---|---|
| ok | Classes, methods, var fields, properties | `class_body_field_mutation` |
| ok | static fn | `class_static_fn` |
| ok | Subscripts: `fn [](i)` and `fn []=(i, value)` | `class_subscript` |
| ok | Inheritance | `class_inheritance` |
| ok | Delegation with `by`, override | `class_delegation` |
| ok | Structs copy on assignment | `struct_copy_on_assign` |
| ok | A struct is a value in the generated code ([ADR-008](decisions/ADR-008-structs-as-values.md)): its fields in registers when passed, returned and kept in a variable; a box only in an array, a field, a map, a captured variable or a generic value. One taken out of those is a copy; a field of one in an array or an object is changed there (`xs[0].x = 1.0`), also by a method. A field of a struct that a call or a map gave is the error struct-copy. | `struct_methods_by_value`, `struct_value_in_array` |
| ok | A call through an interface or a base class is a test of the type and a direct call when the program has four types or fewer it can be; otherwise looked up by name | `class_dispatch_known_types` |
| ok | Records | `record_eq` |
| ok | Interfaces as parameter types | `iface_as_param` |
| ok | Enums | `enum_match` |
| ok | Extension methods | `ext_method` |
| ok | override is required, and checked<br>A generic class cannot have static functions. | unit test only |

### Pattern matching

| | Feature | Program |
|---|---|---|
| ok | Ranges, wildcard, is | `match_int_range`, `match_is_test` |
| ok | A number below zero as a pattern<br>`-1:`, `-3 \| -2:`, `(-1, -1):`. | `match_negative_number` |
| ok | Sealed variants with any number of fields | `match_sealed_two_fields` |
| ok | A sealed class with methods in its body, and variants that meet at it<br>Below the variants the body holds the methods of every one. An `extend` of a class that is not generic takes `static fn`. Two variants in the arms of an `if` or a `match`, on the sides of `??`, in an array or as the values of a map have the type of the sealed class. | `cls_sealed_methods` |
| ok | Statement arms | `match_statement_arm` |
| ok | A match as the value of a let or an assignment, with statements after it; and `nv fmt` writes it back with its arms | `match_as_value` |
| ok | Exhaustiveness for sealed classes, enums, bool, nullable and Result<br>Guards, or-patterns and nested patterns: not measured. | `match_exhaustive_error` |
| ok | After a `nil:` arm a binding arm has the value; arms that are a value and `nil` join to `T?`<br>A subject that is a nullable of a nullable keeps its binding nullable after the `nil:` arm. | `opt_flow` |

### Null safety

| | Feature | Program |
|---|---|---|
| ok | T?, ??, if let, guard let, ?. | `null_guard_let`, `null_safe_navigation` |
| ok | T? of a reference is the reference itself (no allocation); numbers, enums, nested nullables and type parameters keep nil apart | `null_reference_kinds` |
| ok | A nullable number from a map, channel or sequence, taken apart at once, has no box | `null_number_taken` |
| ok | `x ?? → v`, `?? return`, `?? break`, `?? continue`, `?? throw e`, on a `T?` and on a Result | `opt_flow` |
| ok | `f() ?? e → other(e)`: the error of a Result named after `??`<br>Also before a jump: `?? e → return v`, `?? e → throw Wrapped(e)`. On a value that may only be nil it is the error `no-error-to-name`. | `err_named_after_coalesce` |
| ok | A chain stops at the first nil: `a?.b.c()`<br>What follows a `?.` is passed by with it. On a Result, `f()?.name` passes the error on and reads the member. | `opt_chain` |
| ok | `x?` needs a function that returns a Result<br>Anywhere else it is the error `nowhere-to-pass`; in `main` and in a test it ends the program with the message. | unit test |
| ok | `a ?▷ f(_)`: the pipe that passes nil by<br>At the precedence of `??`, so `a ?▷ f(_) ?? d` reads as it looks. A left side that is never nil is an error. | `opt_flow` |
| ok | A step of `?▷` is run or passed by whole<br>`given ?▷ parse(_)?` reads the value and passes the error of reading it up; the hole may stand under `?`, `!` and a cast. An `e?` or an `e ?? → …` in a step whose `e` does not read the value is the error `step-passed-by`: it would leave the function only when there is a value. `map` on a `T?` or a `Result` is an error that says to write the pipe. | `opt_step_passed_by` |
| ok | `??` and `?▷` bind tighter than a comparison and looser than arithmetic<br>`a ?? 0 > 5` is `(a ?? 0) > 5` and `a ?▷ f(_) == b` is `(a ?▷ f(_)) == b`, as in Swift and Kotlin; `a ?? b + 1` is still `a ?? (b + 1)`. | `null_coalesce_compare` |
| ok | `r ?▷ f(_)` on a `Result`<br>An `Err` passes by as it is, and a value goes into `f`: what `f` gives is the new value, and a `Result` that `f` gives is the result, with the same type of error. `??` at the end gives the value or another. | `err_pipeline` |
| ok | A tuple that may be missing, in a `match`<br>`nil:` and an arm `(a, b):` that takes the tuple apart; the two are every case. | `match_nullable_tuple` |
| ok | What a function that returns nothing gives is not used<br>A method called on such a call, a member asked of it, or the call in a string is the error `no-value`. | `CompileErrorTest` |
| ok | int?, float? and bool? from a function of the program, taken apart at once, have no box; nor has the `T?` of a generic function or method where T is such a type at the call<br>The function has a second entry (`name$into`) that writes the value to a local of the caller. Not for a method reached through an interface, a function of a compiled package, or a result that is kept as a `T?`: those are boxed as before. | `opt_flow`, `opt_generic_number` |

### Errors

| | Feature | Program |
|---|---|---|
| ok | Result, match on Ok / Err, ? | `result_propagate_ok`, `result_propagate_err` |
| ok | throws and throw; no try / catch<br>`fn f() throws E → T` returns a Result\<T, E>; inside, `throw e` is Err(e). The caller uses match or ?. `try`, `catch` and `finally` are reserved and are one error (no-try-catch) that says so; `throw` in a function that cannot fail is throw-outside-throws. | `err_throws_match` |
| ok | A Result that is dropped is a compile error<br>A call that gives a Result may not stand as a statement, in the last line of `main` included: `?`, `match`, a variable, or `_ = f()` to say the outcome does not matter (unused-result). | `result_must_be_used` |

### Collections

| | Feature | Program |
|---|---|---|
| ok | Arrays: literal, index, assignment, slices | `arr_element_assign`, `arr_slice` |
| ok | Bounds checks of a counted loop that calls nothing are made once, in front of it | `arr_loop_bounds` |
| ok | map with a lambda, comprehensions | `arr_map_lambda`, `arr_comprehension`, `arr_comprehension_halfopen` |
| ok | A lambda written at the call of map, filter, reduce, forEach, any, all or count is a loop in place, not a call for each element; one passed by name, with a block body, a capture list, or that leaves (`?? →`, `e?`) is a closure as before | `arr_lambda_in_place` |
| ok | An array of int, float, bool or char is memory the collector does not scan | `arr_lambda_in_place` |
| ok | `xs.popLast()` gives the last element as a `T?`, nil for an empty array, where `pop()` panics<br>`assertTrue(condition, message)` and `assertFalse` of std.test say what was expected. | `arr_pop_last` |
| ok | Matrix literals | `arr_matrix` |
| ok | sort() in place and sorted(): ints by an in-place radix sort, the rest by merge sort | `arr_sort` |
| ok | Maps | `map_literal_index` |
| ok | Two maps are equal when they hold the same keys with equal values, in whatever order they were put | `lib_value` |
| ok | A comprehension that builds a map, `[k: v for …]`, and a filter after each `for` of a comprehension | `coll_building` |
| ok | pushAll, chunked, groupBy, minBy, maxBy; setAll, copy, mapValues on a map | `coll_building` |

### Strings

| | Feature | Program |
|---|---|---|
| ok | Concatenation, ==, length, methods<br>`removePrefix` and `removeSuffix` take a beginning or an end away once, and give the string as it is where it has none | `str_upper`, `str_contains`, `str_remove_prefix` |
| ok | Closed slice s[i, j]<br>`{` in a string always starts interpolation. Write `\{` for a brace, or use a raw string. An empty `{}` is a parse error. | `str_slice_closed` |
| ok | A quantifier in an interpolation, with a format after it: `"{∑ x ∈ xs: x:5}"`<br>A method named without its brackets in an interpolation or as an argument of print is the error method-not-called, with the fix. | `str_interp_quantifier` |
| ok | A number in a radix, and counting in a string<br>`"ff".toInt(16)` (2 to 36, with or without the prefix of that radix) and `255.inRadix(16)`; `s.count(c → c.isDigit())`, `s.count("an")`, `s.count('a')`, and `s.count()` for the length. `[0] * n` is an error that says to write the comprehension. | `str_count_radix` |
| ok | A character by its number: `\u{1F600}` in a string and in a `char`<br>One to six hexadecimal digits in braces, and the four digits of `\u00E9` as before; a number above 10FFFF or one of a surrogate is an error. A `char` literal holds any character, also one beyond the first 65536. | `str_code_point_escape` |

### Mathematical notation

| | Feature | Program |
|---|---|---|
| ok | ∑ ∏ ∀ ∃<br>Block-bodied quantifiers: not measured. | `math_quantifiers`, `conc_par` |
| ok | A filter on a quantifier: `∑ x ∈ xs if p(x): f(x)`<br>Only the elements the condition holds for count, and the term is not computed for the others; `∀ … if p: q` is `p ⇒ q` and `∃ … if p: q` is `p ∧ q`, as a claim too; with `par`, and with the ASCII words. | `math_quantifier_filter` |
| ok | An interval open on the left inside the brackets that follow an interval<br>`∃ j ∈ [0, n[: ¬(∃ m ∈ ]j, n[: …)`: the `:` of the quantifier settles that the bracket before it closes the interval. | `math_interval_nested` |
| ok | A quantifier in parentheses, over an interval<br>`(∃ d ∈ [2, n[: p)` is a bool, not a one-element tuple. | `math_quantifier_paren` |
| ok | ∀ and ∃ as statements: claims<br>∀ panics with the first value for which the condition is false, ∃ when it holds for none. As the last line of a function declared to return bool either is still the value. ∃ over `arbitrary` is the error `claim-not-testable`. `arbitrary<T>(edges: true)` adds the ends of int and the far floats. | `claim_forall_arbitrary`, `claim_exists_edges` |
| ok | arbitrary\<T>() and shrinking<br>100 values, or arbitrary\<T>(count: n), small ones first and the same on every run. T is int, float, bool, char, str, an enum, or an array, tuple or nullable of those; any other type is a compile error. Ints stay within ±100 and floats are eighths: the largest int, NaN and infinity are never tried. A claim written directly over arbitrary\<T>() reports the simplest counterexample found; over a variable holding such an array it reports the first. | `claim_forall_arbitrary` |

### Generics

| | Feature | Program |
|---|---|---|
| ok | Generic functions and classes | `gen_fn_int`, `gen_fn_str`, `gen_class` |
| ok | A bound on a type parameter, and a static function as a value<br>`<T: I>` on a function or a type and `where T: I` on a type: a value of T has the members of I, and a type given for T that is not one is the error `bound-not-met`. `Type.make` without brackets is the function, so what a bound cannot say (how one is made) is passed: `Mapped<Doc>("docs", Doc.fromValue)`. | `gen_bound` |
| ok | A word of the language as the name of a member<br>`q.where(…)`, `a.then(b)`, `x.in`, and `fn where(…)` in the body of a type. | `cls_word_member` |

### Annotations

| | Feature | Program |
|---|---|---|
| ok | @derive Show, Eq, Compare, Hash, Copy | `derive_show`, `derive_copy_with` |
| ok | @derive(Value)<br>`toValue() → Value` and `static fromValue(v) → Result<T, str>` for a class, struct or record, from the fields of its constructor and its body: int, float, bool, str, a `Value`, a type that has the two methods, arrays and maps from str of those, and each with `?`. Reading says what is missing or of the wrong kind; a `var` of the body keeps its initialiser where the value does not name it. A method the type writes itself is kept. Works across a compiled package. A field of another type, and a generic type, is the error `derive-value`. A class also gets `field(name) → any?` and `setField(name, to: any) → bool`, and is a `Fielded`: any field read by its name, and a `var` of its body set by name, from a value of its type. A `weak` or `unowned` field of the body is no part of the value and can only be set: the way back to what the object belongs to (`DeriveValueTest`). | `derive_value` |
| ok | @newtype | `derive_newtype` |
| ok | @builder, @lazy<br>`@config` and `@env` left the language: `Settings` of std.toml reads defaults, a file, the environment and the command line. | unit test only; `lib_settings` |
| ERROR | An annotation the compiler does not know<br>unknown-annotation, with the nearest name as a fix; also an argument that @extern, @include or @test does not take. There are no annotations of a program's own. | unit test only |
| - | @if conditional compilation: accepted, not measured |  |

### Lazy sequences

| | Feature | Program |
|---|---|---|
| ok | yield in a Sequence function<br>A function that yields is a state machine (an LLVM coroutine with its frame on the collected heap): no thread, some 5 ns an element. `yield` must stand in the function itself, not in a lambda inside it, and such a function takes no requires or ensures. A sequence is used once. | `seq_yield` |
| ok | map, flatMap, filter, take, drop, takeWhile, dropWhile, zip, enumerate, chunked on a sequence, each lazy; lazy() on an array; next, first, toArray, forEach, reduce, find, any, all, count; a class with `next() → T?` in a for | `seq_combinators` |
| ok | The lines and the bytes of a file as sequences: fileLines(path), File.lines(), File.chunks(size), File.readBytes(count)<br>A sequence over a file that is left before its end keeps the file open. | `lib_file_stream` |

Any other array method on a sequence (sum, sorted, join, …) is the array's, on toArray().

### Concurrency

| | Feature | Program |
|---|---|---|
| ok | spawn f(x) and spawn blocks, Task\<T>, wait | `conc_spawn_task` |
| ok | parallel scopes | `conc_parallel_scope` |
| ok | par on for, comprehensions and quantifiers | `conc_par` |
| ok | Channels, iteration until closed | `conc_channel` |
| ok | select with after and default | `conc_select` |
| ok | from, after, default as names<br>Words only in the arms of a select; names anywhere else. | `syntax_select_words` |
| ok | Mutex, WaitGroup | `conc_mutex_waitgroup` |

`spawn f(x)` passes the values its arguments have at the spawn. A spawned block may not capture a `var`; it takes `[copy name]`. `par` on a comprehension takes one generator and no filter.

### Below the language

| | Feature | Program |
|---|---|---|
| ok | @extern to C functions | `low_unsafe_ptr` |
| ok | @asm with {name} operands, {ret}, clobbers | `low_asm_operands` |
| ok | unsafe, ptr\<T>, pointer indexing and casts | `low_unsafe_ptr` |
| ok | SIMD vectors f64x2/4/8, i64x2/4/8 | `low_simd_vectors` |
| ok | @c and @cpp blocks<br>A block takes int, float, bool, char, str, ptr\<T>, [int] and [float] variables; other types are a compile error at the block. | `low_c_block` |
| ok | @include of a C header, @extern(lib:) | `low_c_include` |
| ok | nv build -g: lines, variables, types (DWARF) | unit test only |
| ok | nv debug: lldb showing values as written | unit test only |
| ERROR | @extern(cxx:), @CLayout<br>Not to be built ([ADR-012](decisions/ADR-012-language-choices.md)). The errors no-cxx-extern and no-c-layout say to use a @cpp block, and to pass fields to an @c block. | unit test only |

A SIMD vector cannot be stored in an array, a field or a captured variable.

With -g a debugger sees locals, parameters, self and top-level bindings under their Nordvest type names. nv debug opens lldb with nv_lldb.py loaded, which shows strings from memory and asks the runtime (nv_debug_describe) for everything else, so a program's own toString runs when its objects are shown; arrays list their elements. Measured with Apple lldb on macOS arm64 only, and through lldb-dap, where a breakpoint set in a .nv file stops and the variables come back. Not done: variables inside lambdas and spawned blocks (those functions have no debug information at all), lexical scopes, the fields a subclass or variant adds when the variable has the base type, a value whose type is a class's type parameter (shown as a raw word; a function's is shown properly), expressions in Nordvest syntax (lldb takes C), gdb pretty-printers, CodeView for Windows debuggers.

### On a graphics processor

[ADR-007](decisions/ADR-007-gpu-expressions.md) is the design.

| | Feature | Program |
|---|---|---|
| ok | [e for i ∈ [a, b[ gpu], one interval or two | `gpu_map` |
| ok | ∑ ∏ ∀ ∃ over an interval with gpu | `gpu_reduce` |
| ok | Buffer\<f32>, Buffer\<i32>: new, from, [], toArray | `gpu_buffer` |
| ok | A Buffer as bytes and bytes as a Buffer<br>`Bytes.ofFloats(b)`, `Bytes.ofInts(b)`, `bytes.floats()`, `bytes.ints()` (four bytes a number, least significant first; nil where the length is no multiple of 4), `bytes.toBuffer()` (an element a byte): each a copy, in std.bytes. Not for `Buffer<f32x4>`. | `lib_bytes_buffer` |
| ok | A kernel reading Buffers at any index | `gpu_stencil` |
| ok | Buffer\<f32x4>, vectors and ∑ inside a kernel | `gpu_vectors` |
| ok | Index, division, i32 and assert as panics | `gpu_checks` |
| ok | Structs of numbers made, passed, returned, changed | `gpu_structs` |
| ok | & \| ⊕ << >> in a kernel | unit test only |
| ERROR | @gpu on a function, with a fix | unit test only |

Each program prints the same on the device and with NV_GPU=off, which runs the kernels on all cores, as they run where there is no Metal. NV_GPU_STATS=1 says on the standard error stream, when the program ends, what each `gpu` expression cost: where it is written, how often it ran, the time in all and for a run, the dearest first. A `float` in a kernel has 32 bits. A kernel may call functions of the program that hold to its rules (numbers, bools, vectors, structs of numbers, if, loops, Buffers); it may not be recursive or generic, and reads no array, string or object: the error `gpu` names what it met. --checked does not reach into a kernel. Measured on an M2 Pro against C on ten cores: 22 times faster (gpu_mandelbrot), 6 times (gpu_nbody), 1.4 times (gpu_heat), and 50 times slower on a 64 x 64 grid (gpu_small): starting a kernel costs 0.2 ms. On Linux the kernels run on the CPU. Not tried in a compiled package.

### Modules

| | Feature | Program |
|---|---|---|
| ok | import of a file next to the program | `mod_import_file` |
| ok | pub, pub(pkg) and file-private, for functions, types, fields and methods<br>A name is the file's own declaration, then one of a file it imports, then the library's: two files may each have a helper of one name; a name that two imports give is the error ambiguous-name, and `module.name` says which; a file does not see what it does not import. A package is the files under one nv.pkg, and pub(pkg) reaches all of them; where there is no nv.pkg it is the files of one directory. | unit test only |

## Runtime and library

The runtime is C11 in `compiler/src/main/resources/nv/runtime/`, built once per compiler build into a cache directory and linked into each program; a program carries the runtime functions it reaches and no others. [Runtime](runtime.md) describes it.

### Memory

A conservative, non-moving mark-and-sweep collector reclaims what is no longer reachable, cycles included ([ADR-004](decisions/ADR-004-garbage-collection.md)). `NV_GC=off`, `NV_GC=stress` and `NV_GC_STATS=1` control a running program.

| | Feature | Program |
|---|---|---|
| ok | Garbage and cycles are reclaimed | `mem_collect_churn` |
| ok | Tasks allocate while others are collected | `mem_collect_tasks` |
| ok | Tasks, channels and sequences are finalised | CollectorTest |
| ok | `weak` on a field: a way back that is no part of the value<br>Left out of printing, `==`, comparison, hashing and `toValue()`, so objects that refer to each other can be shown and compared. An ordinary reference otherwise; on a variable it is the error `weak-field`. There is no `unowned`, and no reference that becomes nil. | `cls_weak_field` |
| - | Memory from malloc in C code is not scanned |  |

### Library

Library modules are Nordvest source in stdlib/std/, shipped inside the compiler and loaded on `import std.x` or on first use of one of their names.

| | |
|---|---|
| Modules | core, string, math, collections, iter, fmt, io, fs, process, time, rand, hash, json, regex, log, test, concurrent, encoding, bytes, stats, csv, crypto, value, mime, toml, template, xml, html |
| Classes | File, Path, Duration, Instant, Regex, Match, Json, Logger, Env, Stack, Queue, Set, BitSet, Mutex, WaitGroup, Base64, Base32, Hex, Percent, Utf8, Utf16, Charset, Bytes, ByteReader, Csv, CsvReader, CsvWriter, CsvTable, Histogram, Ed25519, Scanner, Value, Mime, MediaType, Toml, Settings, Template, Templates, Expression, Xml, Node, XmlReader, XmlWriter, Selector, Html |

| | Feature | Program |
|---|---|---|
| ok | std.encoding<br>Base64 (both alphabets), Base32, hex, percent-encoding, UTF-8 and UTF-16. A byte is an int in [0, 255] and binary data a [int]; encoders require that, decoders return a Result. `Charset.decode(bytes, name)` reads UTF-8, UTF-16 in either order and windows-1252 (ISO 8859-1, ASCII) by the names the web gives them, and `Charset.marked` says what a byte order mark says; `lib_xml` and `lib_html` read files through it. | `lib_encoding` |
| ok | std.bytes<br>Bytes: a buffer that grows, kept a byte to a byte in the runtime (files, sockets and SQL blobs read and write it without an array between), with integers of 1 to 8 bytes in either byte order, slices, search and `equals`. ByteReader reads one from the front and gives nil when too few bytes are left. | `lib_bytes` |
| ok | std.bytes: fields of bits<br>`BitReader(bytes, order)`: `bits(n)`, `bit()`, `peek(n)`, `skip(n)`, `align()`, `take(bytes)`, each nil when too few bits are left; `BitWriter(order)`: `write(value, n)`, `align()`, `append(bytes)`, `bytes()`. `BitOrder.HighFirst` (the top bit of a byte and of a field first: JPEG, most protocols) or `LowFirst` (DEFLATE, GIF). | `lib_bits` |
| ok | std.stats<br>mean, median, percentile, variance and stddev (sample and population), covariance, correlation, histogram, over [float]. Too little data is a broken `requires`. | `lib_stats` |
| ok | std.crypto<br>`Hmac.sha256`, `sha256Url` and `verify`: HMAC-SHA256, the keyed hash of a signed cookie and of `HS256`. `Secret.token`, `hex` and `bytes`: random values from the system's source, fit for secrets; `Secret.same` compares two in a time that does not tell where they differ. `Ed25519.verify` and `verifyBytes` (RFC 8032; key and signature in Base64). `Rsa.verifySha256`: `RS256` with the modulus and exponent of a JWK, keys of 2048 to 8192 bits, some 3 ms a check at 2048. Signatures are checked only, and nothing encrypts. sha512 in std.hash. Held against the JDK's HMAC, SHA-256, SHA-512, RSA and Ed25519 by the unit tests. | `lib_crypto` |
| ok | std.crypto over bytes: a key from a password<br>`Hmac.sha256Bytes(key, bytes)` is the keyed hash of bytes under a key of bytes, as its 32 bytes; `Pbkdf2.sha256(password, salt, rounds, length)` is PBKDF2 with HMAC-SHA256 (RFC 8018), a key that costs `rounds` hashes for each guess at the password; `sha256Bytes(bytes)` in std.hash. Together they are what SCRAM proves a password with (`std.sql.postgres`). Held against the JDK's by the unit tests. | `lib_crypto_derive` |
| ok | std.csv<br>RFC 4180: quoted fields with separators, quotes and line breaks; a separator of choice; a table with a header row; a reader and a writer a row at a time. Text in memory only, not a file stream. | `lib_csv` |
| ok | Scanner in std.string<br>Reads a text from front to back by byte offset: peek, take, word, span, upTo, until, through, line and column. The searches are `memchr` in the runtime, so a parser pays for a text once and not once for each character it indexes; the line is counted on from where it was asked last. What the parsers below are written with. | `lib_scanner` |
| ok | std.value<br>Value: nil, bool, int, float, an exact number (`Dec`, a `Decimal`), str, date, list and map as one sealed class, for data whose shape is known when the program runs. Lookup by path (`at("servers.0.name")`, `intAt`, `strAt`), `put`, `merged`, `toJson`. `Json.read(text)` reads JSON into one in a single pass over the text, with the line and column of what is wrong, and `Json.toValue()` is the same from a `Json`. What TOML is read into and what a template is filled from. | `lib_value` |
| ok | An exact number in a `Value`<br>`Json.read` gives a `Dec` for a number that a float or an int would not hold as written (`0.1234567890123456789`, `9223372036854775808`) and writes its digits back; a template computes with it exactly; `@derive(Value)` takes a field of `Decimal` or `BigInt`, so a `Mapped` type keeps a `numeric` column of a database digit for digit (`Fields.toDecimal`, `toBigInt`). | `lib_value_decimal` |
| ok | std.mime<br>The media type of a file from its extension or its first bytes (`Mime.ofPath`, `sniff`, `detect`), the extensions of a type, a Content-Type read and written (`MediaType`: parameters, charset, `matches("text/*")`), and the best of what is offered against an Accept header (`Mime.negotiate`, with q values). | `lib_mime` |
| ok | std.toml<br>TOML 1.0 read into a Value and written from one; an error names its line. Dates and times are kept as they are written. Held against the 717 cases of the toml-test suite for 1.0, and what `Toml.format` writes reads back the same. | `lib_toml` |
| ok | Settings in std.toml: the options of a program<br>The defaults, written as TOML, are the schema: a key is an option of the kind of its default, and the comment above it its line in `usage()`. Over them are laid a file (`file`, `toml`), the environment (`env("APP")`: APP_SERVER_PORT) and the command line (`args`: `--server.port=9090`, `--port 9090`, `--verbose`, `--no-verbose`, `-v`, `--`, `--help`), each checked against the defaults, with "did you mean" for a key that is not one. Reading an option then cannot fail. | `lib_settings` |
| ok | std.template<br>`{{ expression }}` and the tags if / else if / else, for (over a list, a map, an interval, with a filter and an else), let, include … with, extends and block; a tag alone on its line leaves no empty line. `Template.html` escapes what it writes unless it is `raw(…)`. `Templates` holds a set that include and extend each other, loaded from a directory, with helpers written in Nordvest. `strict` makes a name the data lacks an error. The words `not`, `and` and `or` of other template languages are errors that say the symbol to write. | `lib_template` |
| ok | Expressions in std.template<br>Written as in Nordvest, with either spelling of each operator: arithmetic, comparison, ∧ ∨ ¬ ⇒, ∈ ∉, ??, `if then else`, ▷, indexing, intervals, list and map literals, the methods of strings, lists and maps under their own names, and lambdas for map, filter, any, all, count, find, sortedBy and groupBy. `Expression.parse(text)?.eval(data)` is one by itself: a rule or a formula kept outside the program. An expression reaches the data, those methods and the helpers it was given, and nothing else. | `lib_expression` |
| ok | std.xml<br>`Xml.parse` gives the root as a Node (Element, Text, CData, Comment, Instruction, Doctype), which is walked (`child`, `all`, `text`, `attr`), changed and written (`toXml`, with indentation that changes no text). `XmlReader` gives a document event by event without the tree; `XmlWriter` writes one piece by piece. Well-formedness is required and an error names line and column. Namespaces are resolved: an element and an attribute have a `namespace()` and a `localName()`, `childNs`, `allNs` and `attrNs` find by them, a part taken out of a document carries the declarations it needs, and `XmlWriter` refuses a prefix that nothing declares. The entities a document declares in its doctype are expanded, to a bound, and one kept outside the document is refused. `Xml.read(path)` and `XmlReader.open(path)` read a file a piece at a time, so a document larger than memory is gone through; a file in UTF-16 or windows-1252, by its mark or its declaration, is read as well. | `lib_xml` |
| ok | CSS selectors over a Node<br>`node.query("ul.menu > li a[href^=http]")`, `first`, and `Selector.parse` for one used many times: names, `*`, `#id`, `.class`, the six attribute tests, the four combinators, a list with commas, and :first-child, :last-child, :only-child, :nth-child, :first-of-type, :last-of-type, :empty, :root, :not and :contains. With `namespaces: ["s": uri]` a name is asked for by namespace: `s|rect`, `*|rect`, `|rect`, `[s|href]`. | `lib_xml`, `lib_html` |
| ok | std.html<br>`Html.parse` reads a page into the tree a browser builds from it, by the rules of HTML, and never fails; `parseAll` keeps the doctype and the comments around the page, and `fragment(text, inside)` reads a piece as what an element holds. Names in lower case, attributes without quotes or values, void elements, `<p>`, `<li>`, `<td>` and their like ended by the next, `script` and `style` as written, `head` and `body` made where they are missing; formatting closed out of turn or left open is closed and opened again; rows, `tbody` and `colgroup` are put in where a table leaves them out, and what a table cannot hold goes in front of it; `<svg>` and `<math>` hold elements in their namespaces; `<template>`, pages of frames, and the old kinds of page whose table stays in its paragraph. Every named entity is read. `Html.read(path)` and `Html.decode(bytes)` find the encoding (mark, `<meta charset>`, else UTF-8 or windows-1252). The tree is the Node of std.xml. `toHtml` writes it back, `plainText` is what a reader sees, `Html.escape` and `unescape`. Held to the tree-construction tests of html5lib: `tests/html5lib/run.sh` fetches them and compares, and all 1778 cases gave the expected tree when it was last run, on 2026-12-27 (left out: the cases that need scripts to run, `selectedcontent`, and one with no input). It is not part of the build or of CI, and is to be run again after a change to `html.nv`, `xml.nv` or `Scanner`. Scripts do not run. | `lib_html` |
| ok | std.fs: a file as bytes<br>readBytes(path) and Path(p).readBytes() give Bytes?, nil when the file cannot be opened; writeBytes(path, bytes) and Path(p).writeBytes(bytes) say whether the file was written. The whole file at once, and a Bytes holds a word for each byte, so a file takes eight times its size in memory. | `lib_file_bytes` |
| ok | std.fs: rights, times and links<br>`modeOf` and `setMode` (the rights as Unix has them), `modifiedAt` and `setModified`, `linkTo(target, path)`, `linkTarget`, `isLink`; each `T?` or a bool where the file is not there. `rm` of a link removes the link. | `lib_fs_rights` |

| ok | std.net<br>TCP over IPv4 and IPv6: `Connection.connect(host, port, timeout)`, `Listener.bind(host, port)` with `accept` and `connections()`, `read`, `readExactly`, `readText`, `readLine` (with a limit), `readAll`, `write`, `writeBytes`, `finish`, `close`, and a time limit on every wait. A failure is a `NetError` (TimedOut, Refused, UnknownHost, AddressInUse, Closed, Other). A call blocks its task. Not encrypted; no UDP; looking up a name has no time limit. | `lib_net` |

| ok | std.url<br>`Url.parse` gives scheme, host, port, path, query, fragment and user (IPv6 in brackets; `mailto:` and its like without `//`); `resolve` works out a reference against a URL and is held to every example of RFC 3986, 5.4; `with` makes a changed copy; `segments`, `target`, `origin`, `portOrDefault`. `Query` reads and writes a query string or a form body: names more than once, `+` and `%XX`, `int`. | `lib_url` |
| ok | std.http: the server and the router<br>`Router`: `get`, `post`, `put`, `patch`, `delete` with `:name` and `*rest` in a pattern (the route that writes more out wins), 404, 405 with `Allow`, HEAD by the GET route, `use` for middleware, `group` for a prefix with middleware of its own, `files` for a directory (each file with an `ETag`, and 304 to a browser that has it), `handle` to try it without a server. `Server`: HTTP/1.1 with keep-alive, bodies by length and in chunks, `Expect: 100-continue`, limits on head and body, a time limit on silence, a limit on connections, each connection a task; a handler that panics is a 500; `start`, `stop`, `wait`. `Request`: route parameters, query, headers, cookies, JSON as a `Value`, a form, `multipart/form-data` with files. `Response`: `text`, `html`, `json`, `redirect`, `file`, `binary`, `error`, headers and `Cookie`. No HTTP/2 and no WebSocket. A router is put together before it answers: a route or middleware added after its first request is a panic that says so, since requests are answered by many tasks at once. | `lib_http` |
| ok | std.http: the client<br>`Http.get`, `post` and `send`: one request on a connection of its own, redirects followed (GET after 301 to 303), a time limit, the answer a `Response`. `https:` over TLS, with `trust:` and `pin:` for a certificate of one's own making. `Server.identity` has a server answer over https. | `lib_http` |
| ok | std.http: what is refused<br>`files` gives the files of its directory only: no path out of it, written whole (`%2Fetc%2Fhosts`) or with `..`, and no file whose name begins with a dot, but for `.well-known`. A control character in a header's value is a space, so a value brings no header of its own and a redirect no tab. A request whose length could be read in two ways is answered 400 and its connection closed: both `Content-Length` and `Transfer-Encoding`, two different lengths, a length that is not digits, an encoding other than `chunked`, white space in a header's name, a chunk longer than it says. The client leaves `Authorization` and `Cookie` behind when a redirect leads to another site, follows none from `https:` to `http:`, and reads an answer of a gigabyte at most. A link inside a directory of files is followed. | `lib_http_safety` |
| ok | std.net: TLS<br>`Connection.secure(host, port)` is a connection encrypted with TLS 1.2 or 1.3 (Mbed TLS, carried with the compiler and built the first time a program encrypts, [ADR-013](decisions/ADR-013-tls.md)); `encrypt` and `encryptAs(identity)` encrypt one that is open, as client and as server; `TlsIdentity.load(certificate, key)`. The host must show a certificate for its name, in date, signed by an authority of the JDK that compiled the program or of the system's file (`SSL_CERT_FILE` names another); else the error is `Untrusted`, and says the certificate's SHA-256. `trust:` adds authorities (a file or PEM text), `pin:` accepts one certificate by its SHA-256, and nothing accepts whatever is shown. One task at a time uses an encrypted connection. On a Mac the authorities that the user or the administrator has added to the keychain as trusted are trusted too (not exercised by a test: it needs such a certificate in the keychain). | `lib_tls` |
| ok | std.net: certificates shown by the client (mutual TLS)<br>`TlsIdentity.of(certificates, key, clients: authorities)` is a server that asks whoever connects for a certificate one of the authorities signed, and lets nobody in without; a client shows one with `identity:` on `Connection.secure`, `encrypt` and `Http.get/post/send`. `connection.peerName` (`CN=alice, O=Example`) and `peerFingerprint` say who came, and `request.client` in `std.http`. | `lib_tls_clients` |
| ok | std.jwt<br>`Jwt.verify(token, keys, issuer:, audience:)` checks a token of an identity provider (RS256, PS256, ES256 on the curve P-256, EdDSA with Ed25519; each with a key of its own kind) against its key set, `Jwks.parse` or `Jwks.fetch(url)`: the signature, the times (`leeway`, `at`), who made it and whom it is for; the error says which failed. `t.subject`, `issuer`, `audiences`, `expires`, `text("email")`, `claim("realm_access.roles")`. `Jwt.signHmac(claims, secret)` and `verifyHmac` for a token of one's own (HS256). Which function is called says how the token must be signed, so `none` and a token signed the other way are refused; a token without `exp` is refused. `Jwt.read` reads without checking. `Ecdsa.verifyP256` and `Rsa.verifyPssSha256` in `std.crypto` are the two checks that the TLS library does, so a program that calls `Jwt.verify` carries it. | `lib_jwt` |
| ok | std.sql: queries, rows, transactions<br>`Database.open(driver, connections:, wait:)` keeps connections ready, and a call that finds none free waits and then fails with `Locked`. `query` (every row), `first`, `each` (a row at a time), `run` (how many rows changed), `insert` (the key given: the one the database remembers, the first column of what the statement gives back, or with `key: "id"` the column a database is to be asked for), `script` (several statements, nothing bound). A `Row` by column name or number: `int`, `float`, `bool`, `text`, `bytes`, each with an `opt…` for a column that may be null, and `toValue`. `transaction(tx → …)` is kept on `Ok` and undone on `Err` or a panic; inside one it is a savepoint. `SqlError` by kind: `BadQuery`, `Violation` (unique, not null, foreign key, check), `Locked`, `TooSlow` (`timeLimit`), `NotOpen`, `BadRow`, `Failed`. `migrate(steps)` runs the steps a database has not had, each in a transaction. `Sql.name`, `list`, `ints`, `texts`, `joined`, `trusted` for what a literal cannot say. A query is one statement; a string in double quotes, ATTACH and extensions are refused. A driver is three interfaces (`SqlDriver`, `SqlConnection`, `SqlStatement`). A connection that is lost is closed when it is given back, and one that sat unused is asked whether it is there. `timeLimit` holds for every statement from when it is set. A query with more values than a statement of the database binds (`SqlDriver.values`) is refused before it is sent. No NUMERIC; nothing asynchronous. | `lib_sql` |
| ok | std.sql: objects in tables<br>`Mapping<T>` says the table, the columns of an object (`write`) and the object of a row (`read`); `Mapped<T: Valued>("docs", Doc.fromValue)` is the mapping of a type with `@derive(Value)`, a field `pageCount` in the column `page_count`. `Table<T>(db, mapping)`, over a database or a transaction: `insert` and `save` (which give the object as it is kept: for a `Mapped` class the one passed, with the key the database gave set in it), `get`, `update`, `all`, `find(condition)`, `count`, `delete`, `remove(object)`, `deleteWhere`. A key of several columns (`keyedBy`). A field that is a list, a map or an object is JSON in its column, and is read back from a column declared `json` or `jsonb` (`row.json`). | `lib_sql_table` |
| ok | std.sql: what an object holds of other tables, and a session<br>On a `Mapped`: `owns("pages", pages(), "doc_id", "number")` (a list of objects that are rows of their own table and part of this one: put in, replaced and taken out with it), `many` (the same rows, read with it and written by themselves), `one("author", authors(), "author_id")` (the row its column names; many to one, one to one), `through("tags", tags(), "book_tags", "book_id", "tag_id")` (many to many: the ties are written, the objects are not); what an object owns is written row by row, a row that stays keeping its place, `without(["pages"])` (a field that is in no column). Read with the object, as deep as the mappings say, as objects of their own classes set by `setField`, and after an insert each object, and each it owns, has its key in place, with one query for each relation however many objects were found; a row that is reached twice is one object (two books, one `Author`); the way back is a `weak var` that `owns` and `many` set (`back`); `fetch(items, "chapters")` reads later what a mapping left out. Written all or nothing. `db.session(s → …)` is a transaction that remembers every object it read, by table and key, however it was reached (`s.table(mapping)`: `get`, `find`, `all`, `fetch`, `add`, `remove`): what has changed in an object since it was read is written when the session ends, each only in what changed, so nothing says `update`. | `lib_sql_relations` |
| ok | std.sql.sqlite<br>`Sqlite.file(path, readOnly:, create:, busy:, attach:)` and `Sqlite.memory()`: SQLite 3.55.0, carried with the compiler and built the first time a program opens a database ([ADR-014](decisions/ADR-014-sql.md)). A file is made for its owner alone, in write-ahead mode, with foreign keys held; several tasks read while one writes, and a writer waits for another as long as `busy`. A file that is no database, or is not there, is an error on opening. Not encrypted. FTS5 is compiled in. | `lib_sql_file` |
| ok | std.sql.postgres<br>`Postgres.server(host, database, user:, password:, port:)` and `Postgres.url("postgres://user:password@host/database?sslmode=…&schema=…")`, with `encrypted(trust:, pin:)`, `plain()`, `schema`, `setting` and `timeout`: PostgreSQL by its own protocol, written in Nordvest over `std.net`, so a program carries no client library ([ADR-014](decisions/ADR-014-sql.md)). Sign-in by SCRAM-SHA-256, in which the server too must show that it knows the password. TLS with the certificate checked unless the server is this machine, and a certificate of the program's own for a server that asks (`encrypted(identity:)`, `sslcert` and `sslkey` in an address); nothing that arrives before the connection is encrypted is read. Places are `$1`, typed by the server from what stands around them; the key of a new row by `returning`, which a `Table` asks for by itself. `boolean` reads as 1 or 0, the whole numbers as int, `real` and `double precision` as float, `numeric` as int or float, `bytea` as `Bytes`, `json` and `jsonb` as JSON, `timestamp` and `timestamptz` as RFC 3339 writes a time, and the rest as their text. Errors by SQLSTATE into the kinds of `SqlError`, without the server's detail, which may hold values. A statement asked while the rows of another arrive; a transaction in which a statement failed is not kept; a lost connection is replaced; a statement whose table has other columns now is made ready anew. A server that says nothing is given up on: in signing in (`timeout`, else half a minute a step), when asked whether it is there (five seconds), and five seconds past the `timeLimit` of a statement. No MD5 sign-in, no `COPY`, no `NOTIFY`. The program named here needs no server; with one (`tests/postgres/run.sh`, Docker; CI runs it on Linux) the driver is run against PostgreSQL 18, and the object programs `lib_sql_table` and `lib_sql_relations` print over it what they print over SQLite, but for the server's own words. | `lib_sql_postgres` |
| ok | std.sql: exact numbers<br>A `Decimal` or a `BigInt` of std.bignum in a query is bound as its digits, all of them, and `row.decimal(name)` (`optDecimal`) gives a column as a `Decimal`: a `numeric` of PostgreSQL, which comes as an int where it is one that fits and else exactly (`SqlDecimal`), a whole number, a float, or text that writes a number, which is how SQLite keeps what neither of its numbers holds. `row.float` gives the nearest float. `tests/postgres/run.sh` holds it against a server. | `lib_sql_decimal` |
| ok | std.bignum: BigInt<br>Whole numbers of any size, as values: `BigInt.of(n)`, `parse(text, radix)`, `ofFloat`, `ofBytes`; `+ - * ÷ % ^`, unary minus, `==`, `<` and the rest, a key of a map; `pow`, `quotient` and `mod` (the other two ways of dividing), `divMod`, `modPow`, `modInverse`, `gcd`, `sqrt`, `shl`, `shr`, `bitLength`, `& | ⊕` and `bit(at)` (a negative number as in two's complement of any length); `toInt() → int?`, `toFloat`, `inRadix`, `toBytes`. `÷` rounds down and `%` goes with the division towards zero, as for an int. Runtime C with no library under it: 32-bit limbs, Karatsuba's multiplication and Knuth's division. `BignumRuntimeTest` holds it to the JDK's BigInteger. | `lib_bignum` |
| ok | std.bignum: Decimal<br>Decimal fractions that are exact: `Decimal.parse("19.99")`, `of`, `ofBig(digits, places)`, `ofFloat`; `+ - *` lose nothing and keep their places (1.10 + 1.90 is 3.00), `divide(divisor, places, rounding)`, `round(places, rounding)` with `Rounding.HalfEven` (the one taken where none is said), `HalfUp`, `HalfDown`, `Up`, `Down`, `Ceiling`, `Floor`; `whole`, `normalized`, `pow`, `scale`, `unscaled`; 2.5 == 2.50, also as the key of a map. Written in Nordvest over BigInt, and held to the JDK's BigDecimal. | `lib_decimal` |
| ok | std.archive: DEFLATE, gzip, zlib<br>`Deflate.compress(bytes, level)` and `expand`, `Gzip` (several members one after another, a name and a time in the header, `marked`) and `Zlib`, each with its checksum checked. `expand(…, limit:)` refuses data that expands to more than a program is ready to hold. Runtime C with no zlib under it: levels 0 to 9, of which 6 gives what zlib's 6 gives in size. Damaged, cut short and foreign data are an `Err` that says which. `ArchiveRuntimeTest` exchanges data with the JDK's java.util.zip in both directions. | `lib_archive` |
| ok | std.archive: zip<br>`Zip.read(bytes)` and `Zip.open(path)` (which reads only the directory, and each file from the archive when it is asked for) expand a file when it is asked for (`bytes`, `text`, with a `limit`); `add`, `addText`, `addDirectory`, `remove`, `toBytes`, `save`; an archive that was read is changed and written again without expanding what was not touched. Names in UTF-8, the rights of Unix, the moment of a file beside its clock's time, and the wide format (zip64) for more than 65535 files or 4 GB. `extractTo(dir)` writes nothing when a name would leave the directory (`../x`), sets rights and times, makes the links last and none that leads out of the directory, and `safeName` is the same test for a program that writes files itself. | `lib_zip` |
| ok | std.archive: tar<br>`Tar.read`, and `Tar.open`, which also takes a `.tar.gz`: ustar, the long names of GNU tar and of pax, files, directories and links. `add`, `addText`, `addDirectory`, `addLink`, `remove`, `toBytes`, and `save`, which gzips for a name ending in `.gz` or `.tgz`. `extractTo(dir)` writes files and directories with their rights and times, never outside the directory and never through a link; links are made last, none that leads out of the directory, and a second name of a file (a hard link) is written as a file. | `lib_tar` |
| ok | std.archive: a piece at a time<br>Files and archives of any size, never held whole: `Gzip.compressFile`, `expandFile`, and `compressPieces`, `expandPieces` over a `Sequence<Bytes>` and a function that takes what was made; `Tar.pack(dir, path)` and `Tar.unpack(path, dir)`, through gzip for a `.tar.gz`; `Zip.pack(dir, path)`, `Zip.extract(name, to)`, and `extractTo` of an archive that was opened. Each takes a `limit` and holds what it writes to the directory, as `extractTo` does. `ArchiveRuntimeTest` holds it to java.util.zip, read as a file and as a stream. | `lib_archive_pieces` |
| ok | std.signal<br>`Signals.listen([Signal.Interrupt, Signal.Terminate])` keeps those signals from ending the program and gives a listener: `wait()` blocks its task until one comes, `poll(ms)` gives nil when none does. Every arrival is kept and every listener is told. `Signals.onEach(signals, handler)` runs a function for each in a task of its own, so it may do anything a task may; `ignore`, `restore`, `send(pid, signal)`, `raise`. Ten signals by name: Interrupt (Ctrl-C), Terminate, Hangup, Quit, Pipe, Child, WindowChange, Continue, and Kill and Stop to send. `SignalRuntimeTest` sends them from outside with `kill`. | `lib_signal` |
| ok | std.http: gzip, and stopping on a signal<br>`app.use(compressed)` sends an answer as gzip to one who takes it (`Accept-Encoding`), where it is text of a kilobyte or more, with `Vary`; the client says it takes gzip and gives the body as it was meant, and one that names an encoding itself gets what was sent. `server.stopOn()` stops a server on Ctrl-C or a request to end, so that what follows `serve` runs. | `lib_http_compressed` |
| ok | std.http: bodies a piece at a time<br>`Response.stream(pieces)` sends a `Sequence<Bytes>` as it is made (in chunks, or by `length`), and `Response.file` a file of any size without holding it. A file is given in part to one who asks (`Range`: 206 with `Content-Range`, 416, `If-Range`), with `Accept-Ranges`, `Last-Modified` and an `ETag` of its time and size. `Server.streams` says which requests are given to their handler before the body is read: `req.pieces()` is the body as it arrives and `req.saveTo(path, limit)` writes it to a file. The client: `Http.download(url, to)` and `Http.upload(url, path)`. A request refused before its body was read (413) is still answered to one who is sending. | `lib_http_stream` |
| ok | std.unicode<br>`Unicode.nfc`, `nfd`, `nfkc`, `nfkd`, `normalize(s, Form)`, `isNormalized`, `equivalent`; `fold` and `caseless` (full case folding); `graphemes`, `graphemeCount`, `first`, `reversed`: characters as a reader counts them (UAX #29, with emoji sequences, flags and the conjuncts of Indic scripts); `category` and `isLetter`, `isMark`, `isNumber`, `isDigit`, `isPunctuation`, `isSymbol`, `isSeparator`, `isUpper`, `isLower`; `combining`. Unicode 16.0, tables in runtime C that only a program that uses them carries. `tests/unicode/run.sh` holds it to the consortium's NormalizationTest and GraphemeBreakTest, and `UnicodeRuntimeTest` to the JDK for every code point. | `lib_unicode` |

`encoding`, `bytes`, `stats`, `csv`, `value`, `mime`, `toml`, `template`, `xml`, `html`, `url` and `http` are written in Nordvest with no runtime code of their own (`http` is over `net`, which has); the last five read their text through `Scanner`, whose searches are runtime C. `lib_file_path` and `lib_regex_json` exercise File, Path, Regex and Json, and `lib_bitset` exercises BitSet; `lib_autoload` uses library classes with no import. The rest is covered by the `*RuntimeTest` unit tests and by the examples.

Planned and not written ([roadmap](roadmap.md)); importing one is the compile error `unknown-module`, which says so: debug.

## Tools

[The toolchain](toolchain.md) describes each command; the rows here say what was measured and what is missing.

| | Feature | Program |
|---|---|---|
| ok | nv run, nv build (-o, --release, -g, --emit-llvm, --contracts, --checked), nv clean<br>A program carries the runtime functions it reaches and no others (the linker's -dead_strip on macOS; sections and --gc-sections on Linux): a program that prints a line is 52 KB on macOS arm64. A build with -g keeps the whole runtime, since the debugger calls into it. |  |
| ok | nv fmt (--check, --stdout, --ascii)<br>Keeps comments. Formatting every conformance program and example gives text that parses, is unchanged by a second formatting, and prints the same. A file with a syntax error is left untouched. Blank lines are normalised, not preserved. `var` on a constructor parameter is dropped. With --ascii no symbol is left outside strings and comments, and the result reads back as the same program (every conformance program and example, in the tests). |  |
| ok | nv test: runs @test functions, examples and laws; compile-checks other files; TAP output<br>nv test --std [module…] does the same for the library's modules, each as a program's own file, so that all its clauses run. A false claim or a broken contract fails the test it happens in. std.test has panicMessage(body) and assertPanics(body). |  |
| ok | An installed nv<br>`./gradlew :tools:release` writes nv-\<version>.tar.gz and .zip: nv.jar with the launchers `nv` and `nv.cmd` beside it. The script unpacks the archive elsewhere and compiles and runs a program outside the checkout; CI runs it on macOS and Linux, and a tag v\<version> publishes the archives, the VS Code extension and SHA256SUMS as a release, which tools/sign-release.sh then signs. `nv.cmd` has not been run. | tests/install/run.sh |
| ok | Packages: nv.pkg, sources in src/, dependencies by path and from git, nv.lock, nv.local, `nv = "…"` and `@since`<br>The script builds three packages that depend on each other by path and from local git repositories. Used outside this repository by flate (inflate, zlib, Adler-32), pdf (the text of PDF files), which depends on it, and the program pdftext; each with tests, and flate and pdf with contracts that `nv prove` proves. Not there: `@deprecated`. | tests/packages/run.sh |
| ok | Compiled packages: `nv pkg dist`, interface files, a signed zip, a dependency by `url`<br>The program of tests/packages (one of every construct: generics, sealed classes, enums, structs, records, properties with setters, subscripts, statics, extensions, delegation, interfaces with default methods implemented by the program, generators, globals, closures) prints the same against the compiled package as against the source, also with --release and with NV_GC=stress, and with the package it depends on compiled or from source. On macOS, and on Linux in CI. The per-target code files other than this machine's are compiled for their machines and not linked. Fetching is tested against local servers, and against GitHub (a public release) only by hand. [Known limits](#known-limits) has what is not there. | tests/packages/run.sh |
| ok | nv outline \<path>… [--pub] [--json]<br>The declarations of a file or directory without their bodies: each as written on one line, with its line, its requires, ensures and example clauses, a class's model and invariants, and the first paragraph of its doc comment. A file with syntax errors gives what parsed. | unit test only |
| ok | nv api [module \| symbol] [--search w] [--json]<br>The library from the source packed in the compiler. No argument: the modules, a line each. A module: its doc comment, which opens with a table of tasks, and a line for each public declaration and member. A symbol (`Path.readText`, `fs.Path`, `readText`): its doc comment, clauses, and its members with theirs. --search looks in names, summaries and `aka:` fields. Not shown: whether nv prove proved or trusts a contract. | unit test only |
| ok | nv example [program \| words]<br>The conformance programs, packed in the compiler with what each prints. No argument: the rows of this page that name a program, then the programs no row names under their opening comment. Words find rows by their text; more than three programs are listed, not printed. | unit test only |
| ok | nv doc --check \<path>… \| --std [module…]<br>What the doc comments of public declarations lack: a summary; `nil:` on a function that returns T?, `Err:` on one that returns a Result or throws; a `see:` that names nothing; `@param` and `@return`; a field whose next line is not indented, and so is read as running text (field-not-read). Exit status 1 when there is any. The 22 library modules pass, and a test keeps it so. The format: a summary, any paragraphs, then the fields nil, Err, panics, aka, see, each of which may run over lines (DocComment in doc/Outline.kt). `see:` is resolved by name only. | unit test only |
| ok | nv doc [path] [--html]<br>Writes docs/api.md from the same outline. A doc comment reaches the syntax tree only as the first thing in a file: anywhere else the lexer keeps it with the comments, which is where the outline reads it. |  |
| ok | nv check \<path>… [--json]<br>Compiles without linking; a directory means every .nv file under it. Exit status 1 when there are errors. The JSON form gives each error its code, message, file, span (start and end; the end is not included), for a type mismatch the expected and found types, and its fixes as text edits. The format is described on CheckReport.toJson. There are no warnings. The one note is `hole`, for a todo(), with the type its place needs. Fixes exist for: `**`, `a..b` and `a..<b` between two names or numbers, `x in xs` likewise, `and` `or`, `def`, `elif`, `let mut`, `const`, `++` `--`, a `:` after a condition, `async`, `await`, `go`, an empty `{}` in a string, `a // b`, `null` `None` `True` `False` `this`, and an undefined name with a near one in scope. Not for the ternary, braces, a body on the `fn` line, or members. | unit test only |
| ok | nv prove \<file> [--emit] [--assumptions] [--json]<br>Covered: int, bool, str (little), arrays, nullables, tuples, structs and records with pure methods, sealed classes, enums, match, while (needs `decreases`) and for loops with invariants, `seen`, an early return in a for loop, calls between contracts, recursion (as a theorem by induction on the function), `throws`, quantifiers, laws over arbitrary\<T>(); a local object of a class with a `model`; a class of the file that states a `model`, proved from its body, with properties, setters and subscripts as methods and fields that are arrays and maps (has, m[k] = v, remove, keys, len). On stdlib/std/collections.nv: 20 proved (every method of Stack, Queue and Set, and listAppend, listMap, listFilter, listFold), 4 skipped, no hints. On stdlib/std/bytes.nv: nothing proved and nothing unproved: a Bytes keeps its bytes in the runtime, so its contract is taken on trust. On stdlib/std/encoding.nv: isBytes. Not covered, reported as skipped: float, maps beyond those operations, strings beyond length and `+`, classes without a model, a method that is not pure, calls another method of its class or throws, a class that inherits fields, a function that changes what it was passed, a second name for an array or map that can be changed, a return inside a while loop, nested loops with a return, mutual recursion, closures that capture a variable they change, bit operations, comprehensions, the methods of a sequence, `?▷`. A program that uses a library class takes its contract on trust: the proof is made by nv prove on the library's file. 37 tests in LeanProofTest; the 16 programs of tests/proofs/cases that compile, and std.collections, are proved by Lean in the build when it is installed. [Contracts and proofs](proofs.md) says what a proof means. | unit test only |
| ok | nv explain [code]<br>91 codes, short names such as type-mismatch. Each has a paragraph; 57 have a program with the error and the program put right, and both are compiled by ErrorCodeTest. An error raised with a message alone gets its code from the message (ErrorCodes.of); one that matches no pattern is `other`, and no message of the elaborator is (ErrorCodeCoverageTest). | unit test only |
| ok | nv guide<br>A reference of about 610 lines, opening with the commands that answer questions and what differs from other languages. GuideTest compiles and runs its twelve programs and compares what they print with the output shown under each. It is written by hand, not generated from this page. | unit test only |
| ok | nv lsp: diagnostics, hover, definition, references, completion, formatting, quick fixes, code lenses, document and workspace symbols, semantic tokens<br>The server is the protocol only; the answers are those of LanguageService in the compiler, which the IntelliJ plugin calls in process. References and definition stay inside the open file and the files it imports; there is no workspace index of uses. | unit test only |
| - | nv lsp: rename, inlay hints |  |

### Editors

| | Feature | Tests |
|---|---|---|
| ok | IntelliJ plugin (ide/nv-intellij): colouring, symbol input, errors with quick fixes, hover, go to declaration, usages in the file, completion, formatting, structure view, symbol index, an inspection, run configurations, a debugger through lldb-dap<br>Not all of it has been tried by hand in a window; the debugger has been run in the headless test only. | 26 in a headless IDE |
| ok | Visual Studio Code extension (ide/nv-vscode): the same from `nv lsp`, with Run, Debug and Run tests, and a debugger through lldb-dap<br>Little used by hand in a window, and not published. | `npm test`; 8 in a real editor |
| - | Both: rename, usages across files, inlay hints, debugging `nv test`, watches and conditions in Nordvest syntax (lldb takes C), keyboard input to the debugged program |  |

## Diagnostics

What the compiler and a running program say about a mistake (ADR-006). Compile errors are checked by DiagnosticsTest, panics by PanicTraceTest; a program that is rejected or panics cannot be a conformance program, which must exit with 0.

| | Feature | Program |
|---|---|---|
| ok | One error for one mistake<br>The first error on a line is the one reported. A statement that does not parse gives up its line and the block under it; a block whose first line failed does not take the statements after it. Messages name what is in the source (`}`, "end of line"), never a token kind. | unit test only |
| ok | Type errors beside syntax errors<br>A file with syntax errors is still checked. Statements on the lines reported are left out; a variable declared on one, or by a statement that failed to type-check, is not reported again where it is used. A return that fails to type-check is still a return. Errors come in the order of the lines. | unit test only |
| ok | The Nordvest form of a foreign idiom<br>`c ? a : b`, `a..b`, `async`, `await`, `go`, `x in xs`, `and` `or` `not`, `def` `func` `function` `fun`, `elif`, `let mut`, `const` `val`, `**`, `++` `--`, `:` after a condition, `{ }` around a block, a body on the `fn` line, an empty `{}` in a string, `null` `None` `True` `False` `this`. `x = a // 2` and `x = a // n` are errors: a comment holding only a number or a name used in the file, at most one space after an operand, on a line with `=`, `→`, `return`, `if` or `while`. Anything else after `//` is a comment, so `f(a // 2)` on a line without those is still not caught. | unit test only |
| ok | Did you mean, for members<br>Fields, properties and methods of a class, and the methods of str, arrays, maps, int, float, char, Result, sequences, channels and tasks (from lists kept beside them in ElabCall.kt). When nothing is close by spelling, the `aka:` fields of the library's doc comments are asked: `p.slurp()` on a Path points to readText, `getenv(…)` to env. | unit test only |
| ok | Calls name the signature<br>A missing, extra or unknown argument shows the signature, with a constructor under its class name; a mismatched argument names its parameter. | unit test only |
| ok | A panic says where<br>`  at name (file:line)` for each call in progress, innermost first; a method with its class; a lambda at the line it is written on; a run of one call (recursion) as one line with a count; 24 lines at most. A broken `requires` is at its clause. Each function keeps a frame on its stack and stores the line before each statement. nv build --release leaves this out and a panic there prints its message alone. Not in the trace: the calls that led to a spawned task or a generator, which start a stack of their own. A panic caught by a test or by panicMessage keeps only its message. | unit test only |
| ok | A lexical error has its place in the span | unit test only |

## Platforms

| Platform | Status |
|---|---|
| macOS arm64 | Developed and measured here: every conformance program, unit test and example. `gpu` expressions run on the graphics processor through Metal. |
| Linux x86_64 | In CI (Ubuntu): the conformance programs, the installed archive and the packages, with the kernels of the `gpu_` programs on the CPU; `std.bignum`, `std.archive` and `std.signal` have run there. Not yet run there: `gpu_structs`, `struct_value_in_array`, `struct_methods_by_value`, `arr_lambda_in_place`, `opt_generic_number`, `class_dispatch_known_types`. |
| Linux arm64 | Measured in a container (Ubuntu, Clang 21), last on 2026-12-21: the 136 conformance programs of that day pass, and the collector under `NV_GC=stress` with several tasks. Not run there: the `gpu_` programs, `yield` as a coroutine, and the programs added since (`seq_combinators`, `coll_building`, `opt_flow`, `str_interp_quantifier`, `lib_file_stream`, and those listed for x86_64). |
| Windows | Deferred ([ADR-011](decisions/ADR-011-windows-deferred.md)). The runtime, `nv_platform_win32.c` included, compiles for x86_64 with the MinGW headers. No program has been linked or run there, and the collector's way of suspending threads there has never executed. |

A function that yields is an LLVM coroutine, and the IR ends it with the two-argument `llvm.coro.end` of LLVM 15 to 17, which a newer LLVM upgrades as it reads. It has run with Apple Clang 21 and with the Clang of CI's Ubuntu; no Clang known to be between 15 and 17 has compiled it.

## Known limits

What is known not to work, or to work slowly, and is not waiting to be mended: each is taken up when a program needs it. Work that is planned is in the [roadmap](roadmap.md).

### Language

- A one-line body `fn f() → T → expr` does not parse; the body goes on the next line.
- `guard` takes only `let`; `guard cond else` is an error that says to write `if`.
- `if let (w, h) = pair()` is a syntax error: a nullable tuple is bound to a name and taken apart below.
- A function that yields takes no `ensures` (`requires` is checked at the call).
- A type parameter has no static members (`T.fromValue(v)`): the function is passed, `Mapped<Doc>("docs", Doc.fromValue)`. A `where` clause on a function is not built; a bound is written `<T: I>`.
- A variable, a parameter and a top-level function cannot have the name of a word of the language (`where`, `by`, `then`); a member can.
- An interface declares no computed property without a body (`fn price → int`): a method, `fn price() → int`.
- A filter does not end an endless sequence: `for n in naturals() if n < 9` never returns, where `take` or `takeWhile` was meant.
- A sequence over a file that is left before its end keeps the file open until the program ends: nothing runs when a sequence is dropped.
- A class of a compiled package cannot be extended (closed-class), and a function that a compiled package adds to a type with `extend` cannot be passed as a value.
- In an `@c` block a variable of the program is a macro, so a C struct with a field of the same name fails in Clang with errors that do not say why; `nv explain no-c-layout` says to choose other names.

### Performance

- An array of structs is an array of boxes ([ADR-008](decisions/ADR-008-structs-as-values.md)): `xs[i].x = 5.0` makes a new box where a C array has one store. A loop that changes several fields of each element should take the struct out, change it and store it back.
- A chain of map and filter builds an array at each step; `xs.lazy()` builds none but calls a closure for each element. The steps of a chain are not joined into one loop.
- A loop that calls a function, even a small pure one of the same file, keeps its bounds checks and is not vectorised.
- A string interpolation makes a string for each part and one for each join; `m[k] = (m[k] ?? 0) + 1` hashes the key twice; a string does not keep its hash.
- Pushing in a loop is slower than a C loop that Clang vectorises: an array's length is in memory, so each push waits for the store of the one before.
- There is no build that is optimised and keeps `requires`: `--release` drops every check.

### GPU

- `gpu` has one back end, Metal. Elsewhere the kernels run on the CPU, where the twin of a kernel is slower than the same loop in C when Clang would vectorise the C (gpu_heat: 2.5 times): a read of a Buffer that is not checked in front of its loop (below) notes a bad index instead of branching, and a thread is started per core for each expression.
- Apple's Metal compiler dies on a loop of whole numbers that it can replace by a closed form needing more than 64 bits. A reduction's own loop is written so that it cannot be folded, and a kernel that Metal refuses for any reason runs on the CPU with one line on stderr; a loop of that kind inside a function that a kernel calls can still meet it.
- A kernel that runs for seconds can be stopped by the system; the panic says "did not finish". Nothing splits a long kernel.
- `int` in a kernel has 64 bits, which a graphics processor computes slowly, `÷` and `%` most of all; there is no `i32` to compute with, only to store. A `÷` or `%` in a counted loop (a `for` over an interval, a `∑`) whose operands the loop leaves alone is computed once before the loop, where every turn would reach it: measured on a sum of 64 terms with two of them, 10.4 ms became 2.0 ms on the device and 4.4 ms on the cores. Any other `÷` or `%` is divided in 32 bits where both numbers are not negative and fit, which an index and a width do (one test, and the 64 bits otherwise): the attention kernels of a small transformer that take a row number apart once a thread went from 3.6 to 2.5 ms, 1.7 to 0.5 ms and 2.6 to 1.7 ms.
- A read of a Buffer in the innermost counted loop of a kernel, at an index that goes evenly with the loop's counter (`x[i * d + k]` in a sum over k, with `+ - *` of values the loop leaves alone), is checked once in front of the loop and then read with an index of 32 bits: the loop is written twice, and one test chooses the copy without checks where the first and the last index are inside the Buffer. The matrix product of a small transformer written as kernels went from 24 to 84 thousand million multiply-adds a second to 42 to 190, and a step of its larger model from 254 ms to 153 ms with the division above. A read at any other index (one that another Buffer gave, one under `÷`), and a read in a loop that has a loop inside it, is checked each time as before.
- Starting a kernel on the device and waiting for it costs some 160 µs whatever it computes, so a program of many small kernels is slow there (`gpu_small`; in that transformer a token written through 64 kernels took 12.8 ms and takes 0.4 ms as plain loops on the processor). Measured with a wait for every fourth and every sixteenth kernel instead of each, it was 56 and 29 µs a kernel; nothing does that, since a kernel's error would then be said later than where the expression stands.
- The threads of a kernel that lie beside each other (the last index of the comprehension) should read numbers that lie beside each other in memory, or the same number: a matrix product that reads a row of 1024 for each of them, the rows 4 KB apart, was three to four times slower than the same product over the matrix transposed. Nothing in the compiler rearranges what a kernel reads.
- `sin`, `cos`, `exp`, `log`, `atan`, `cosh` and `pow` differ in the last digit between Metal and the C library, and the device's `sqrt` is not always the nearest number (`sqrt(1000000.0)` is 1000.00006 there), so a chaotic computation gives pictures that look alike and are not the same bytes on the device and with NV_GPU=off. A number smaller than 32 bits hold in full (below 1.2e-38) is 0 on the device. `tanh` is the compiler's own there beyond 10, since Metal's is 0 at 44 and no number from 45, which ended a training of that transformer in `nan`.
- A kernel cannot capture a vector (`f64x4`) of the enclosing function. Structs in kernels have no vector fields; a struct may not come into a kernel from outside, nor be a Buffer's element. A function cannot give `[f64x4]`.
- A kernel in a compiled package has not been tried.

### Library

- On a Mac, a certificate authority that macOS ships and that the user has since marked as never to be trusted is still trusted by a program: the authorities it carries are those of the JDK that compiled it, and the keychain is read only for what was added to it. `SSL_CERT_FILE` names a file that holds exactly the authorities to trust.

### Tools

- `nv fmt` changes more of a hand-written file than it should: it removes the empty line between a class's first line and its first member and between groups of members, puts a wrapped array literal back on one line however long, and sets every comment after code two spaces from the code. Blank lines are normalised, not preserved.
- `nv prove` skips a function that shifts bits, and one written with a comprehension, the methods of a sequence or `?▷`, which have no model in Lean.
- Debug information: no variables inside lambdas and spawned blocks (those functions have none at all), no lexical scopes, not the fields a subclass or variant adds when the variable has the base type, a value whose type is a class's type parameter shown as a raw word, no gdb pretty-printers, no CodeView. Measured with Apple lldb on macOS arm64 only.
- A panic trace does not hold the calls that led to a spawned task or a generator, and a build of a compiled package names no function of the package in one.
- Compiled packages: C in a package travels as source, so `@include` of a header of the package's own is not found by the client's build; `@if(release)` in a package is decided when the vendor builds, and the interface is the host's variant of the source; a program's test build does not run the package's examples; no registry, no version ranges for a zip, no revoking of keys; fetching from a private GitHub release is written to GitHub's documentation and not tried.
- std.bignum: the operators take two numbers of one kind, since a method is not chosen by the type of its argument: `a + BigInt.of(1)`. A `Decimal` has no `/`, since a quotient needs its places said (`divide`). Nothing is proved of either by `nv prove`.
- std.archive: `read`, `toBytes`, `bytes` and `Tar.open` hold what they are given or give whole, as a `Bytes`; what goes a piece at a time is `pack`, `unpack`, `extract`, `extractTo` of an opened zip and the `…File` and `…Pieces` of `Gzip`. Compressed a piece at a time, what repeats more than a megabyte apart is not found, and a file of a zip that is packed so is always DEFLATE, with its sizes after its bytes. `Zip.pack` and `Tar.pack` write a second name of a file (a hard link) as a file of its own. No encrypted zip, and no compression but DEFLATE: a file of a zip that is packed another way is an `Err` that says the number of the method, and a tar inside bzip2, xz or zstd is not read. A time in a zip is written as the clock of UTC with the moment beside it; a reader that knows only the clock's time takes it for its own zone.
- std.signal: SIGUSR1 and SIGUSR2 are the collector's and are not offered. A signal that ends the program (one not listened for) loses what was printed and not yet written out, when the output is a pipe or a file. On Windows only Interrupt and Terminate would exist (the console's Ctrl-C, Ctrl-Break and close), and nothing of it has been compiled or run.
- std.http: `compressed` leaves an answer that is streamed as it is, and a file of more than 64 KiB; an answer is compressed anew for each request, also a file of `files`. A request is given to its handler before its body is read only where `Server.streams` says so, and middleware that reads the body (`form`, `json`) then holds it whole, up to `maxBody`. One range of a file is given; a request for several is answered with the whole file. `multipart/form-data` is read whole.
- std.sql.postgres: a place that nothing stands around is text, so a number or bytes by themselves say their type (`select {n}::int`, `{b}::bytea`). A query that is left before its last row is read to its end. A bare `Decimal` or `BigInt` likewise (`{d}::numeric`); beside a `numeric` column it needs none. A password is proved as it is written (no SASLprep), so one in characters that have another form is given as it was set. Text holds no character of number 0. Without a `timeLimit` a statement is waited for as long as the server is silent. A program that names `Postgres` carries the TLS library, whether or not it encrypts.
- std.sql: SQLite has no exact number: a `Decimal` is kept as written in a column declared `text`, and a column declared `numeric` makes a float of what an int does not hold. An object that holds anything of other tables has a key of one whole number. Nothing is read at the first touch of a field: `fetch` is asked. Two objects that hold each other need one of the two fields `weak`, or neither has a value that ends. The first program that opens a database waits some ten seconds while SQLite is compiled, once for each build of the compiler.
