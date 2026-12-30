package nv.tests

import nv.compiler.backend.Toolchain
import org.junit.jupiter.api.Assertions.*
import org.junit.jupiter.api.Assumptions.assumeTrue
import org.junit.jupiter.api.Test
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions

/**
 * std.sql and its SQLite: the query literal, which binds its values, the errors that keep a string
 * from being a query, SQLite as it travels with the compiler, and the file a database is made as.
 * What a database does is the conformance programs `lib_sql`, `lib_sql_table` and `lib_sql_file`.
 */
class SqlRuntimeTest : NvCompilerTestBase() {
    private val runtime = generateSequence(File("").absoluteFile) { it.parentFile }
        .map { File(it, "compiler/src/main/resources/nv/runtime") }.first { it.isDirectory }

    @Test fun `the layer over SQLite defines what the driver calls`() {
        val source = File(runtime, "nv_sqlite.c").readText()
        val driver = generateSequence(runtime) { it.parentFile }.map { File(it, "stdlib/std/sql/sqlite.nv") }.first { it.isFile }.readText()
        val called = Regex("""@extern\(fn: "(nv_sqlite_\w+)"\)""").findAll(driver).map { it.groupValues[1] }.toList()
        assertTrue(called.size >= 20, "std.sql.sqlite declares the functions: $called")
        for (name in called) assertTrue(Regex("""\b$name\(""").containsMatchIn(source), "$name is not defined in nv_sqlite.c")
    }

    @Test fun `SQLite is among what a program carries, with the version of its header`() {
        val sqlite = Toolchain.carried.first { it.name == "SQLite" }
        assertTrue(sqlite.version.matches(Regex("""3\.\d+\.\d+""")), sqlite.version)
        assertTrue(File(runtime, "sqlite/sqlite3.h").readText().contains("\"${sqlite.version}\""))
        assertEquals("Public domain", sqlite.license)
    }

    @Test fun `a literal where a query is wanted binds its values`() {
        val ir = compileOk("""
            import std.sql
            fn main()
                let name = "x'; drop table t; --"
                let none: int? = nil
                let q: Sql = "select {name}, {none}, {1.5}, {true}, {7}, {nil} from t"
                println(q.text())
                println(q.values.map(v → v.kind()).join(","))
                let part: Sql = "a = {1}"
                let whole: Sql = "select * from t where {part} and b = {name}"
                println(whole.text())
                println(len(whole.values))
                let raw: Sql = r"select '{not a place}'"
                println(raw.text())
                println("{whole}")
        """)
        assertFalse(ir.contains("nv_sqlite_"), "a program that opens no database names nothing of SQLite, and so links none of it")
        assertEquals("select ?, ?, ?, ?, ?, ? from t\ntext,null,float,int,int,null\nselect * from t where a = ? and b = ?\n2\nselect '{not a place}'\nselect * from t where a = ? and b = ?", runProgramOrSkip(ir))
    }

    @Test fun `a string that was put together is not a query`() {
        val errors = compileErrors("""
            import std.sql
            fn find(db: Database, name: str) → Result<[Row], SqlError>
                let text = "select * from t where name = '{name}'"
                → db.query(text)
            fn main()
                print(1)
        """)
        assertTrue(errors.any { it.startsWith("`Sql` is wanted here, and this is a str") && it.contains("Sql.trusted") }, "$errors")
        val joined = compileErrors("""
            import std.sql
            fn find(db: Database, name: str) → Result<[Row], SqlError>
                → db.query("select * from t where name = '" + name + "'")
            fn main()
                print(1)
        """)
        assertTrue(joined.any { it.startsWith("`Sql` is wanted here, and this is a str") }, "$joined")
    }

    @Test fun `what cannot be bound is said where it stands`() {
        val errors = compileErrors("""
            import std.sql
            fn main()
                let xs = [1, 2]
                let q: Sql = "select * from t where id in ({xs})"
                let r: Sql = "select {1.5:.2}"
                print(1)
        """)
        assertTrue(errors.any { it.startsWith("a value of type [int] has no place in a literal of `Sql`") }, "$errors")
        assertTrue(errors.any { it.contains("takes no format") }, "$errors")
    }

    @Test fun `a database file is made for its owner alone`() {
        assumeTrue(clangAvailable())
        assumeTrue(!System.getProperty("os.name").lowercase().contains("win"))
        val dir = Files.createTempDirectory("nv_sql_").toFile()
        try {
            val path = File(dir, "made.db").absolutePath
            val ir = compileOk("""
                import std.sql
                import std.sql.sqlite
                fn made() → Result<int, SqlError>
                    let db = Database.open(Sqlite.file("$path"))?
                    db.script("create table t (n integer)")?
                    let n = db.insert("insert into t (n) values ({41})")?
                    // The key by the name of its column, and by what the statement gives back: as another database needs it asked for.
                    let named = db.insert("insert into t (n) values ({42})", key: "rowid")?
                    let given = db.insert("insert into t (n) values ({43}) returning rowid")?
                    let other = db.insert("insert into t (n) values ({44}) returning n + 100")?
                    db.close()
                    → Ok(n * 1000000 + named * 10000 + given * 1000 + other)
                fn main()
                    println(made() ?? -1)
            """)
            assertEquals("1023144", runProgramOrSkip(ir))
            assertEquals("rw-------", PosixFilePermissions.toString(Files.getPosixFilePermissions(File(path).toPath())))
        } finally { dir.deleteRecursively() }
    }
}
