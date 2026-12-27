# CLAUDE.md

Guidance for Claude Code (claude.ai/code) when working in this repository.

## What this is

Nordvest is a statically typed, compiled, indentation-sensitive language with mathematical notation in the grammar. This repository holds the compiler (Kotlin, emits textual LLVM IR, links with Clang), its C runtime, the standard library (Nordvest source), the `nv` CLI and language server, an IntelliJ plugin, a Visual Studio Code extension, and the documentation.

**Status:** the language, the runtime, the first tier of the library, packages and compiled packages are implemented, and every program in `tests/conformance/` and every example passes on macOS arm64. `docs/status.md` holds the counts (which are kept there and nowhere else), what has run on Linux x86_64 (CI) and Linux arm64, and the known limits; `docs/roadmap.md` holds what is still to be built. Memory is reclaimed by a collector in the runtime. Windows is deferred (ADR-011): nothing has been linked or run on it, and no work waits for it. The Kotlin compiler is the permanent implementation; self-hosting is not a goal. Portability to macOS and Linux is a goal, and the rules that keep Windows possible still hold (`docs/runtime.md`, Portability).

| Document | Use it for |
|---|---|
| `docs/status.md` | What runs today, feature by feature, each row backed by a conformance program; the counts of passing tests; the platforms; the known limits. `nv example` reads its tables. |
| `docs/roadmap.md` | What is still to be built (the planned library modules, tooling, proofs), the open findings (kept empty), and the open questions. |
| `docs/language.md`, `docs/nv.peg` | Prose specification and PEG grammar. Authoritative for intended syntax and semantics. |
| `docs/decisions/ADR-*.md` | Accepted decisions: `gpu` expressions and `Buffer` (ADR-007), structs as values in the generated code (ADR-008), garbage collection (ADR-004, which replaced the reference counting of ADR-001), proofs in Lean and library models (ADR-005, which also lists what `nv prove` does not do yet), packages, versions from git, `nv.lock` and `nv.local` (ADR-009), compiled packages, static linking and selling (ADR-010), Windows deferred and what it takes (ADR-011), the smaller choices of the language with what was declined (ADR-012: errors, concurrency, intervals, overflow, contracts, names by file, sequences), what the language and its tools do for coding agents (ADR-006: diagnostics, the commands that answer questions, doc comments, one error model), UTF-8/Unicode policy, textual LLVM IR backend. |
| `docs/` | Explanatory pages with diagrams: architecture, runtime, contracts and proofs, the toolchain, building and testing, influences; `docs/README.md` is their index and states the goals. Where they disagree with the files above, those win. `README.md` is the introduction to the language and links here. |

The spec describes the language as designed. Not all of it runs. Check `docs/status.md` before assuming a feature works: a row there is backed by a program that was run.

## Commands

```bash
./gradlew build                 # compile everything and run all JUnit tests
./gradlew :tools:fatJar         # build tools/build/libs/nv.jar, which ./nv needs
./gradlew :tools:release        # nv-<version>.tar.gz and .zip: nv.jar with the launchers nv and nv.cmd beside it
./gradlew :tools:readmePictures # docs/readme/*.svg, the code README.md shows, from the .nv files beside them
tests/install/run.sh            # the archive unpacked elsewhere and used outside the checkout
tests/packages/run.sh           # packages that depend on each other by path, from local git repositories, and compiled (kit, kitapp)
./gradlew :tests:test --tests 'nv.tests.ParserTest'            # one test class
./gradlew :tests:test --tests 'nv.tests.ParserTest.some name'  # one test

./nv run   file.nv              # compile and run
./nv build file.nv [-o out] [--release] [-g] [--emit-llvm] [--contracts own|all|none] [--checked]
./nv debug file.nv [args]       # build with -g and open lldb with nv_lldb.py loaded; --script prints its path
./nv fmt   file.nv [--check] [--stdout] [--ascii]
./nv check <path>… [--json]     # errors without building, and each todo() with the type it needs; a directory means every .nv file in it
./nv outline <path>… [--pub] [--json]   # declarations without bodies: signatures, contracts, doc summaries
./nv api [module | symbol] [--search word] [--json]   # the library: a module's declarations, or one in full
./nv example [program | words]  # a conformance program for a feature, with what it prints
./nv prove file.nv [--emit] [--assumptions] [--json]   # the pure functions as Lean 4, their contracts proved by Lean (needs elan)
./nv explain [code]             # describe an error code such as type-mismatch, or list them
./nv guide                      # a short reference to the language as it runs
./nv test  [path]               # TAP output; runs @test functions, example clauses and laws, compile-checks other files
./nv test  --std [module…]      # the example clauses of the library, each module as a program's own file
./nv doc   [path] [--html]
./nv doc --check <path>… | --std [module…]   # what the doc comments of public declarations lack
./nv pkg   init [--lib] | new <name> [--lib] | add <name> --path <dir> | add <name> --git <url> | install | list [--of <program>] | licenses
./nv pkg   local [<name> <dir> | <name> --remove]   # nv.local: build a dependency from a checkout in place of its release; --released (run, build, test, debug, check) builds without it
./nv pkg   dist [-o dir] [--contracts none|both] [--sign keyfile]   # the package without its source: <name>-<version>/ (interface/*.nvi, code/*.ll) and a zip of it and its path dependencies
./nv pkg   key <file> | add <name> --url <zip> --version v [--key k]   # a key pair to sign with; depend on a signed zip
./nv pkg   sign <file> --key <keyfile> | verify <file> --key <public key>   # sign any file, as a release's are; check one
./nv lsp                        # LSP server on stdio
./nv clean                      # delete .nv-cache/ in the current directory
./nv version                    # the release number, which is written once, in compiler/src/main/resources/nv/version.txt
tests/conformance/run.sh        # every conformance program against its .expected
tests/proofs/run.sh             # the hand-written Lean of tests/proofs (skips without Lean)
examples/run.sh                 # every example; compares output where an .expected exists
tests/performance/run.py        # time 23 problems in Nordvest, C and Java, and 4 gpu_ ones on the graphics processor (not part of the build or CI)
```

- **Gradle needs to find a JDK 25.** The wrapper is Gradle 9.4.1 and both builds (the root and the IntelliJ plugin) pin a Java 25 toolchain, on Kotlin 2.4.0, and download none. If Gradle reports that no Java 25 installation matches, set `JAVA_HOME` to a JDK 25. The classes are Java 25 bytecode: `./nv` needs Java 25+, and the plugin an IntelliJ that runs on Java 25 (it is built against 2026.2.3, `sinceBuild` 262). Keep the Kotlin version at or below the one that IDE brings, since the plugin uses the IDE's Kotlin library.
- **Clang must be on `PATH`** (LLVM 15 or newer: the IR uses opaque pointers). Tests that run binaries skip themselves when it is missing.
- **Rebuild the JAR after any change to the compiler, the C runtime or `stdlib/std/`.** `./nv` runs the fat JAR, and the runtime and library travel inside it. `./gradlew build` does not build it.
- **The caches key on the compiler build.** `nv run` and `nv build` cache IR in `./.nv-cache/`, and the compiled runtime lives in a per-user cache directory (`~/Library/Caches/nordvest`, `$XDG_CACHE_HOME/nordvest` or `%LOCALAPPDATA%\nordvest`). Both are rebuilt when the JAR changes. If a result looks stale anyway, `rm -rf .nv-cache`.

