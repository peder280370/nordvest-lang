# Packages

Three packages that depend on each other by path (PLAN.txt M12, steps 2 to 4), and the script
that builds, runs and tests them, and then fetches them from git: the script makes local
repositories of them, in one repository and in one each, and a cache of its own.

    app      a program            depends on shapes
    shapes   a library            depends on numbers
    numbers  a library

Each has its sources in `src/` and, the libraries, their tests in `tests/`.

`run.sh` uses the `nv` of this checkout, or the one named by `NV`: `tests/install/run.sh` runs it
again with an installed `nv`.
