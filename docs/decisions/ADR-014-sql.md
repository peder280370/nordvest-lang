# ADR-014 — SQL: a query that binds, one library for every database, SQLite carried

**Status**: Accepted.
**Date**: 2026-12-27

## Context

A program that keeps anything needs a database, and the roadmap had `std.sql` designed as far as its
names. Three things were open. A string with a value interpolated into it compiled as a query, which
is how a stranger's words become SQL. Whether objects could be kept without writing SQL for each
(an ORM), in a language with no reflection. And how much of it should be SQLite's, when PostgreSQL,
ODBC and stores that are not SQL at all are to follow.

## Decision

### A query is an `Sql`, and a string literal where one is wanted is the query

`db.query("select * from docs where owner = {who}")`: the parameter is of type `Sql`, and a string
literal (plain, interpolated or raw) in a place of that type is elaborated as one. Its text is the
SQL, each `{value}` is a place, and the value is bound to the place and never written into the text.
The construct was first built for this one type and is now any class's that is marked `@literal`
([ADR-012](ADR-012-language-choices.md), `literalOf` in `ElabExpr.kt`): `Sql` is marked so, its
`literal…` methods are what the compiler calls, and the compiler names no type of the library.

- **A `str` is not an `Sql`.** Text that was put together elsewhere is the error `literal-text`, which
  says what to write. `Sql.trusted(text)` is the one way from text to a query, and is there to be
  searched for.
- **What can be bound** is an int, float, bool, str, `Bytes`, `Value` or nil; anything else is the
  error `literal-value`, at the value. An `Sql` in a place is a part of the query, which is how one is
  put together from pieces: `"select * from {Sql.name(table)} where {condition}"`.
- **A name is made, not pasted**: `Sql.name` quotes a table or column that is known only as the
  program runs, and `Sql.list`, `Sql.ints` and `Sql.texts` are the places of an `in (…)`.
- The class says how a literal is built: the compiler calls its `literal`, `literalText`,
  `literalInt`, … in order. They are not public.

This is a construct of the language for one type of the library. It is the choice of C#
(`FormattableString` where the parameter asks for one) and of JavaScript's tagged templates, taken
for the one use that needs it.

### One library, and drivers under it

`std.sql` holds what is the same for every database: `Sql`, `Row` with typed getters, `SqlError` by
kind, `Database` (the connections kept ready, with a limit and a wait), `Transaction` (a body that is
kept on `Ok` and undone on `Err` or a panic; nested, a savepoint), the statements a connection keeps
prepared, a time limit for a statement, `migrate`, and `Mapping`, `Mapped` and `Table` for objects.
A driver implements three interfaces, `SqlDriver`, `SqlConnection` and `SqlStatement`, and answers
what differs: how a place is written (`?`, `$1`), how many connections are any use, how a
transaction begins. It is a value the program passes, `Database.open(Sqlite.file("app.db"))`: there
is no registry of names.

`std.sql.sqlite` is the first driver and the first module of the library under another
(`stdlib/std/sql/sqlite.nv`): the index of names, `nv api`, `nv test --std` and `nv doc --check --std`
take a dotted name.

### PostgreSQL in Nordvest, over the network

`std.sql.postgres` is the second driver, and the one that showed what of the first was SQLite's own.
It is written in Nordvest over `std.net` and speaks the server's protocol (version 3) itself, so a
program carries no client library and needs nothing installed where it runs; the cost is that what
the client library does is ours to write, and what it does beyond this is not there (below).

- **Signing in is SCRAM-SHA-256** (RFC 5802, RFC 7677), which sends no password and has the server
  show that it knows it too: a server that does not is refused. `std.crypto` has what it is made of
  (`Hmac.sha256Bytes`, `Pbkdf2.sha256`) and `std.hash` `sha256Bytes`, in the runtime's C beside the
  hashes that were there. MD5 is not answered, and a password is sent as it is only over TLS.
- **Encrypted unless the server is this machine**, with the certificate checked as `std.net` checks
  any (`trust`, `pin`); `plain()` and `sslmode=disable` say otherwise. libpq's `prefer`, which
  encrypts without checking and falls back to the clear, is declined: `std.net` has no way to
  accept whatever is shown, and a default that looks encrypted and is not is worse than either.
- **Values go as text with no type said, and the server gives each place the type of what stands
  around it**, as libpq does when it is told none. The library binds a bool as 1 or 0 and a date
  as its text, having lost what they were; a `boolean` or a `timestamptz` column takes both that
  way, where a place typed `bigint` or `text` would be refused. The price: a place with nothing
  around it is text (`select {n}::int`). Bytes go and come in binary; every other column comes as
  text and is read by its type's number.
