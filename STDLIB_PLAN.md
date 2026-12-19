# stdlib Redesign: Class-based Standard Library

## Motivation

The current stdlib is a flat set of `@extern` free-function declarations — `fileOpenRead(path)`, `fileReadLine(handle)`, etc. File, regex, and time handles are all typed as `str`, which is type-unsafe. There are no classes, no encapsulation, and the public API exposes C-level plumbing directly to users.

The goal is to redesign the stdlib to expose proper Nordvest classes (`File`, `Path`, `Regex`, `Match`, `Instant`, `Duration`, etc.) where `@extern` primitives become private implementation details. This makes the stdlib a first-class showcase of the language, mirrors how Java/Kotlin stdlibs work, and gives users a safe, composable API.

---

## Pros and Cons

### Pros
- **Type safety**: `File` instead of `str` as an opaque handle; `Regex` instead of `str`. Misuse caught at compile time.
- **Idiomatic**: Class-based APIs are what Nordvest users expect from the language spec.
- **Encapsulation**: `@extern` becomes an implementation detail, not the public face of the stdlib.
- **Composability**: `file.readLine()` chains naturally; free functions do not.
- **Showcase**: The stdlib should demonstrate how to write good Nordvest code.
- **Rich domain types**: `Duration`, `Instant`, `Path`, `Match` — meaningful types instead of raw `int`/`str`.
- **Discoverability**: Methods live on the type — IDE autocomplete surfaces them automatically.

### Cons / Challenges
- **Compiler readiness**: Generic class codegen is Phase 2. `List<T>`, `Map<K,V>`, `Set<T>` must be deferred.
- **`self.field` limitation**: Class methods in Phase 1 must use bare field names (not `self.x`) — confirmed in `examples/value_types.nv`. All Phase 1 stdlib code must follow this.
- **`static fn` not yet in the language**: Factory methods like `File.open()` require `static fn` support to be added to the parser, type-checker, and codegen.
- **Build pipeline complexity**: Pre-compiled stdlib `.ll` files require `llvm-link` and a `nv build-stdlib` step, which is Phase 7 work.
- **Not all modules need classes**: `std.math`, `std.hash`, `std.fmt`, `std.rand` are genuinely functional — forcing classes on them would be wrong.

---

## Compiler Prerequisites

### A. Add `static fn` to class declarations

`static fn` does not exist in the language today (not in spec, not in parser). It is needed for `File.open(path)`, `Path.of(s)`, `Instant.now()`, `Regex.compile(pattern)`.

**Changes needed:**
- **Parser**: Accept `static fn name(...)` inside class/struct/record bodies. `self` is not in scope.
- **AST**: `FunctionDecl` gets an `isStatic: Boolean` flag.
- **Type-checker**: Static methods resolve on the type, not an instance. `TypeName.method(args)` is a valid call form.
- **Codegen**: Emit static methods as module-level LLVM IR functions named `@TypeName_methodName`. A call `File.open(p)` compiles to a direct call to `@File_open`.

---

## Build Pipeline Changes (Phase 7)

### B. Pre-compiled stdlib `.ll` bundles

**Current**: `LlvmIrEmitter` emits all stdlib runtime IR inline into every user program.

**New**:
1. Each `stdlib/std/*.nv` file is compiled to `stdlib/std/*.ll` using `nv build-stdlib`.
2. The low-level runtime LLVM IR (currently inlined by the per-module Kotlin emitters) moves to `stdlib/runtime/*.ll` — one file per module (e.g. `runtime/io.ll`, `runtime/fs.ll`).
3. `nv run foo.nv` / `nv build foo.nv`:
   - Compile `foo.nv` → `foo.ll` (no inline stdlib emission)
   - Determine which stdlib modules are imported
   - `llvm-link foo.ll stdlib/std/io.ll stdlib/runtime/io.ll ... → linked.ll`
   - `clang linked.ll -o binary`

**New `nv` subcommand**: `nv build-stdlib` — compiles all `stdlib/std/*.nv` to `.ll`.

**Directory layout after refactor:**
```
stdlib/
  std/       ← Nordvest source (.nv) and compiled output (.ll)
  runtime/   ← Raw LLVM IR runtime functions (moved from inline Kotlin emitters)
```

---

