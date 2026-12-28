/* nv_sqlite.c — SQLite for std.sql.sqlite: a database in a file or in memory, its statements and their rows.
 *
 * The database is SQLite (runtime/sqlite, the amalgamation as it came). This file is the only one that
 * names it. It is compiled, with the library, the first time a program that uses it is linked, and
 * linked only into such programs (Toolchain.SQLITE): nothing else of the runtime calls a function here.
 *
 * A connection and a statement are handles, strings as those of std.net. What a handle stands for is a
 * block of the collected heap that the handle table keeps while the connection is open; SQLite's own
 * memory is malloc's, outside the collector's heap, and holds no object: what is bound is copied in,
 * and what a row holds is copied out.
 *
 * Every call takes the connection's lock, so a connection closed by one task under another is found
 * closed and never used after it. A call that fails leaves why in t_code and t_text, which
 * nv_sqlite_error and nv_sqlite_error_text read on the same task.
 *
 * What a connection refuses, whoever wrote the SQL (std.sql.sqlite says the same to its reader):
 * loading an extension (compiled out), changing the schema's own tables (defensive), functions and
 * virtual tables that a schema names without being trusted, double-quoted strings, a second statement
 * in one text, and ATTACH unless the connection was opened to allow it. */
#include "nv_runtime.h"
#include "nv_platform.h"
#include "sqlite3.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

typedef struct Stmt Stmt;
typedef struct Conn {
    sqlite3 *db;                    /* NULL once closed */
    NvMutex *mu;
    Stmt    *stmts;                 /* every statement prepared on it and not yet finalised */
    int64_t  limit_ms;              /* how long one statement may run; below 1 for as long as it takes */
    int64_t  deadline;              /* nv_plat_mono_ns at which the running statement is stopped; 0 for never */
} Conn;
struct Stmt { Conn *c; sqlite3_stmt *st; Stmt *next; bool running; };

enum { OPEN_READ_ONLY = 1, OPEN_MUST_EXIST = 2, OPEN_ATTACH = 4 };

static _Thread_local int64_t t_code;
static _Thread_local char t_text[400];

static void *no(int64_t code, const char *text) {
    t_code = code ? code : SQLITE_ERROR;
    snprintf(t_text, sizeof t_text, "%s", text ? text : "");
    return NULL;
}
static void *no_db(sqlite3 *db) { return no(sqlite3_extended_errcode(db), sqlite3_errmsg(db)); }

/* The extended result code of the call this task just made that failed (SQLITE_CONSTRAINT_UNIQUE is 2067), and SQLite's words for it. */
int64_t nv_sqlite_error(void) { return t_code; }
NvStr  *nv_sqlite_error_text(void) { return nv_str_from_c(t_text); }
NvStr  *nv_sqlite_version(void) { return nv_str_from_c(sqlite3_libversion()); }

/* The connection of a handle, locked; NULL, with the reason said, if it is closed. */
static Conn *held(NvStr *h) {
    Conn *c = nv_handle_get(h);
    t_code = 0;
    if (!c) return no(SQLITE_MISUSE, "the connection is closed");
    nv_plat_mutex_lock(c->mu);
    if (!c->db) { nv_plat_mutex_unlock(c->mu); return no(SQLITE_MISUSE, "the connection is closed"); }
    return c;
}
static void release(Conn *c) { nv_plat_mutex_unlock(c->mu); }
/* The statement of a handle, its connection locked. */
static Stmt *held_stmt(NvStr *h) {
    Stmt *s = nv_handle_get(h);
    t_code = 0;
    if (!s) return no(SQLITE_MISUSE, "the statement is closed");
    nv_plat_mutex_lock(s->c->mu);
    if (!s->c->db || !s->st) { nv_plat_mutex_unlock(s->c->mu); return no(SQLITE_MISUSE, "the statement is closed"); }
    return s;
}

/* Asked by SQLite as a statement runs: stops one that has run past its time. */
static int out_of_time(void *p) {
    Conn *c = p;
    return c->deadline != 0 && nv_plat_mono_ns() > c->deadline;
}