The Visual Studio Code extension (`ide/nv-vscode`) is an npm package: `npm install`, then `npm run check | build | test | test:vscode | package`. `npm test` needs the fat JAR; `test:vscode` downloads the editor and opens a window. `./gradlew :tools:vscodeFiles` writes its two generated files.

The IntelliJ plugin is a Gradle build of its own that includes this one and links the `compiler` project (same Gradle version): `cd ide/nv-intellij && ./gradlew runIde | test | buildPlugin`. Its debugger (`debug/`) builds with `nv build -g` and drives `lldb-dap` by the Debug Adapter Protocol, loading `nv_lldb.py`; `NordvestDebuggerTest` runs a session with the real `./nv`, so build the fat JAR first. Its tests run the plugin in a headless IDE; run them after changing anything in `nv.compiler.editor`, the lexer's tolerant mode, `Symbols` or `Outline`.

## Architecture

Gradle subprojects: `compiler` (library), `tools` (CLI, depends on compiler), `tests` (all compiler and CLI tests, depends on both).

`Compiler.compile(source, path, targetArch, testMode, debugInfo)` in `compiler/src/main/kotlin/nv/compiler/Compiler.kt` runs the pipeline on a program and the files it imports, and returns `CompileResult.IrSuccess(llvmIr, dependencies, hasMain)` or `Failure(errors)`:

| Stage | Package | Notes |
|---|---|---|
| Lexer | `lexer/` | Unicode-aware; synthesises INDENT/DEDENT; decides whether a `[` closes an interval such as `[a, b[`. |
| Parser | `parser/` | Hand-written recursive descent producing the AST in `Ast.kt`. Results are `Success`, `Recovered` or `Failure`. `AstPrinter` gives the S-expression form that `AstPrinterTest` compares. |
| Elaborator | `nir/` | Name resolution, type inference and checking, exhaustiveness, desugaring, in one pass. `Elaborator.kt` holds declarations and scopes; `ElabStmt.kt`, `ElabExpr.kt`, `ElabCall.kt` and `ElabUnsafe.kt` are extension functions over it. Output is NIR (`Tree.kt`, types in `Types.kt`). |
| Emitter | `backend/LlvmEmitter.kt` | Translates NIR to one `.ll` module as text. |
| Toolchain | `backend/Toolchain.kt` | Compiles the C runtime once per compiler build, then links each program with Clang. |
| Formatter | `format/` | Used by `nv fmt` and LSP formatting. Comments are not in the AST: pass `Lexer.comments` to `Formatter.format` or they are lost. |

Things that are not obvious from the file list:

- **The runtime is C**, in `compiler/src/main/resources/nv/runtime/`: `nv_gc.c` (the heap and its collector), `nv_core.c` (strings, arrays, maps, printing, dispatch), `nv_std.c` (methods, test runner), `nv_conc.c` (tasks, channels, generators), `nv_lib.c` (files, processes, time, JSON, hashes, …), `nv_regex.c`. Only `nv_platform_posix.c` and `nv_platform_win32.c` may include system headers; everything else uses the C standard library and `nv_platform.h`.
- **The library is Nordvest source.** `stdlib/std/*.nv` is packed into the JAR. A module is loaded on `import std.x`, or when a program first uses a name the module defines (an index of names is built by regular expression in `Compiler.kt`). Library function bodies are elaborated only when called, and only what is reached is emitted, so a module costs a program nothing until it is used; of the C runtime the linker keeps what the program reaches (`Toolchain.UNREACHED`), except in a build with `-g`, which keeps it all for the debugger. The names in the index are first come, first served across modules, so a new module puts its functions in classes (`Base64.encode`, `Csv.parse`) unless a bare name is unmistakably its own (`mean`). Inside a class a bare name means the method, so library classes call `_name` duplicates of their `@extern` functions.
- **Packages.** `Package.kt` in the compiler reads `nv.pkg` (name, version, description, license, entry, `[dependencies]` by path or from git) and finds the package of a file: the nearest `nv.pkg` at or above it. `Compiler.front` resolves imports with it, so the CLI, the language server and `nv prove` agree. The sources of a package are in `src/` (`Package.sources`) and a module's full name is `<package>.<path from src/>`, the package's name being the one in `nv.pkg`; a `module` line that says anything else is the error `module-name` (`moduleLine` in `Compiler.kt`); what is beside `src/` (`tests/`) is no module, and imports its helpers as files beside it; `Elaborator.canonicalModule` turns the short name that a file of the package may write into that, so one file is one module however it was imported. `Elaborator.ownPackage` is the program's package root: files of any other package are dependencies (`dependency()` in `ElabContract.kt`), and `checkVisible` holds `pub(pkg)` to one root. The commands that take no file (`entryFile`, `project` in `tools/Command.kt`) and the cache directory look for the package from the working directory. With no `nv.pkg` everything is as before: imports beside the entry file, `pub(pkg)` for one directory. A dependency from git is resolved through `nv.lock` beside the `nv.pkg` of the package being built (`Lock`, `Package.graph`): the lock names the commit, and the repository is in the per-user cache (`Packages.checkout`). Reading a package never touches the network, since the language server asks on every keystroke; only `nv pkg install` (`tools/Install.kt`) runs `git`, chooses versions and writes the lock. `nv.local` beside the nv.pkg of the package being built (`Local` in `Package.kt`, ADR-009) names checkouts that stand for packages wherever `Package.resolve` meets their name, unless the directory is missing or `Packages.released` is set: that is `--released` (`BuildOptions.of` sets it and `run` in `Main.kt` puts it back), and `Install` and `Dist` run inside `Packages.asReleased`, so the lock and a compiled package never see a checkout. `Graph.local` is what was replaced, which `Build.local` says on standard error. Never put an `nv.pkg` above `tests/` or the repository root, or every test file becomes part of that package.
- **Compiled packages.** A package without `src/` and with `interface/` is compiled (`Package.compiled`): its modules are the `.nvi` files there and its code is `code/any.ll`. `nv pkg dist` (`tools/Dist.kt`) writes one: `Compiler.packageModule` compiles a file that imports every module, with `Elaborator.alone` set, and `leaveOnly` then drops the functions of other packages (called by symbol), marks what is not `exported` as `hidden` (`internal` in the IR) and names the set-up function `nv.init.<package>`; `doc/Interface.kt` writes each `.nvi` from the outline's text and the elaborator's types. On the other side `Elaborator.compiledFile` is true for a `.nvi` path: `force` never elaborates what such a file declares (`FnInfo.external`), the emitter declares it at the call, and types, enums and globals from it are `external`. A build with a compiled package has several modules (`severalModules`): library types are `shared` (`linkonce_odr`, with every method, since the linker keeps any one copy), globals are visible to the linker, a source package that a compiled one depends on is emitted whole (`whole`), `main` calls each `nv.init.…` first, and the module's first lines name the code files (`Toolchain.LINKED`) that `Toolchain.link` adds. A class lays its fields out the same on both sides: change the order in `fillClass`, the calling convention, the object header or the naming of symbols, and `Package.ABI` goes up (and the number in `tests/packages/run.sh` with it). `atBoundary` makes the program check the `requires` of a package built with `--contracts none`. The code is `code/any.ll`, or a file for each of `Package.TARGETS` when the source has `@asm` or `@if` (`Dist.PER_TARGET`), and `….unchecked.ll` beside each with `--contracts both` (`Package.code(release)` chooses); `Toolchain.packageObjects` keeps the object of each in the per-user cache and an optimised build tries `-flto`. `tools/Zip.kt` packs the directories with `nv.index` (deterministic: sorted, no times) and holds `Signing` (Ed25519 by the JDK); a dependency by `url` (`Dependency.url`, `key`) is fetched by `Install.unzipped` (`Zip.fetch`: the login of `~/.netrc` for the host, redirects followed by hand so that it goes no further; `PackageFetchTest`), checked, unpacked under the SHA-256 of the zip, which nv.lock keeps as `sha256`. The runtime's `nv_ed25519_verify` (`std.crypto`) checks the same signatures and `CryptoRuntimeTest` holds it against the JDK. `Dist` ends each nv.pkg with `[built-against]` (`Package.against`: version and interface hash of each dependency), which `Package.resolve` holds the build to. `nv = "…"` in nv.pkg (`Package.nv`) is the oldest compiler the package builds with; `@since("x.y.z")` on a library declaration is checked against it by `Since` (in `Purity.kt`, error `needs-newer-nv`): put it on every new public library declaration. `Package.graph` is cached against the lock and the nv.pkg of every package in it. `tests/packages/kit` exports one of every construct and `run.sh` compares `kitapp` against source and against the compiled package: a new kind of declaration goes into both and into `Interface.kt`.
- **Names by file.** `fns`, `classes`, `enums` and `globals` in `Elaborator.kt` are `Names` of its `Scope` (`nir/Scope.kt`, which holds the rule and is tested alone by `ScopeTest`): indexing one looks in the declarations of `currentFile`, then in those of the files it imports (`fileTables`, `importsOf`), then in the library, and a name that two imports give is `ambiguous-name` (`scoped`). So `currentFile` must be right wherever a name is looked up: `inFile(file) { … }` sets it for a block and puts it back, and code that runs after elaboration uses that, as `LeanEmitter` does. `anywhere(name)` is the whole program's, for `main` and for messages. Symbols (`Elaborator.symbol`, `ClassInfo.sym`) carry the package and module of the file, `nv.f.pdf.parser.name`, and are the same in every program the file is compiled into.
- **One representation per type, and two for a struct.** `int`, `char`, enums and type parameters are `i64`; `float` is `double`; `bool` is `i1`; everything else is a pointer to a heap object with a header. A `struct` is that too wherever a word is wanted (an array element, a field, a map, a captured variable, a global, a tuple, a generic or `any` value, a `T?`): that is what `Ty.repr()` says, and all the elaborator knows. In a local, a parameter and a result the emitter holds it as an LLVM aggregate of its fields (ADR-008; `Ty.rep()`, `structOf`, `box` and `unbox` in `LlvmEmitter.kt`): `toWord` makes the box and `fromWord` reads it, and a box is never changed afterwards, so two places may hold one. `XLoad` and `SStore` on a struct go through a `Place` (`placeOf`: a slot, a word that holds a box, a part of either): a field of a struct in a box is changed by taking the struct out and putting a new box back (`enter`, `leave`). A method of a struct takes `self` by address (`byAddress`), and a struct in a box is put back after the call only if the method changes its fields (`changesSelf` reads the body). `nv_new` of a struct is zero and `nv_clone` is the value. So the elaborator must not put a struct it means to change in a temporary: `placed` in `ElabStmt.kt` keeps the place and gives the error `struct-copy` for a struct that is in none. A runtime function, a foreign C function and a method that an interface supplies (its `self` is any object of the interface) are given the box, and `fit` in the emitter turns one form into the other wherever an argument or a returned value has the form its place does not. `T?` of a reference is that reference or null; of anything else (a number, a bool, an enum, another nullable) it is null or a box. For a type parameter the descriptor decides at run time: `optKind` in `Elaborator.kt` and `nv_some` / `nv_opt_value` in the runtime hold the one rule, so a type parameter's descriptor must be right, and a runtime function that returns a `T?` builds it with `nv_some`. Where a `T?` of a number comes straight from a runtime call and is taken apart at once (`??`, `if let`, `guard let`, `for`), `taken` in `Elaborator.kt` calls the function's `_into` twin instead, which writes the value to a local and returns whether there was one; a generic function that says `T?` is called the same way where T is a number at the call (`taken` looks through the `RETYPE` of a generic call, and the twin treats `nv_some` as it does `nv_box`); the names with a twin are in `Runtime.INTO` (`nir/Runtime.kt`, which also says which runtime functions have an effect and which a kernel refuses; `RuntimeNamesTest` holds every `nv_…` name the compiler writes to the C runtime). Generics are erased, with type descriptors as hidden arguments. Dynamic calls go through per-type method tables of word-ABI thunks.
- **Sequences.** A function that contains `yield` is emitted as an LLVM coroutine (`Fn.coroutine`; `coroutineIntrinsics`, `suspend` and the `coro.*` blocks in `LlvmEmitter.kt`): its frame is allocated with `nv_alloc`, so the collector sees what it holds between two elements, and `nv_yield` is no runtime function but a store to the promise and a suspend. The runtime (`NvGen` in `nv_conc.c`) knows only the frame's first words, `{resume, destroy, promise}`, and pulls: each combinator is an `NvGen` of a kind (`S_MAP`, `S_FILTER`, …) holding its source, and `gen_pull` is the one loop. A new combinator is a kind there, a function `nv_gen_…`, and a row in the `seq` table of `nir/Builtins.kt`; a method not in that table falls back to the array's on `toArray()`. The IR uses the two-argument `llvm.coro.end` of LLVM 15 to 17, which newer versions upgrade on reading.
- **Nullable numbers from user functions.** `taken` also handles a call of a function of the program that returns `int?`, `float?` or `bool?` (`FnInfo.into`, `XCall.slot`): the emitter writes a second entry `<symbol>$into(…, ptr out) → i1` (`emitInto`, which must see through whatever wraps the returned expression) and the call reads the local. An external function (a `.nvi` declaration), an abstract method or a call through a table is boxed as before.
- **`@extern` ABI.** A symbol starting with `nv_` uses the runtime's types. Any other symbol is foreign: `str` crosses as `char*` and a nullable reference as a pointer that may be NULL.
- **Memory is collected** by `nv_gc.c`: conservative, non-moving, stop-the-world mark-and-sweep. The compiler tells it nothing except where the module's globals are (`nv_gc_add_root`, emitted in `main`). Any word that looks like an address into a block keeps the block alive, so runtime C code may hold objects in locals. An array whose descriptor is `nv_desc_int`, `nv_desc_float`, `nv_desc_bool` or `nv_desc_char` itself keeps its elements in memory the collector does not scan (`numbers` in `nv_core.c`), so such an array must hold nothing else: where the compiler does not know a type it passes `nv_desc_word` (`Elaborator.WORD`), which reads as an int and is scanned. Rules for runtime code: allocate with `nv_alloc` (may hold references), `nv_alloc_atomic` (holds none: strings) or `nv_alloc_final` (has a finaliser: tasks, channels); never store an object's only reference in `malloc` memory, a C `static` or a thread-local, which are not scanned unless registered as a root; `free` is for `malloc` memory only, `nv_free` for the rest. While the world is stopped the collector must not call `malloc` or `free`. `NV_GC=stress` collects at every allocation: run the tests that way after touching the runtime. `NV_GC=off` and `NV_GC_STATS=1` also exist. The `rc` field of the object header is unused, and nothing counts references.
- **Array indexing is emitted inline** (`arrayElement` in `LlvmEmitter.kt`), with the layout of `NvArray` written into the emitter: change the struct and the emitter together. So are `push` where there is room and `pop` of an array that has an element (`arrayPush`, `arrayPop`), and `÷` and `%` on `int` (`inlineDivision`): each is a function the emitter writes into the module once (`helpers`) and marks `alwaysinline`, which calls the runtime for the rare case (growing, an empty array, zero). The word offsets of the runtime's objects that the compiler writes are the constants of `nir/Layout.kt`, which `RuntimeNamesTest` holds to `offsetof` in the C headers. An innermost counted loop that calls nothing is emitted twice (`Hoist.plan` in `backend/Hoist.kt`, tested by `HoistTest`, and `emitHoisted`): one test in front decides between a copy without bounds checks, which Clang can vectorise, and the original. A new NIR node must be added to `Hoist.plan`'s walk only if it cannot shorten or replace an array; unknown nodes rule the loop out. Loads and stores carry `!tbaa` tags (`tbaa` in the emitter): word *k* of any object is one kind, array elements another, and kinds never overlap. Code that reads or writes object memory any other way (a new inline primitive, say) must leave its accesses untagged.
- **Lambdas in place.** `xs.map(x → …)`, `filter`, `reduce`, `forEach`, `any`, `all` and `count` with a lambda written at the call are loops: `Elaborator.inPlace` (`ElabExpr.kt`) gives the body as a function from the values of its parameters to NIR, and the rows of `Builtins.kt` ask for it with `body(i)` and fall back to the closure and the runtime function when it is null (a function passed by name, a block body, a capture list, typed parameters, a lambda inside, and a body that leaves with `?? →` or `e?`, which in place would leave the function around it). `map` stores into an array of the final length (`nv_array_sized`), so its loop is one `Hoist.plan` accepts. A new method that takes a function should be built the same way.
- **Dynamic calls.** `XCallDyn` is `nv_method` (a search of the type's table by name) and a call through a word-ABI thunk. Where the receiver's static type is a class or interface that at most `DIRECT` (4) types of the module can be, the emitter first tests the object's type against each and calls its thunk directly, which Clang inlines (`implementers`); nil and any other type take the lookup.
- **Kernels.** `gpu` after a collection (`ParExpr.gpu`) is elaborated by `nir/ElabGpu.kt` into a `Kernel` (in `Program.kernels`: the body as NIR, its indices, what it captures) and a call of `nv_gpu_map` or `nv_gpu_reduce_f/_i` that passes the captures as an array of words. `backend/Kernels.kt` then writes each kernel once as text that is both Metal Shading Language and C: under `METAL_PRELUDE` it is the source for the device, a string in the descriptor, and under `C_PRELUDE` the *twin* that runs on the cores. A construct the translation has no case for is the error `gpu` (`no(…)`); never let one through. A struct of numbers is a C struct there, passed by value (`struct`, `field`, `same` in `Kernels.kt`): the program's `nv_new` is its zero and `nv_clone` the value itself, and a function that changes a struct it was given is refused, since outside a kernel its caller would see the change. The unit travels as the companion `kernel` at the top of the `.ll`, and `Toolchain.link` compiles it with `-ffp-contract=off` (the Metal source has the same pragma, which is why both give the same floats) and links `nv_platform_metal.m` and the Metal framework only when a module has kernels. `nv_gpu.c` chooses: the back end the descriptor names, else the twin; `NV_GPU=off` forces the twin. A kernel cannot panic: it ors a bit into `nv_err` (`NV_E_…`) and `failed` panics afterwards. `Buffer` (`TBuffer`, `NvBuffer`) is page-aligned memory outside the collector's heap (`nv_gc_external` counts it), wrapped by Metal without a copy; the pages of a collected Buffer are kept for the next of the same size. Every `gpu_` conformance program must print the same with `NV_GPU=off`; `GpuTest.both` runs each program both ways. ADR-007 is the design.
- **Walking a tree.** `parts(…)` in `parser/Walk.kt` (the syntax tree) and in `nir/Walk.kt` (the NIR) give the children of a node, by a `when` with no `else`: a new node fails to compile there until it is added, and `walk`, `anyNode` and `scan` are built on them. A question about what a body contains is asked with those, not with a new recursion.
- **JSON** is written and read by `nv.compiler.Json` (`Json.kt`): values are maps, lists, strings and numbers, `Json.obj { … }` builds one and `Json.string` is the one statement of how a string is escaped. The language server's handlers return values.
- **Editor tooling asks the elaborator.** `Compiler.analyze(source, path)` returns errors, the type of each expression, where each name is declared (and whether it names a function, a type or a variable) and the members of each type (`nir/Analysis.kt`). There is no second front end.
- **One editor service, two front ends.** `editor/LanguageService.kt` in the compiler answers what an editor asks (errors, hover, definition, references, completion, format, outline, `meanings`: the names to colour as types, functions and contextual words, `colours`: every stretch that has a colour, which is the lexer's pieces with the names by meaning, `typed`: the symbol for an ASCII operator just typed, `spellings`: the ASCII spellings that have a symbol, `runnables`: `fn main` and the `@test` functions, and `symbols`: the declarations of the files under some folders). `tools/LspServer.kt` is that service behind the Language Server Protocol and holds only the protocol; its semantic tokens are `colours`. The IntelliJ plugin (`ide/nv-intellij`) links the compiler and calls the same service in process; the Visual Studio Code extension (`ide/nv-vscode`) is a client of `nv lsp` and has no lexer; what it has of its own is `src/debugger.ts`, which builds with `-g` and passes the Debug Adapter Protocol to `lldb-dap`. The server gives run buttons (code lenses naming the commands `nordvest.run`, `nordvest.debug`, `nordvest.test`) only to a client whose `initializationOptions` say `runCommands: true`. A new editor feature goes in the service, with a test in `EditorSupportTest`, and then gets a thin adapter in each. Lines and columns count from 1 in the service; the LSP adapter subtracts.
- **Lexing for an editor.** `Lexer(source, tolerant = true)` never throws (errors go to `errors`), does not normalise, and ends an unfinished string at its line; `editor/Pieces.kt` adds white space and comments so that every character is in a `Piece`, and marks the pieces where scanning can restart (`Lexer.atRest`). `editor/Indentation.kt` says which lines open a block, for the Enter key. A new way for the lexer to fail must go through `problem(…)` and leave the lexer able to carry on. `EditorSupportTest` runs every conformance program, example and library module through it.
- **The VS Code extension's syntax files are generated.** `editor/VsCode.kt` writes `syntaxes/nordvest.tmLanguage.json` and `language-configuration.json` from `KEYWORDS`, `Symbols` and the word lists of `Indentation`; never edit them. After changing one of those tables run `./gradlew :tools:vscodeFiles` (`VsCodeFilesTest` fails until then, and holds the Enter rules to `Indentation.after` on every line of every program). The grammar's rules for strings, comments and `@c` blocks are in `VsCode.kt` by hand and describe the lexer a second time: after changing how the lexer reads those, run `npm test` in `ide/nv-vscode`, which compares the two through `nv lsp`.
- **Marks.** A contextual word is taken with `word()` in `Parser.kt`, a declared name with `declared(kind)`, and `parseNamedType` marks type names: `Parser.marks` is how an editor knows that this `requires` is a clause and that one a variable. A new contextual word needs `word()` at its site and its name in `CONTEXTUAL_WORDS`. A new annotation needs its name in `ANNOTATIONS` (`Parser.kt`), or it is the error `unknown-annotation`.
- **Symbols.** `lexer/Symbols.kt` is the one table of the language's symbols: the character, the token, the ASCII spelling, the names an editor accepts after a backslash. The lexer, the formatter (`sym`) and the plugin's symbol input read it.
- **C inside a program.** An `@c` or `@cpp` block becomes a C function, and `@include` a header line, in a companion C file that `backend/CCompanion.kt` writes as comment lines at the top of the `.ll` module; `Toolchain.link` extracts and compiles it. The lexer hands the block over raw (`C_SOURCE`).
- **Contracts and claims.** `nir/ElabContract.kt` holds them. `requires` checks are statements at the top of the function's NIR; `ensures` checks and class invariants are an `FnExit` on the `Fn`, which the emitter runs at every `SReturn`; `old(e)` is a local set between the two (`oldSink`). Loop invariants are checks before the loop and in the `step` of its `SWhile`; with `seen` or `rest` the `for` is rewritten over an array (`forWithInvariants`). An `example` clause or a top-level claim (`LawDecl`) becomes a function with a `Checked` as its `decl`, marked as a test and removed from the program unless `testMode`. An `@extern` declaration with clauses becomes a body that calls a twin holding the C symbol (`FnInfo.unchecked`). `Compiler.compile(release = true)` leaves all of it out: every check list is empty then, so the loops reach `Hoist.plan` unchanged. A `∀` statement is lowered by `claim` in `ElabStmt.kt`: a loop, or over `arbitrary<T>()` a call to `nv_claim` with a generator tree built by `generatorOf` and the condition as a closure. Generation, shrinking and caught panics are at the end of `nv_std.c`.
- **Purity, models and which clauses run.** `pure fn` reaches the tree as an annotation named `pure`, and `nir/Purity.kt` checks it after elaboration, over the NIR, so it sees what each call resolved to; a runtime function is pure unless `Runtime.effect` lists it. A top-level `let` array is a constant for a pure function, a *table*, when the whole program only reads it in place (`findShared` and `table` in `Purity.kt`, with the runtime functions that count as reading in `LOOKS` and `VALUES`): a new runtime function that reads an array without keeping or changing it goes into one of those sets. `model → T` in a class is a `ComputedPropertyDecl` with a `model` annotation; `Elaborator.clause` says which kind of clause is being elaborated, and `modelUse` refuses a read anywhere else. `checksOn(word)` in `ElabContract.kt` decides whether a clause runs: all of them in the program's files, only `requires` in a dependency (`<std>/…` or `.nv-packages/`), unless `--contracts all` or `none`. `--checked` sets `Program.checked`, and the emitter then uses the `with.overflow` intrinsics for `+ - *` and negation on `int`.
- **`nv prove`.** `Compiler.lean` runs the front end as for `nv test` with an `Analysis` that keeps expression types for every file, and `lean/LeanEmitter.kt` writes Lean from the syntax tree: one function at a time, callees first, and a construct with no model throws `NotProvable`, which leaves that function out with the reason. A class of the file that states a `model` is also written from its body (`classBody` and `method`): the fields as `structure C.Impl`, each pure method as a definition that returns the object beside its value, with `Impl` in the emitter's state saying which fields the method changes; a client of the class never sees it and still reasons from the contract. `tools/Prove.kt` builds the prelude (`resources/nv/lean/`) once per compiler build in the cache directory, runs `lake env lean`, and sorts Lean's messages by the lines of each item. The rules of the translation are in `tests/proofs/README.md`; change the prelude, the emitter and that list together, and run `LeanProofTest`.
- **Diagnostics.** The parser keeps the first error on each line and rewrites it when the tokens around it are another language's idiom (`reported` and `foreignIdiom` in `Parser.kt`). A file with syntax errors is still elaborated: `Compiler.front` passes the lines the parser reported on (`damaged`), the elaborator leaves statements on those lines out, and a name whose declaration failed is `poisoned`, so that using it raises `FOLLOWS_FROM_AN_ERROR`, which is never shown. New messages go in `DiagnosticsTest`.
- **Error codes.** Every `CompileError` has a `code`, a short name. `err(message, span)` gives none: `ErrorCodes.of` in `Diagnostics.kt` derives it from the message by a table of patterns, so a new kind of error needs a pattern there and an entry in `ErrorCodes.explanations` (text, a wrong program, the right one), which `ErrorCodeTest` compiles; `ErrorCodeCoverageTest` reads the messages where the elaborator raises them and fails when one more than before has no code. To carry more than a message, throw `ElabError` with `code`, `expected`/`found` or a `fix` (a `Suggestion`: spans and their replacement). A fix must be safe to apply without judgement; `ErrorCodeTest` applies them and compiles the result.
- **Outlines and doc comments.** `doc/Outline.kt` gives a file as declarations without bodies (`OutlineEntry`), from the syntax tree for structure and the source lines for the text. `nv outline`, `nv api`, `nv doc` and the lint `nv doc --check` (`Outline.lint`) all read it; the commands are in `tools/Api.kt`. A doc comment reaches the parser only as the first thing in a file: anywhere else the lexer keeps `/** … */` with the comments, and the outline finds it there by the line it ends on. `DocComment` holds the fixed shape (summary, paragraphs, then the fields `nil:` `Err:` `panics:` `aka:` `see:`). `OutlineTest` keeps every public declaration of the 22 library modules documented: a new library function needs a summary, and `nil:` or `Err:` if it can fail. The LSP's hover reads the same outline (`declarationAt`), and `Aka` in that file gives "did you mean" the names of `aka:` fields when nothing is close by spelling.
- **`nv example`.** `compiler/build.gradle.kts` packs `tests/conformance/` and `docs/status.md` into the JAR; `doc/Examples.kt` finds a program through the table rows of `docs/status.md` that name it in their right-hand column, so those tables are read by a tool: a row is one line, `| ok | feature<br>notes | `program` |`.
- **ASCII spellings.** `forall`, `exists`, `sum`, `product` (`quantifierWord` in `Parser.kt`) and `div` (`atDivWord`) are recognised by the parser where they can only be that; `!in` and `xor=` by the lexer. A new symbol needs a row in `Symbols` (which gives the lexer the character and the formatter both spellings) and its ASCII form recognised in the lexer or parser; `FormatterCommentTest` formats every conformance program and example to ASCII and reads it back.
- **The guide.** `nv guide` prints `compiler/src/main/resources/nv/guide.md`. Each `nv` block in it is a whole program followed by an `output` block, and `GuideTest` runs them. Change the guide when the language changes, and take the output from a run.
- **Panic traces.** Unless built with `--release`, each function links a frame `{ caller's frame, { name, file }, line }` into the thread-local `nv_trace_top` on entry, stores the line at each `SLine`, and unlinks before every `ret` (`beginTrace` and `endTrace` in `LlvmEmitter.kt`; `NvFrame` and `print_trace` in the runtime). Runtime code that leaves a function by `longjmp` must put `nv_trace_top` back, as `call_caught` does.
- **Debug information.** With `debugInfo`, the emitter gives each function a `DISubprogram`, each statement its line, and each named variable a `dbg.declare` on its slot (`debugVar` in `LlvmEmitter.kt`); `backend/DebugTypes.kt` describes the types. A reference type is a typedef, under its Nordvest name, of a pointer to a structure named `nv.<type>`: that prefix is what `nv/runtime/nv_lldb.py` recognises. The script reads strings from memory and calls `nv_debug_describe` in the stopped process for everything else. Lambdas have no source position and so no debug information. `DebuggerTest` runs lldb.
- **`testMode`** drops the user `main()` and emits a TAP runner over the `@test` functions. `nv test` uses it for files containing `@test`.
- **The CLI and LSP live in `tools/`**: `Main.kt` is `run(args): Int`, which finds the command; each command is a function from its arguments to an exit code in a file of its own (`Run.kt`, `Fmt.kt`, `Test.kt`, `Doc.kt`, `Pkg.kt`, `Api.kt`, `Prove.kt`), reads its options with `Args` (`Command.kt`: an option it does not name is refused) and ends early with `stop(message)`, never `exitProcess`, so `CommandLineTest` runs commands in process; `Build.kt` is source to IR to binary, with the cache. `LspServer.kt` (the protocol over `LanguageService`: diagnostics, hover, definition, references, completion, formatting, on-type formatting, quick fixes, code lenses, document and workspace symbols, semantic tokens; no rename).

### Adding a runtime-backed library function

1. Write the C function in the matching `nv_*.c`, with its prototype in `nv_runtime.h` if other files need it. Anything that needs the operating system goes through a new `nv_plat_…` function implemented in both platform files.
2. Declare it in `stdlib/std/<module>.nv`, marked `@since("<the version in resources/nv/version.txt>")`, with an `example` clause where the result is the same on every run (`./nv test --std <module>` runs them, and `LibraryExampleTest` keeps them passing). Declare it with `@extern(fn: "nv_…")` and a doc comment (a summary, and a `nil:` or `Err:` field if it returns `T?` or a `Result`; `./nv doc --check --std <module>` says what is missing), and wrap it in a class method where the module has a class.
3. A new module also needs its name in `STD_MODULES` (`nir/Elaborator.kt`).
4. Add a conformance program, and tests to `tests/unit/<Module>RuntimeTest.kt`.

## Tests

All compiler tests are in `tests/unit/`, one flat folder that Gradle is pointed at in `tests/build.gradle.kts`; the package is still `nv.tests` (JUnit 5, all passing). Extend `NvCompilerTestBase` and use `compileOk(src)` to get IR, `compileErrors(src)` to get messages, and `runProgramOrSkip(ir)` to link with Clang and capture stdout. Test behaviour, not the text of the IR; `runtimeDefines(name)` checks that the C runtime has a function.

- `tests/conformance/<area>_<feature>.nv` with `.expected`: one small program per feature, run by `tests/conformance/run.sh` (a script, also run in CI; all pass). `examples/run.sh` does the same for the examples that have an `.expected` file. This is the measure of progress. `CompileErrorTest` holds the programs that must be rejected. Add the conformance program before implementing or fixing a feature.

## Conventions

- **Name things after what they are, never after a phase.** `HashRuntime`, `StmtEmitter`, `RegexRuntimeTest`; not `Phase5Runtime`.
- **After any substantial feature** (language construct, stdlib module, codegen pass, annotation):
  1. Run `examples/run.sh` and confirm every example passes (`--record` rewrites the `.expected` files after an intended change).
  2. Update any example that uses or could demonstrate the feature.
  3. If an example fails because of an unrelated stub or missing feature, note it and leave it.
  4. Run `tests/conformance/run.sh` and update `docs/status.md`: the rows that changed and the counts at the top.
- **"Open findings" in `docs/roadmap.md` is work that waits, and is kept empty.** A finding that is not fixed at once goes there; before a step is called finished each one is fixed, becomes a decision record, or moves to the known limits of `docs/status.md` with the reason it stays.
- **A mistake you make while writing Nordvest is a finding.** When a program you wrote (an example, a test, a library function) fails to compile or runs wrongly because you guessed the language or the library wrong, fix the program, and then ask what would have stopped the next writer making the same mistake (ADR-006). Usually one of these, in the order they pay:
  1. The error did not say what to write instead: improve the message, add a recogniser for the habit (`foreignIdiom` in `Parser.kt`), a fix, or an `nv explain` entry (`Diagnostics.kt`), with a case in `DiagnosticsTest`.
  2. There was no error at all and the program did the wrong thing: that is the worst kind. Say so to the user; it may need a language decision (`docs/roadmap.md`, Open questions).
  3. The right name was not found: add it to the `aka:` field of the library declaration, or to the names of its row in `nir/Builtins.kt` (a built-in method is one row there: its names and how it is built, and completion, "did you mean" and `nv prove` read the same rows).
  4. The doc comment was missing what mattered (when it gives nil, what it panics on): fix the comment, and `nv doc --check` if the gap is a kind the lint could catch.
  5. `nv guide` was silent or misleading on the point: add it to the table of differences at its top, with a program that `GuideTest` runs.

  Make the change when it is small and plainly right; otherwise mention the mistake and the proposed change at the end of the task. Do not let it pass unremarked: you are the kind of writer these tools are for, so each mistake is a free test of them.
- A feature is done when its conformance program prints the right output. Parsing and type-checking alone is not done.
- **The Nordvest code in `README.md` is pictures**, since GitHub cannot colour the language: each is `docs/readme/<name>.svg`, drawn by `tools/CodePictures.kt` from `docs/readme/<name>.nv` with the editor service's colours, every character a shape. Change the `.nv` file and run `./gradlew :tools:readmePictures` (it reads JetBrains Mono and STIX Two Math from where IntelliJ IDEA and macOS keep them; `-PcodeFont=` and `-PmathsFont=` name others); `CodePicturesTest` fails while a picture is stale. What a program printed stays a plain block.
- If codegen cannot compile a construct, emit a compile error. Never emit a placeholder that runs.
- Keep platform-specific code out of the compiler, and in the runtime inside the platform layer only (`docs/runtime.md`, Portability).
- Keep `README.md`, `docs/` and this file in step with `docs/status.md` and `docs/roadmap.md` when a piece of the roadmap is finished. The counts of passing tests are written in `docs/status.md` only. A program shown in `README.md` or `docs/` must have been run, and its output taken from the run.

## Known limitations

`docs/status.md` has the full list, under each feature and in its known limits. The ones most likely to bite when writing examples or tests:

| Limitation | Workaround |
|---|---|
| `{` in a string always starts interpolation; `{}` and `{3}` do not parse as text | `\{`, or a raw string `r"…"` (always for regular expressions) |
| `@asm` instructions must be quoted strings; operands are `{name}`, the result `{ret}` | See `examples/fast_math.nv` |
| A spawned block cannot capture a `var` | `spawn [copy name]`, or pass the value to a function: `spawn f(name)` |
| `fn f() → T → expr` on one line does not parse | Put the body on the next line |
| A generic class cannot have a `static fn` | A top-level function |
| Associated types in interfaces (`type Item`) parse, and a signature that names one does not compile | A type parameter on the interface |
| Several forms of `docs/language.md` are marked "Designed, not built" (variadics, chained `if let`, `let` in a pattern, constrained extensions) | `docs/roadmap.md` lists them |
| `yield` inside a lambda (`xs.forEach(x → yield x)`) is an error | A `for` loop in the function that is the sequence |
| A function that yields takes no `requires` or `ensures` | A checked function that returns the sequence of a private one (`File.chunks` in `std.io`) |
| A filter does not end an endless sequence (`for n in naturals() if n < 9` never returns) | `take`, `takeWhile` |
| A SIMD vector cannot go into an array, field or closure | `.store(array, i)` or `.toArray()` |
| An `@c` block takes only `int`, `float`, `bool`, `char`, `str`, `ptr<T>`, `[int]` and `[float]` variables | Pass the parts of anything else as separate variables |
| Memory from `malloc` (through `@extern` or in an `@c` block) is not scanned by the collector | Keep a Nordvest variable pointing at any object C code still uses |
| The planned library modules (`docs/roadmap.md`: toml, net, sql, …) are compile errors | — |
| A `gpu` expression reads no array, string or object of a class, and calls no recursive or generic function | `Buffer.from(xs)`; numbers, bools, `f64x4` and structs of numbers only |
| A string ends on its line | `\n`, or a raw string `r"""…"""` for several lines |
| A field of a struct that a call or a map gave cannot be assigned (`struct-copy`) | `var p = m[k]!`, change `p`, `m[k] = p` |
| `xs[i].x = v` on an array of structs makes a new box each time | Take the struct out, change its fields, store it back |

`e` and `π` are constants, but a variable, a field (in the methods of its type) or a global named `e` hides the constant. `xor` is reserved. `static`, `override`, `get` and `set` are words only where the grammar needs them, and `from`, `after` and `default` only in the arms of a `select`.

## Language reference

Points that are easy to get wrong:

- `→` and `->` are interchangeable. `→ expr` as a statement is a return.
- `^` is exponentiation and binds tighter than unary minus, as in mathematics: `-x^2` is `-(x^2)`. XOR is `⊕` or `xor`. Integer division is `÷`. `//` is **always** a comment.
- There is no ternary operator. Use `if cond then a else b`. `?` means only nullable type (`T?`) or Result propagation (`expr?`).
- Ranges follow interval notation: `[a, b]` closed, `[a, b[` half-open, `]a, b[` open. Where something is iterated (`for`, `∈`, comprehensions) `[a, b]` is the closed range; elsewhere it is a two-element array. `xs[i, j]` and `s[i, j]` are closed slices.
- `struct` is a value type copied on assignment, and on being taken out of an array, a field or a map: `let c = xs[0]` is a copy, while `xs[0].x = 1.0` and `xs[0].grow(2.0)` change the element. A subclass names its superclass without arguments (`class Square(w: float, h: float) : Rect`). `class` is a reference type. `record` is an immutable reference type with generated `==` and hash. All are garbage-collected; nothing runs when an object is reclaimed, so resources are released with `defer`.
- Primary constructors go on the declaration line. Fields in the body are written with `let` or `var` and are per-instance initialisers, not constructor arguments; an `init` block in the body runs after them.
- `fn name → T` with no parameter list is a computed property. `fn [](…)` and `fn []=(…)` define subscripts. `static fn` belongs to the type: `Type.name(…)`.
- Visibility: `pub` (exported), `pub(pkg)` (the files of one package, or of one directory where there is no `nv.pkg`), default (file-private). It applies to functions, types, fields and methods, so a library type needs `pub` on what other files touch.
- `override fn` is required to replace a superclass method and is an error when it replaces nothing. A function with a return type must return on every path. `x!` on a value that cannot be nil is an error.
- Map type is `[K: V]`, literal `["a": 1]`, empty `[:]`.
- `fn f() throws E → T` is sugar for `→ Result<T, E>`; both work with `?`.
- `gpu` after the collection of a comprehension or of `∑ ∏ ∀ ∃` (where `par` may stand) makes the expression a kernel; the collection is an interval, a `float` inside has 32 bits, and the result of a comprehension is a `Buffer<f32 | i32 | f32x4>`. There is no `@gpu`.
- Concurrency: functions are not split into sync and async kinds, and waiting calls block their task. Use `par` after the collection of a quantifier, comprehension or `for` (`∑ x ∈ xs par: f(x)`), `spawn f()` returning `Task<T>` with `.wait()`, a `parallel` block that joins everything spawned inside it, and channels with `select` (`v from ch:`, `after 50ms:`, `default:`). `ch.receive()` gives `T?`, nil once the channel is closed and empty. `async`, `await` and `go` are not syntax.
- Closures capture by reference. `[name] x → expr` snapshots by value; `spawn [copy name]` is required to capture a `var` in a spawned block. `spawn f(x)` snapshots the variables in its arguments by itself.
- `is` smart-casts in the then-branch. `as?` gives `T?`. `as!` panics on failure.
- `unsafe` followed by an indented block is required to read, write or offset a `ptr<T>`; casts are `p as! ptr<int>`. `@c` and `@cpp` followed by an indented block hold C or C++ that sees the variables it names; `@include("x.h")` compiles a header in. SIMD vectors (`f64x4`, `i64x2`, …) need no `unsafe`.
- Annotations: `@derive(Show, Eq, Compare, Hash, Copy)` or `@derive(All)`, where `.copy(field: v)` needs `Copy`; `@builder` generates `Type.build` with an indented field block; `@newtype struct T(U)` with `.value`; `@lazy let/var` on body fields only; `class C : I by expr` for delegation; `@config("prefix")` generates `T.configLoad() → Result<T, str>` from environment variables, with `@env("VAR", sensitive: true)` on fields (both are to move from the compiler into `std.config`, `docs/roadmap.md`); `@if(platform == "linux")` / `@else`, each followed by an indented group of declarations, for conditional compilation; `@test` marks test functions.
- `pure fn` has no effect outside what it is given (no I/O, changing globals, tasks, `unsafe`, or calls to functions not declared `pure`); it may change what it made or was passed. It may read a top-level `let` of a number or a string, and of an array that the program only ever reads in place (`T[i]`, `T.length`, `x ∈ T`, `for x in T`): pass such an array to a function or put it in a `var` and it is no longer a constant. `model → T` followed by an indented body, in a class, says what an object is for its contracts, and only clauses other than `requires` may read it. In a library, write `ensures model == …` and `ensures result == …` on each method: that is what `nv prove` reasons with. Make the methods `pure`, and state what the fields must satisfy as a class `invariant`: `nv prove` on the library's file then proves each body against the model (`nv prove stdlib/std/collections.nv` and `stdlib/std/bytes.nv` must stay without an unproved line).
- `+ - *` on `int` wrap; `a.wrappingAdd(b)` says so, `a.checkedAdd(b)` gives `int?`; `--checked` makes the plain operators panic.
- Contracts: `requires cond`, `ensures cond` and `example cond` lines open a function body, with `result` for the value returned and `old(e)` for what `e` was on entry; a declaration without a body takes them as an indented block. `invariant cond` and `decreases e` open a loop body (`seen` and `rest` in a `for` invariant; `old(e)` there and in an `assert` is what `e` was when the function was entered); `invariant cond` in a class body holds after construction and every `pub` method, setter and `[]=`; `requires cond` in a class, struct or record body is the constructor's precondition, checked before the object exists, so over its parameters only; a computed property, a setter and a subscript take clauses at the top of their bodies as a method does; `assert cond` is a statement. Checked at run time, dropped by `nv build --release`; examples run under `nv test` only. All the words are contextual.
- There is no `try` / `catch` / `finally` (the words are reserved and are the error `no-try-catch`): `match` on the `Result`, or `?`. `throw e` is `Err(e)` and needs a function that is declared `throws` or returns a `Result`.
- A `Result` that is dropped is a compile error; `_ = f()` discards one on purpose. `todo()` has whatever type its place needs and panics if reached; `nv check` lists each with that type.
- Every symbol has an ASCII spelling that `nv fmt` turns into the symbol: `forall x in xs: p`, `exists`, `sum`, `product`, `div`, `!in`, `==>`, `|>`, `?|>`, `xor`, `math.pi`, `math.inf`. The quantifier words and `div` are names anywhere else.
- After `in`, `["a", "b"]` (elements written as strings, floats, tuples, arrays) is the array; `[a, b]` with two names is the interval.
- `x ∈ xs` / `x ∉ xs` (`in`, `!in`) are conditions; after `∈`, `[a, b]` is the interval for a number or char. `p ⇒ q` (`==>`) binds looser than `∨`.
- `÷` rounds down and `%` truncates, so they disagree for operands of different sign; `/` on two ints gives a float.
- A `∀ x ∈ xs: p` statement is a claim and panics with a counterexample; at the top level of a file it is a law that `nv test` runs; as the last line of a function declared `→ bool` it is the value. `arbitrary<T>()` (compiler builtin, `count:` optional) gives values to claim over, and the counterexample is shrunk. `panicMessage(() → f())` and `assertPanics` in `std.test` catch a panic.
- A missing value is dealt with where it is taken, not in an `if` around the rest: `x ?? → v` (also `return`, `break`, `continue`, `throw e`, and on a `Result`), `a ?▷ f(_)` (nil passes by; binds as `??`), `if let`, `?.`. In a `match`, a binding arm after `nil:` has the value, and arms of a value and `nil` make a `T?`. Prefer `T?` to a sentinel such as -1: `int?`, `float?` and `bool?` from a function of the program cost no allocation when taken apart at once.
- Sequences: a function `→ Sequence<T>` with `yield` gives elements as they are asked for; `xs.lazy()` is an array as one. `map`, `flatMap`, `filter`, `take`, `drop`, `takeWhile`, `dropWhile`, `zip`, `enumerate`, `chunked` are lazy; `toArray`, `forEach`, `reduce`, `find`, `any`, `all`, `count`, `first`, `next` and `for` ask. Used once. A class with `next() → T?` works in a `for`. The innermost loop of numeric code stays a `for` over an interval.
- Building collections: `[k: v for x in xs if c]` is a map; each `for` of a comprehension may have its own `if`; `for x in xs if c` filters a loop; `(a, b) → …` takes a tuple apart in a lambda; `(a, b) = (b, a)` assigns both. Arrays have `pushAll`, `chunked`, `groupBy`, `minBy`, `maxBy`; maps `setAll`, `copy`, `mapValues`. A method named without its brackets in a string or a `print` is the error `method-not-called`.
- Also in the language: `▷` (`|>`) with `_` as the hole, `defer`, labelled loops (`@outer for …`, `break @outer`), `weak var` / `unowned let` (accepted, ordinary references), raw strings `r"…"` and `r"""…"""`. Several values in one `match` arm are joined by `|` (`1 | 2 | 3:`), not by commas.

```
let x = 42                         // immutable, inferred
var y: int = 0                     // mutable

fn square(x: float) → float
    → x * x

let abs = x → if x < 0.0 then -x else x
[1, 2, 3].map(x → x * 2)

fn find(id: int) → User?
let name = user?.name ?? "Guest"

match value
    0:       → "zero"
    [1, 9]:  → "small"
    _:       → "other"

sealed class Shape
    Circle(radius: float)
    Rect(w: float, h: float)

if shape is Circle
    print(shape.radius)            // shape is Circle here

struct Vec2(x: float, y: float)
record Point(x: float, y: float)

fn compute(s: str) → Result<float>
    let n = s.toInt() ?? → Err("not a number: {s}")
    let root = sqrtOf(n)?          // propagates Err
    → Ok(root)

fn width(fields: [str]) → int
    → fields.get(2) ?▷ _.toInt() ?? 80          // nil passes by the step

fn evens() → Sequence<int>                       // made as they are asked for
    var n = 0
    while true
        yield n
        n += 2
let firstBig = evens().map(n → n * n).find(n → n > 50) ?? 0

let lengths = [w: w.length for w in words if w ≠ ""]
for (i, w) in words.enumerate() if w.length > 3
    print("{i} {w}")

let scores: [str: int] = ["Alice": 95, "Bob": 87]
let half = n ÷ 2

→ ∀ x ∈ values: x > 0.0
→ ∑ x ∈ values: x^2

module myapp.geometry
import std.math
pub class Vector2D(pub x: float, pub y: float)

@derive(All)
struct P(x: float, y: float)
let p2 = p1.copy(y: 9.0)

@builder
class Request(url: str, method: str = "GET")
let req = Request.build
    url    = "https://example.com"
    method = "POST"

@newtype struct UserId(int)
let raw: int = UserId(42).value

class LoggingList<T>(inner: MutableList<T>) : MutableList<T> by inner
    override fn add(item: T) → bool
        log("add {item}")
        → inner.add(item)

@config("database")
struct DatabaseConfig(
    @env("DATABASE_URL")
    url: str,                              // required: no default
    @env("DB_PASSWORD", sensitive: true)
    password: str? = nil
)
```