## Module-by-Module Redesign

### Design principles
- `@extern` functions are `private` — never part of the public API.
- Classes expose the idiomatic interface; `@extern` calls happen inside method bodies.
- Modules that are pure computations (no handles, no mutable state) stay as free functions.
- Generic collections deferred to Phase 2.
- Phase 1 codegen constraint: use bare field names in method bodies, not `self.field`.

---

### std.io — `File` class

```
module std.io

sealed class IOError
    NotFound(path: str)
    PermissionDenied(path: str)
    InvalidInput(msg: str)
    BrokenPipe(msg: str)
    Other(msg: str)

// Private @extern bindings — not exported
@extern(fn: "nv_file_open_read")    private fn _fileOpenRead(p: str) → str?
@extern(fn: "nv_file_open_write")   private fn _fileOpenWrite(p: str) → str?
@extern(fn: "nv_file_open_append")  private fn _fileOpenAppend(p: str) → str?
@extern(fn: "nv_file_close")        private fn _fileClose(h: str)
@extern(fn: "nv_file_write")        private fn _fileWrite(h: str, s: str)
@extern(fn: "nv_file_read_line")    private fn _fileReadLine(h: str) → str?
@extern(fn: "nv_file_read_all")     private fn _fileReadAll(h: str) → str
@extern(fn: "nv_file_exists")       private fn _fileExists(p: str) → bool

pub class File(handle: str)
    pub static fn open(path: str) → File?
        let h = _fileOpenRead(path)
        if let h2 = h
            → File(h2)
        → nil

    pub static fn create(path: str) → File?
        let h = _fileOpenWrite(path)
        if let h2 = h
            → File(h2)
        → nil

    pub static fn append(path: str) → File?
        let h = _fileOpenAppend(path)
        if let h2 = h
            → File(h2)
        → nil

    pub fn readLine() → str?
        → _fileReadLine(handle)

    pub fn readAll() → str
        → _fileReadAll(handle)

    pub fn write(s: str)
        _fileWrite(handle, s)

    pub fn writeln(s: str)
        _fileWrite(handle, s + "\n")

    pub fn close()
        _fileClose(handle)

// Module-level convenience (thin public wrappers; kept for ergonomics)
pub fn print(value: str)         // backed by nv_print
pub fn println(value: str)       // backed by nv_println
pub fn eprintln(value: str)      // backed by nv_eprintln
pub fn readLine() → str?         // stdin
pub fn readAll() → str           // stdin
pub fn readText(path: str) → str?
    let f = File.open(path)
    if let file = f
        let c = file.readAll()
        file.close()
        → c
    → nil
pub fn writeText(path: str, content: str) → bool
pub fn fileExists(path: str) → bool
    → _fileExists(path)
```

---

### std.fs — `Path` class

```
module std.fs

// Private @extern bindings
@extern(fn: "nv_fs_exists")      private fn _exists(p: str) → bool
@extern(fn: "nv_fs_is_file")     private fn _isFile(p: str) → bool
@extern(fn: "nv_fs_is_dir")      private fn _isDir(p: str) → bool
@extern(fn: "nv_fs_mkdir")       private fn _mkdir(p: str) → int
@extern(fn: "nv_fs_rm")          private fn _rm(p: str) → int
@extern(fn: "nv_fs_rename")      private fn _rename(s: str, d: str) → int
@extern(fn: "nv_fs_read_text")   private fn _readText(p: str) → str?
@extern(fn: "nv_fs_write_text")  private fn _writeText(p: str, t: str)
@extern(fn: "nv_fs_append_text") private fn _appendText(p: str, t: str)
@extern(fn: "nv_fs_join_path")   private fn _joinPath(b: str, p: str) → str
@extern(fn: "nv_fs_parent_dir")  private fn _parentDir(p: str) → str
@extern(fn: "nv_fs_file_name")   private fn _fileName(p: str) → str
@extern(fn: "nv_fs_file_ext")    private fn _fileExt(p: str) → str
@extern(fn: "nv_fs_cwd")         private fn _cwd() → str

pub class Path(value: str)
    pub static fn of(s: str) → Path    → Path(s)
    pub static fn cwd() → Path         → Path(_cwd())

    pub fn exists() → bool             → _exists(value)
    pub fn isFile() → bool             → _isFile(value)
    pub fn isDir() → bool              → _isDir(value)
    pub fn readText() → str?           → _readText(value)
    pub fn writeText(content: str)     _writeText(value, content)
    pub fn appendText(content: str)    _appendText(value, content)
    pub fn mkdir() → bool              → _mkdir(value) == 0
    pub fn delete() → bool             → _rm(value) == 0
    pub fn rename(to: Path) → bool     → _rename(value, to.value) == 0
    pub fn join(part: str) → Path      → Path(_joinPath(value, part))
    pub fn parent() → Path             → Path(_parentDir(value))
    pub fn name() → str                → _fileName(value)
    pub fn ext() → str                 → _fileExt(value)
    pub fn str() → str                 → value
```

