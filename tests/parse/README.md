# Parse golden tests

Each test is a pair of files in this directory:

- `<name>.nv` — Nordvest source
- `<name>.ast.expected` — the expected AST, as printed by `AstPrinter`

`ParseGoldenTest` (`tests/src/test/kotlin/nv/tests/ParseGoldenTest.kt`) lexes and parses every `.nv` file here, prints the AST and compares it with the `.expected` file after trimming both. A parse that recovers from errors still produces an AST and is compared; a parse that fails outright fails the test.

## Format

The AST is printed as indented S-expressions, one node per line where it fits:

```
(SourceFile
  (FunctionDecl name="square" vis=FILE_PRIVATE
    (Param name="x" type=(NamedType "float"))
    returnType=(NamedType "float")
    body=[(Return (STAR (Ident "x") (Ident "x")))])
```

The printer is `compiler/src/main/kotlin/nv/compiler/parser/AstPrinter.kt`. A change to it changes every expected file.

## Adding a test

1. Add `<name>.nv`.
2. Run the test. When `<name>.ast.expected` is missing, the test writes the current output to it and passes.
3. Read the generated file and check that it is the AST you intended, then commit both files.

To update a test after an intended parser or printer change, delete its `.ast.expected` file and repeat steps 2 and 3.

## Running

```bash
./gradlew :tests:test --tests 'nv.tests.ParseGoldenTest'
```

These tests need only the parser, not Clang or the `nv` JAR. Tests that compare program output live in [`../golden/`](../golden/) and are run by `GoldenFileTest`.