/* Opens the database in the file `path`, or one in memory for ":memory:". `flags`: 1 to read only, 2 to
   fail where the file is not there (else it is made, for its owner alone), 4 to allow ATTACH.
   `busy_ms` is how long a statement waits for another connection's lock. NULL, with the reason said. */
NvStr *nv_sqlite_open(NvStr *path, int64_t flags, int64_t busy_ms) {
    t_code = 0;
    sqlite3 *db = NULL;
    int mode = (flags & OPEN_READ_ONLY) ? SQLITE_OPEN_READONLY : (flags & OPEN_MUST_EXIST) ? SQLITE_OPEN_READWRITE : SQLITE_OPEN_READWRITE | SQLITE_OPEN_CREATE;
    int rc = sqlite3_open_v2(path->data, &db, mode | SQLITE_OPEN_FULLMUTEX, NULL);
    if (rc != SQLITE_OK) {
        if (db) { no_db(db); sqlite3_close(db); } else no(rc, "out of memory");
        return NULL;
    }
    sqlite3_extended_result_codes(db, 1);
    sqlite3_db_config(db, SQLITE_DBCONFIG_DEFENSIVE, 1, (int *)0);
    sqlite3_db_config(db, SQLITE_DBCONFIG_TRUSTED_SCHEMA, 0, (int *)0);
    sqlite3_db_config(db, SQLITE_DBCONFIG_ENABLE_FKEY, 1, (int *)0);
    sqlite3_db_config(db, SQLITE_DBCONFIG_DQS_DML, 0, (int *)0);
    sqlite3_db_config(db, SQLITE_DBCONFIG_DQS_DDL, 0, (int *)0);
    if (!(flags & OPEN_ATTACH)) sqlite3_limit(db, SQLITE_LIMIT_ATTACHED, 0);
    sqlite3_busy_timeout(db, busy_ms > 0 ? (int)busy_ms : 0);
    Conn *c = nv_alloc((int64_t)sizeof *c);
    c->db = db; c->mu = nv_plat_mutex_new();
    sqlite3_progress_handler(db, 1000, out_of_time, c);
    NvStr *h = nv_str_new(path->data, path->len);
    nv_handle_put(h, c);
    return h;
}

/* Takes a statement out of its connection's list and finalises it. The connection is locked. */
static void end_stmt(Stmt *s) {
    for (Stmt **p = &s->c->stmts; *p; p = &(*p)->next) if (*p == s) { *p = s->next; break; }
    if (s->st) sqlite3_finalize(s->st);
    s->st = NULL;
}

/* Closes a connection and every statement on it. Closing twice is nothing. */
void nv_sqlite_close(NvStr *h) {
    Conn *c = nv_handle_take(h);
    if (!c) return;
    nv_plat_mutex_lock(c->mu);
    while (c->stmts) end_stmt(c->stmts);
    if (c->db) sqlite3_close(c->db);
    c->db = NULL;
    nv_plat_mutex_unlock(c->mu);
}

/* How long one statement may run from now on, in milliseconds; below 1 for as long as it takes. */
void nv_sqlite_set_limit(NvStr *h, int64_t ms) { Conn *c = held(h); if (c) { c->limit_ms = ms; release(c); } }

/* Runs a text of several statements, for a schema or a migration; no values are bound and no rows come back. */
bool nv_sqlite_script(NvStr *h, NvStr *sql) {
    Conn *c = held(h);
    if (!c) return false;
    c->deadline = 0;
    char *why = NULL;
    int rc = sqlite3_exec(c->db, sql->data, NULL, NULL, &why);
    if (rc != SQLITE_OK) no(sqlite3_extended_errcode(c->db), why ? why : sqlite3_errmsg(c->db));
    sqlite3_free(why);
    release(c);
    return rc == SQLITE_OK;
}

/* One statement, ready for its values. NULL, with the reason said: also where the text holds no
   statement, or more than one, which is how a text that was put together from a stranger's words
   would run what the stranger wrote. */