---

### std.time — `Instant` and `Duration`

```
module std.time

@extern(fn: "nv_time_now_ms")       private fn _nowMs() → int
@extern(fn: "nv_time_monotonic_ns") private fn _monotonicNs() → int
@extern(fn: "nv_time_sleep_ms")     private fn _sleepMs(ms: int)

pub struct Duration(ms: int)
    pub static fn seconds(n: float) → Duration
        → Duration((n * 1000.0) as int)
    pub static fn millis(n: int) → Duration
        → Duration(n)
    pub fn toMs() → int        → ms
    pub fn toSeconds() → float → ms / 1000.0
    pub fn +(other: Duration) → Duration   → Duration(ms + other.ms)

pub struct Instant(epochMs: int)
    pub static fn now() → Instant    → Instant(_nowMs())
    pub fn elapsed() → Duration      → Duration(_nowMs() - epochMs)
    pub fn +(d: Duration) → Instant  → Instant(epochMs + d.toMs())
    pub fn toMs() → int              → epochMs

pub fn sleep(d: Duration)
    _sleepMs(d.toMs())

pub fn monotonicNs() → int    → _monotonicNs()   // kept for benchmarking
```

Note: `struct` method bodies also use bare field names (not `self.ms`), consistent with Phase 1 constraint.

---

### std.regex — `Regex` and `Match`

```
module std.regex

@extern(fn: "nv_regex_compile")     private fn _compile(p: str) → Result<str>
@extern(fn: "nv_regex_free")        private fn _free(h: str)
@extern(fn: "nv_regex_matches")     private fn _matches(h: str, s: str) → bool
@extern(fn: "nv_regex_contains")    private fn _contains(h: str, s: str) → bool
@extern(fn: "nv_regex_find")        private fn _find(h: str, s: str) → str?
@extern(fn: "nv_regex_find_all")    private fn _findAll(h: str, s: str) → [str]
@extern(fn: "nv_regex_replace")     private fn _replace(h: str, s: str, r: str) → str
@extern(fn: "nv_regex_replace_all") private fn _replaceAll(h: str, s: str, r: str) → str
@extern(fn: "nv_regex_split")       private fn _split(h: str, s: str) → [str]
@extern(fn: "nv_match_value")       private fn _matchValue(m: str) → str
@extern(fn: "nv_match_start")       private fn _matchStart(m: str) → int
@extern(fn: "nv_match_end")         private fn _matchEnd(m: str) → int
@extern(fn: "nv_match_group_idx")   private fn _matchGroup(m: str, i: int) → str?
@extern(fn: "nv_match_group_name")  private fn _matchGroupNamed(m: str, n: str) → str?

pub class Regex(handle: str)
    pub static fn compile(pattern: str) → Result<Regex>
        let h = _compile(pattern)?
        → Ok(Regex(h))

    pub fn matches(s: str) → bool        → _matches(handle, s)
    pub fn contains(s: str) → bool       → _contains(handle, s)
    pub fn replace(s: str, repl: str) → str     → _replace(handle, s, repl)
    pub fn replaceAll(s: str, repl: str) → str   → _replaceAll(handle, s, repl)
    pub fn split(s: str) → [str]         → _split(handle, s)
    pub fn free()                         _free(handle)

    pub fn find(s: str) → Match?
        let m = _find(handle, s)
        if let h = m
            → Match(h)
        → nil

    pub fn findAll(s: str) → [Match]
        // Phase 2: map _findAll result [str] to [Match]
        → []

pub class Match(handle: str)
    pub fn value() → str             → _matchValue(handle)
    pub fn start() → int             → _matchStart(handle)
    pub fn end()   → int             → _matchEnd(handle)
    pub fn group(idx: int) → str?    → _matchGroup(handle, idx)
    pub fn groupNamed(name: str) → str?  → _matchGroupNamed(handle, name)
```

