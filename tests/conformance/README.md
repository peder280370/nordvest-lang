# Conformance programs

One small program per language feature, each with the output it should print. This is the measure of what the compiler can run; `docs/status.md` is written from the results.

```bash
./gradlew :tools:fatJar
tests/conformance/run.sh
```

The runner prints one line per program and a pass count:

- `ok` — printed the expected output
- `WRONG` — compiled and ran, but printed something else
- `FAIL` — did not compile, or crashed

All of them pass, and CI runs the suite on every push. It is a script and not part of `./gradlew build`, because it needs the `nv` JAR.

## Adding a program

Add `<area>_<feature>.nv` and `<area>_<feature>.expected`. Keep each program to one feature and a few lines, so a failure points at one thing. Use only syntax defined in `docs/language.md`. Then update the matching row in `docs/status.md`.

Area prefixes: `var` `ops` `arith` `int` `expr` `ctl` `fn` `class` `struct` `record` `iface` `enum` `ext` `match` `null` `result` `err` `arr` `map` `str` `math` `gen` `derive` `seq` `conc` `mem` `mod` `lib` `low` `contract` `claim` `pure` `syntax`.