- **The key of a new row is asked for by name.** PostgreSQL has no last key. `SqlDriver.keyed(insert,
  key)` is the insert as a database is to be asked (`… returning "id"` here, the statement itself
  for SQLite), `insert(q, key:)` on a `Database`, a `Transaction` and a `Session` passes the column,
  a `Table` passes its mapping's, and what a statement gives back as its first column is the key
  (`returning id`, on either database). `SqlConnection.lastId` is an `int?`; where it is nil and
  nothing was asked, the insert is refused before it runs.
- **One answer at a time.** A statement's rows arrive on the one connection. Where another statement
  is asked while they do (a query inside an `each` of a transaction), the rest are read into the
  first statement and wait there. A query that is left early is read to its end.
- **A connection can be lost**, which a file cannot. `SqlConnection.alive(ask)` says whether one is
  still there; a `Database` closes one that is not when it is given back, and asks one that sat
  unused for a second before giving it out. The call that met the loss fails; the next has a new one.
- **A server that says nothing is not waited for without end.** Each step of signing in has half a
  minute, or the program's `timeout`; the question whether a connection is still there has five
  seconds; and a statement under a `timeLimit`, which the server holds it to
  (`statement_timeout`), is given five seconds past it before the connection is taken for lost.
  Without a `timeLimit` a statement is waited for as long as it runs, since nothing here knows how
  long that may be. A `Database` gives a connection its time limit each time it hands it out, so
  one set after opening holds for the connections that were there.
- **Nothing that arrives before the connection is encrypted is read.** The server answers the
  request to encrypt with one byte in the clear; more than that byte is someone between, writing
  what would be taken for the server's first words afterwards (as in CVE-2021-23222 of libpq), and
  is refused.
- **A statement is made ready once, and again when its table has changed.** The server refuses to run
  one whose columns are no longer what it was made ready with (`select *` after `alter table`); the
  driver makes it ready anew and runs it, once, and `Link.walk` asks for the columns after the first
  step for that reason. In a transaction the refusal has ended the transaction, so the error is told.
- **A certificate of the program's own** (`encrypted(identity:)`, `sslcert` and `sslkey` in an
  address) is shown to a server that lets users in by one.
- **A time comes as RFC 3339 writes it** (`timestamp`, `timestamptz`), which is how a program gives
  one and how a `Date` of `std.value` reads; SQLite keeps the text it was given, so both give back
  what was written.
- **How many values a statement binds is the driver's to say** (`SqlDriver.values`: 65535 here,
  32766 for SQLite), and a query with more is refused before it is sent, without its text.
- **A transaction in which a statement failed is over**, and the server answers `commit` by undoing
  it. That is an error here (`Failed`), so a body that passed a failure by does not think it was kept.
- **`numeric` is an int where it is one that fits, and else the number exactly**, an `SqlDecimal`
  holding a `Decimal` of std.bignum: `row.decimal` gives it and `row.float` the nearest float, so a
  program that read a float before reads the same. A `Decimal` or a `BigInt` in a query is bound as
  its digits.

Left out, and not waiting to be built: sign-in by MD5 (a server of the last ten years has SCRAM) and
Kerberos; SCRAM tied to the TLS channel (`SCRAM-SHA-256-PLUS`), since the certificate is checked;
sockets of the file system; `COPY` (refused) and `LISTEN` and `NOTIFY` (passed over), which are
PostgreSQL's own and no part of `std.sql`; cancelling a statement from another task (the server's
`statement_timeout` is the time limit). None changes the three interfaces.

**Declined: SASLprep**, the rule of SCRAM that makes characters alike before a password is proved
(RFC 4013). It needs the tables of Unicode's normal forms, which the library does not have (they are
`unicode`'s, on the roadmap), and other clients written without libpq leave it out too. A password is
proved as it is written: one in letters outside ASCII signs in where it was set in the same
characters (`tests/postgres` holds one), and only a password in characters that have another form
(a ligature, a letter and its accent apart) must be given as it was set.

### SQLite travels with the compiler, as Mbed TLS does

The amalgamation (3.55.0, public domain) is in the repository as it was released, under
`compiler/src/main/resources/nv/runtime/sqlite/`: `sqlite3.c` and `sqlite3.h`, never edited. The zip
it came in had the SHA3-256 that sqlite.org publishes for it
(`d1ae05ff834bde94ce8d795034d3727ea12fae09711b96703539ba580b824214`).