---

### std.json — `Json` wrapper class

```
module std.json

@extern(fn: "nv_json_parse")        private fn _parse(s: str) → Result<str>
@extern(fn: "nv_json_is_null")      private fn _isNull(v: str) → bool
@extern(fn: "nv_json_get_field")    private fn _getField(o: str, k: str) → str?
@extern(fn: "nv_json_get_index")    private fn _getIndex(a: str, i: int) → str?
@extern(fn: "nv_json_array_len")    private fn _arrayLen(a: str) → int
@extern(fn: "nv_json_as_str")       private fn _asStr(v: str) → str?
@extern(fn: "nv_json_as_int")       private fn _asInt(v: str) → int?
@extern(fn: "nv_json_as_bool")      private fn _asBool(v: str) → bool?

pub class Json(raw: str)
    pub static fn parse(s: str) → Result<Json>
        let r = _parse(s)?
        → Ok(Json(r))

    pub fn isNull() → bool        → _isNull(raw)
    pub fn len() → int            → _arrayLen(raw)
    pub fn asStr() → str?         → _asStr(raw)
    pub fn asInt() → int?         → _asInt(raw)
    pub fn asBool() → bool?       → _asBool(raw)
    pub fn raw() → str            → raw

    pub fn get(key: str) → Json?
        let f = _getField(raw, key)
        if let v = f
            → Json(v)
        → nil

    pub fn at(idx: int) → Json?
        let f = _getIndex(raw, idx)
        if let v = f
            → Json(v)
        → nil
```

Note: A proper `sealed class JsonValue` (Null | Bool | Number | Text | Array | Object) requires generic arrays of JsonValue — deferred to Phase 2.

---

### std.log — `Logger` class + module-level convenience

```
module std.log

@extern(fn: "nv_log_debug")           private fn _debug(msg: str)
@extern(fn: "nv_log_info")            private fn _info(msg: str)
@extern(fn: "nv_log_warn")            private fn _warn(msg: str)
@extern(fn: "nv_log_error")           private fn _error(msg: str)
@extern(fn: "nv_log_fatal")           private fn _fatal(msg: str)
@extern(fn: "nv_log_set_level")       private fn _setLevel(l: str)
@extern(fn: "nv_log_flush")           private fn _flush()

pub class Logger(var level: str = "info")
    pub fn debug(msg: str)    _debug(msg)
    pub fn info(msg: str)     _info(msg)
    pub fn warn(msg: str)     _warn(msg)
    pub fn error(msg: str)    _error(msg)
    pub fn fatal(msg: str)    _fatal(msg)
    pub fn setLevel(l: str)   _setLevel(l)
    pub fn flush()            _flush()

    pub static fn default() → Logger
        → Logger()

// Module-level convenience (unchanged public API for simple scripts)
pub fn debug(msg: str)    _debug(msg)
pub fn info(msg: str)     _info(msg)
pub fn warn(msg: str)     _warn(msg)
pub fn error(msg: str)    _error(msg)
pub fn fatal(msg: str)    _fatal(msg)
pub fn setLevel(level: str)   _setLevel(level)
pub fn flush()            _flush()
```

---

### std.process — `Env` class + module-level free functions

```
module std.process

@extern(fn: "nv_process_getenv")  private fn _getenv(n: str) → str?
@extern(fn: "nv_process_setenv")  private fn _setenv(n: str, v: str)
@extern(fn: "nv_process_exit")    private fn _exit(code: int)
@extern(fn: "nv_process_pid")     private fn _pid() → int
@extern(fn: "nv_process_cwd")     private fn _cwd() → str
@extern(fn: "nv_process_chdir")   private fn _chdir(p: str) → int
@extern(fn: "nv_process_capture") private fn _capture(cmd: str) → str

pub class Env
    pub static fn get(name: str) → str?        → _getenv(name)
    pub static fn set(name: str, value: str)    _setenv(name, value)
    pub static fn require(name: str) → str
        let v = _getenv(name)
        if let val = v
            → val
        → ""    // Phase 2: throw / fatal

// Module-level convenience — kept for simple scripts
pub fn exit(code: int)              _exit(code)
pub fn pid() → int                  → _pid()
pub fn cwd() → str                  → _cwd()
pub fn chdir(path: str) → int       → _chdir(path)
pub fn capture(cmd: str) → str      → _capture(cmd)
```

