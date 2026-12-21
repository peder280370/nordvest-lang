# Packages

Three packages that depend on each other by path (PLAN.txt M12, steps 2 to 4), and the script
that builds, runs and tests them, and then fetches them from git: the script makes local
repositories of them, in one repository and in one each, and a cache of its own.

    app      a program            depends on shapes
    shapes   a library            depends on numbers
    numbers  a library

Each has its sources in `src/` and, the libraries, their tests in `tests/`.

Two more for compiled packages (PLAN.txt M13):

    kitapp   a program            depends on kit
    kit      a library            depends on numbers; exports one of every construct

The script runs `kitapp` from source, writes `kit` and `numbers` as compiled packages with
`nv pkg dist` (interface files and LLVM IR, no source), builds `kitapp` against those, and
expects the same output; then again with `numbers` from source, with `kit` built without its
checks or with both kinds of code, a package with a code file for each machine, the zip
(signed, depended on by its address, changed, unsigned), and the cases that are refused. A construct that a package can export belongs in
`kit`, with a use of it in `kitapp`.

`run.sh` uses the `nv` of this checkout, or the one named by `NV`: `tests/install/run.sh` runs it
again with an installed `nv`.