- **One file names it**: `nv_sqlite.c`. A connection and a statement are handles, as a socket is.
- **Built on first use, linked on use** (`Toolchain.sqliteLibrary`): some ten seconds once per
  compiler build, into an archive in the per-user cache, and added to the link only when the
  program's code names a function `nv_sqlite_…`. A program that opens a database grows by some 1.5 MB.
- **It includes system headers**, which the runtime otherwise leaves to the platform layer. Like
  Mbed TLS it is not ours, and it has its own layer for Windows.
- **Its memory is `malloc`'s** and holds no object of the collected heap: what is bound is copied
  in and what a row holds is copied out. Nothing is finalised: a connection is closed by the
  database that keeps it, so the collector never calls into SQLite.
- **Every call takes the connection's lock**, so one closed under a task is found closed.

### What a connection refuses, whoever wrote the SQL

Bound values keep a stranger's words out of the SQL; these hold for the SQL the program wrote too.

| | |
|---|---|
| A second statement in one query | `…; drop table docs` after a statement is an error. A schema of several statements is `script`, which binds nothing. |
| A string in double quotes | It is a name and never a text (`SQLITE_DQS=0`), so a slip is an error and not a silent constant. |
| ATTACH | Another file is not opened from SQL (`SQLITE_LIMIT_ATTACHED` 0) unless the driver was asked: `attach: true`. |
| An extension | The code that loads one is compiled out. |
| The schema's own tables | Defensive mode; a function or virtual table that a schema names is not trusted. |
| A statement that runs on | `Database.timeLimit` stops it with `TooSlow`. |
| A call with no connection free | It waits as long as `wait`, then fails with `Locked`: the connections are counted. |

Foreign keys are held. A database file is made for its owner alone (0600), in write-ahead mode. An
error says the SQL and never a value that was bound. The file is not encrypted.

### Objects in tables: a mapping, a table, and `@derive(Value)`

A full object-relational mapper was declined (below). What is there is its plain half:

- **`Mapping<T>`** says both directions for a type: the table, `write` (the columns of an object, as
  a `Value`), `read` (the object of a `Row`), the columns of its key, and `keyed` (the object with the
  key the database gave).
- **`Table<T>`** over a mapping, on a `Database` or a `Transaction`: `insert`, `save`, `get`, `update`,
  `all`, `find`, `count`, `delete`, `remove`, `deleteWhere`. A condition is an `Sql`. The names are
  those of Spring Data and its like, where they have one.
- **`insert` and `save` give the object as it is kept**, as Spring Data's `save` does. For a class
  that derives `Value` that is the object passed, with the key the database gave set in its field by
  name; a record, a struct or a key in the constructor cannot be set, and is given as a new object.
  The objects it owns stay the ones they were, each given the key of its owner.
- **`@derive(Value)`** writes `toValue()` and `static fromValue(v) → Result<T, str>` for a class,
  struct or record from its fields (`parser/DeriveValue.kt`), and `Mapped<T>` is the mapping of such
  a type, a field `pageCount` in the column `page_count`. The derivation writes Nordvest and parses
  it, so the two methods are checked, proved and shown in an editor as any others; a type that
  writes one of them itself keeps its own. It is not SQL's: the same two methods are what a JSON
  body or a document store wants.
- **A field that is not a number or a text** (a list, a map, another object) is JSON in its column,
  and a row gives it back as that value where the table declares the column with the type `json`:
  the driver says the declared type of each column (`SqlStatement.types`), so nothing guesses from
  what a text looks like.
- **`field(name) → any?` and `setField(name, to: any) → bool`**, which the derivation also writes
  for a class (the type is then a `Fielded` of std.value), read any field and set a `var` of the
  body by its name. They are what lets a library reach the objects an object holds and hand it
  what was read for it elsewhere, as objects and not as a `Value`: the key after an insert, in the
  object and in each object it owns; the objects of a relation; the way back. A `weak` field of the
  body is in neither `toValue` nor `fromValue`: it is a reference to what the object belongs to, so two objects may hold each other and each still has a value that ends.
  The two are all of reflection that a mapper needs, and all there is: no list of fields, no
  types as values, no calling by name.