NvStr *nv_sqlite_prepare(NvStr *h, NvStr *sql) {
    Conn *c = held(h);
    if (!c) return NULL;
    sqlite3_stmt *st = NULL, *more = NULL;
    const char *tail = NULL;
    int rc = sqlite3_prepare_v2(c->db, sql->data, (int)sql->len, &st, &tail);
    if (rc != SQLITE_OK) { no_db(c->db); release(c); return NULL; }
    if (!st) { release(c); return no(SQLITE_MISUSE, "the text holds no statement"); }
    int rest = (int)(sql->len - (tail - sql->data));
    if (rest > 0 && (sqlite3_prepare_v2(c->db, tail, rest, &more, NULL) != SQLITE_OK || more)) {
        sqlite3_finalize(more); sqlite3_finalize(st); release(c);
        return no(SQLITE_MISUSE, "the text holds more than one statement");
    }
    Stmt *s = nv_alloc((int64_t)sizeof *s);
    s->c = c; s->st = st; s->next = c->stmts; c->stmts = s;
    NvStr *sh = nv_str_from_c("statement");
    nv_handle_put(sh, s);
    release(c);
    return sh;
}

void nv_sqlite_finalize(NvStr *sh) {
    Stmt *s = nv_handle_take(sh);
    if (!s) return;
    nv_plat_mutex_lock(s->c->mu);
    end_stmt(s);
    nv_plat_mutex_unlock(s->c->mu);
}

/* Ready to be given other values and run again. */
void nv_sqlite_reset(NvStr *sh) {
    Stmt *s = held_stmt(sh);
    if (!s) return;
    sqlite3_reset(s->st); sqlite3_clear_bindings(s->st); s->running = false;
    release(s->c);
}

static bool bound(Stmt *s, int rc) {
    if (rc != SQLITE_OK) no_db(s->c->db);
    release(s->c);
    return rc == SQLITE_OK;
}
/* The value of the place `i`, counted from 1. False, with the reason said, where there is no such place. */
bool nv_sqlite_bind_null(NvStr *sh, int64_t i)             { Stmt *s = held_stmt(sh); return s && bound(s, sqlite3_bind_null(s->st, (int)i)); }
bool nv_sqlite_bind_int(NvStr *sh, int64_t i, int64_t v)   { Stmt *s = held_stmt(sh); return s && bound(s, sqlite3_bind_int64(s->st, (int)i, v)); }
bool nv_sqlite_bind_float(NvStr *sh, int64_t i, double v)  { Stmt *s = held_stmt(sh); return s && bound(s, sqlite3_bind_double(s->st, (int)i, v)); }
bool nv_sqlite_bind_text(NvStr *sh, int64_t i, NvStr *v) {
    Stmt *s = held_stmt(sh);
    return s && bound(s, sqlite3_bind_text64(s->st, (int)i, v->data, (sqlite3_uint64)v->len, SQLITE_TRANSIENT, SQLITE_UTF8));
}
bool nv_sqlite_bind_blob(NvStr *sh, int64_t i, NvBytes *bytes) {
    Stmt *s = held_stmt(sh);
    if (!s) return false;
    /* SQLite takes its own copy, since the collector may free ours before the statement is done. */
    return bound(s, sqlite3_bind_blob64(s->st, (int)i, bytes->len > 0 ? (const void *)bytes->data : (const void *)"", (sqlite3_uint64)bytes->len, SQLITE_TRANSIENT));
}
int64_t nv_sqlite_places(NvStr *sh) { Stmt *s = held_stmt(sh); if (!s) return 0; int64_t n = sqlite3_bind_parameter_count(s->st); release(s->c); return n; }