---

### Modules that stay function-oriented (no class redesign)

| Module | Reason |
|--------|--------|
| `std.math` | Pure math — sin, cos, sqrt, etc. No state. |
| `std.hash` | Pure hash functions. fnv1a, sha256, etc. No state. |
| `std.rand` | Global RNG state is fine; `Rng` class is optional Phase 2 enhancement |
| `std.fmt` | Pure formatting utilities — formatInt, padLeft, etc. |
| `std.string` | `str` is a primitive; can't have instances. `StringBuilder` is Phase 2. |
| `std.iter` | Higher-order ops require generic closures. Deferred to Phase 2. |
| `std.test` | TAP test runner — procedural by design. |

---

### std.collections — deferred to Phase 2

Generic class codegen (monomorphization) is not yet supported (`generics.nv` confirms this). `std.collections` stays as-is until Phase 2. The current typed free-function variants (`listAppendInt`, `mapGet`, etc.) remain the working API.

**Phase 2 target API:**
```
pub class List<T>
    fn add(item: T)
    fn get(i: int) → T
    fn size() → int
    fn contains(item: T) → bool   // requires Eq constraint
    fn map<U>(f: (T) → U) → List<U>
    fn filter(f: (T) → bool) → List<T>
    fn fold<U>(init: U, f: (U, T) → U) → U

pub class Map<K, V>
    fn put(key: K, value: V)
    fn get(key: K) → V?
    fn contains(key: K) → bool
    fn remove(key: K)
    fn keys() → List<K>

pub class Set<T>
    fn add(item: T) → bool
    fn contains(item: T) → bool
    fn remove(item: T) → bool
    fn size() → int
```

---

## Migration Strategy

| Category | Action |
|----------|--------|
| `@extern` in io/fs/regex/time/json/log/process | Demote to `private`. Kept internally. |
| Old free-function names (`fileOpenRead`, `fileReadLine`, etc.) | Remove — they were internal plumbing, not user API |
| `std.io` print/println/readLine | Keep as public free functions |
| `std.log` debug/info/warn/error/fatal | Keep as module-level convenience alongside `Logger` |
| `std.process` exit/pid/cwd | Keep as free functions; `Env` is additive |
| All `examples/*.nv` | Recompile and update after each module redesign |

---

## Implementation Order

1. **Add `static fn`** — parser, type-checker, codegen (prerequisite for all factory methods)
2. **Restructure `stdlib/runtime/`** — move inline-emitted Kotlin LLVM IR to static `.ll` files
3. **Implement `nv build-stdlib`** — compile `stdlib/std/*.nv` → `.ll`
4. **Update linker in `nv run`/`nv build`** — `llvm-link` with stdlib and runtime `.ll` files
5. **Redesign in order**: `std.time` → `std.fs` → `std.io` → `std.regex` → `std.json` → `std.log` → `std.process`
6. **Update examples** after each module
7. **Phase 2 follow-up**: `std.collections` (`List<T>`, `Map<K,V>`, `Set<T>`), `std.string` (`StringBuilder`), `std.iter` (generic sequences)

---

## Verification

- `nv build-stdlib` completes without errors
- All `examples/*.nv` compile and run: `for f in examples/*.nv; do nv run $f; done`
- New examples demonstrating the class APIs:
  - `File.open()` / `file.readLine()` / `file.close()`
  - `Path.of(".")` / `path.join("src")` / `path.exists()`
  - `Instant.now()` / `inst.elapsed().toMs()`
  - `Regex.compile(pattern)` / `regex.find(s)` / `match.group(1)`
  - `Json.parse(s)` / `json.get("key")` / `json.at(0)`
- Existing test suite (916 tests) continues to pass
- `static fn` unit tests: `TypeName.method()` call resolves and emits correct LLVM IR