- **What an object holds of other tables** is said on its `Mapped`, each kind by the name it has
  elsewhere: `owns` (a list of objects that are part of this one: composition, cascade), `many`
  (one to many, read only), `one` (many to one, one to one), `through` (many to many, by a table
  between), and `without` for a field that is in no column. A relation is given the mapping of the
  other type, so it knows that type's table, key and relations, and its `read` and `write` over
  `any` (`Shape`). Reading goes as deep as the mappings say: the objects of the other table are made
  by their own mapping and set in the field, one query for each relation however many objects were
  found. Writing is over values, from what `toValue` gave.
- **One row, one object.** What is read is known by table and key (`Loading`): for one question of
  a `Table`, so that two books by one author hold one `Author`, and for the life of a session.
- **The way back** is a `weak var` that `owns` and `many` set where they are told its name
  (`back`): a page holds its document, which is the object that holds the page.
- **Read later, when asked** (`fetch(items, "pages")`): a list is read by a mapping `without` the
  field, and the few that are opened are given it, by one query. Reading at the first touch of a
  field is declined: it needs something to stand in the field's place (a proxy), and it is the
  query for each row of a list that every such mapper warns of.
- **A session** (`db.session(s → …)`, `s.table(mapping)` → `Tracked<T>`) is a transaction that
  keeps each object it read, however it was reached, with the columns it was read as. When it ends
  each is written in what differs (Hibernate's snapshot comparison): nothing says `update`, nothing
  is written for an object that did not change, and a change to the author of a book is written as
  one to the book is. What an object owns is written with its owner.

- **An exact number is a `Value`** (`Dec`, holding a `Decimal` of std.bignum), so that money in a
  `numeric` column is the same digits in the object: `@derive(Value)` takes a field of `Decimal` or
  `BigInt`, a `Row` gives a `numeric` that is no int as a `Dec`, and one is bound as the number it
  is. A `Value` had a float there before, which is what JSON readers give and what loses a cent. A
  `Dec` is JSON's number written out in full, and `Json.read` gives one only where a float or an
  int would not be the number as it was written, so a program that read floats reads the same.
  std.value imports std.bignum and not the other way, so the conversions are `Fields.toDecimal`
  and `toBigInt` and not methods of the numbers.

A type that derives `Value` is a `Valued` of std.value, and `Mapped<T: Valued>` asks `toValue()` of
its objects through that bound. How one is made a bound cannot say (a type parameter has no static
members), so `Mapped` is given the function, which a static function named without its brackets
is: `Mapped<Doc>("docs", Doc.fromValue)`. Before bounds were acted on and a static function was a
value it took two lambdas, `d → d.toValue()` and `v → Doc.fromValue(v)`.

## Declined

- **Reflection**, to derive the mapping as Java, C# and Go do. It needs the names, types and
  constructors of every type in the binary, which is what the linker is there to leave out, and it
  finds a wrong column when the query runs. Rust and Swift derive at compile time for the same reasons.
- **A query language over objects** (JPQL, LINQ): a condition is SQL. And reading at first touch,
  as said above.

## Consequences

- A driver has two more things to answer, `keyed` and `alive`, each with an answer that stands for a
  database in a file. `tests/postgres/run.sh` runs the object programs of `tests/conformance`
  (written for SQLite) over PostgreSQL with only the driver and the types of the tables changed, and
  they print the same but for the server's own words: that is what holds `std.sql` to being one
  library. It needs a server (Docker) and is no part of the build; CI runs it on Linux.
  `PostgresRuntimeTest` is part of the build, against a server of its own that checks the sign-in
  with the JDK's hashes, goes silent, and writes what a real one would not.

- The repository holds two more files that are not ours (10 MB). A new release: copy `sqlite3.c`
  and `sqlite3.h` over them, check the zip against the hash sqlite.org publishes, run
  `SqlRuntimeTest` and the `lib_sql` programs, and write the version and the hash here.
- `nv pkg licenses` lists SQLite for a program that opens a database.
- `where` and `by` are words of the language, so the objects that meet a condition are asked for
  with `find`, as in Spring Data and Rails (`Table` says `where`, `filter` and `findBy` in its `aka:`),
  and the column of a part that points at its object is `parent`.
- SQLite has no exact number: a `Decimal` is bound as text, kept as written in a column declared
  `text`, and made a float by a column declared `numeric` when no int holds it. `row.decimal` reads
  text that writes a number, so the first of these keeps every digit. A BLOB is a `Bytes`, which keeps a byte in a byte and
  is read from and bound to SQLite without passing through an array.
- What an object owns is written row by row (`changeOwned`): against what was read, in a session,
  and else against the rows that are there. A row that stays keeps its place, so another table may
  point at it, and a list of a hundred with one change is one statement.