/* Runs the statement to its next row: 1 where there is one, 0 at the end, -1 on a failure, with the reason said. */
int64_t nv_sqlite_step(NvStr *sh) {
    Stmt *s = held_stmt(sh);
    if (!s) return -1;
    Conn *c = s->c;
    if (!s->running) { s->running = true; c->deadline = c->limit_ms > 0 ? nv_plat_mono_ns() + c->limit_ms * 1000000 : 0; }
    int rc = sqlite3_step(s->st);
    int64_t out = rc == SQLITE_ROW ? 1 : rc == SQLITE_DONE ? 0 : -1;
    if (out < 0) {
        if ((rc & 0xff) == SQLITE_INTERRUPT) no(SQLITE_INTERRUPT, "the statement ran longer than it may");
        else no_db(c->db);
    }
    if (out != 1) { s->running = false; if (out < 0) sqlite3_reset(s->st); }
    release(c);
    return out;
}

/* The columns of a statement's rows: how many, and the name of each, counted from 0. */
int64_t nv_sqlite_columns(NvStr *sh) { Stmt *s = held_stmt(sh); if (!s) return 0; int64_t n = sqlite3_column_count(s->st); release(s->c); return n; }
NvStr *nv_sqlite_column_name(NvStr *sh, int64_t i) {
    Stmt *s = held_stmt(sh);
    if (!s) return nv_str_from_c("");
    const char *name = sqlite3_column_name(s->st, (int)i);
    NvStr *out = nv_str_from_c(name ? name : "");
    release(s->c);
    return out;
}
/* The type the table declares for the column `i`, as it is written there ("integer", "json"); "" for a column that is computed. */
NvStr *nv_sqlite_column_type(NvStr *sh, int64_t i) {
    Stmt *s = held_stmt(sh);
    if (!s) return nv_str_from_c("");
    const char *type = sqlite3_column_decltype(s->st, (int)i);
    NvStr *out = nv_str_from_c(type ? type : "");
    release(s->c);
    return out;
}
/* What the column `i` of the row holds: 0 nothing (NULL), 1 an integer, 2 a float, 3 text, 4 bytes. */
int64_t nv_sqlite_column_kind(NvStr *sh, int64_t i) {
    Stmt *s = held_stmt(sh);
    if (!s) return 0;
    int t = sqlite3_column_type(s->st, (int)i);
    release(s->c);
    return t == SQLITE_INTEGER ? 1 : t == SQLITE_FLOAT ? 2 : t == SQLITE_TEXT ? 3 : t == SQLITE_BLOB ? 4 : 0;
}
int64_t nv_sqlite_column_int(NvStr *sh, int64_t i)   { Stmt *s = held_stmt(sh); if (!s) return 0; int64_t v = sqlite3_column_int64(s->st, (int)i); release(s->c); return v; }
double  nv_sqlite_column_float(NvStr *sh, int64_t i) { Stmt *s = held_stmt(sh); if (!s) return 0; double v = sqlite3_column_double(s->st, (int)i); release(s->c); return v; }
NvStr *nv_sqlite_column_text(NvStr *sh, int64_t i) {
    Stmt *s = held_stmt(sh);
    if (!s) return nv_str_from_c("");
    const unsigned char *text = sqlite3_column_text(s->st, (int)i);
    NvStr *out = nv_str_new(text ? (const char *)text : "", text ? sqlite3_column_bytes(s->st, (int)i) : 0);
    release(s->c);
    return out;
}
NvBytes *nv_sqlite_column_blob(NvStr *sh, int64_t i) {
    Stmt *s = held_stmt(sh);
    if (!s) return nv_bytes_new();
    const unsigned char *bytes = sqlite3_column_blob(s->st, (int)i);
    NvBytes *out = nv_bytes_from(bytes, bytes ? sqlite3_column_bytes(s->st, (int)i) : 0);
    release(s->c);
    return out;
}

/* The rows the last statement of the connection changed, and the key of the row it last inserted. */
int64_t nv_sqlite_changes(NvStr *h) { Conn *c = held(h); if (!c) return 0; int64_t n = sqlite3_changes64(c->db); release(c); return n; }
int64_t nv_sqlite_last_id(NvStr *h) { Conn *c = held(h); if (!c) return 0; int64_t n = sqlite3_last_insert_rowid(c->db); release(c); return n; }
