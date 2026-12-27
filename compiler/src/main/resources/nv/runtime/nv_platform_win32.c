/* nv_platform_win32.c — Windows. Written against the Win32 API; not yet built
 * or tested (see docs/status.md, Platforms). */
#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include "nv_platform.h"
#include <windows.h>
#include <bcrypt.h>
#include <direct.h>
#include <process.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

int64_t nv_atomic_add(int64_t *p, int64_t delta) { return InterlockedAdd64((volatile LONG64 *)p, delta); }

int64_t nv_plat_wall_ms(void) {
    FILETIME ft; GetSystemTimeAsFileTime(&ft);
    uint64_t t = ((uint64_t)ft.dwHighDateTime << 32) | ft.dwLowDateTime;
    return (int64_t)(t / 10000) - 11644473600000LL;
}
int64_t nv_plat_mono_ns(void) {
    LARGE_INTEGER f, c; QueryPerformanceFrequency(&f); QueryPerformanceCounter(&c);
    return (int64_t)((double)c.QuadPart * 1e9 / (double)f.QuadPart);
}
void nv_plat_sleep_ms(int64_t ms) { if (ms > 0) Sleep((DWORD)ms); }

struct NvMutex  { CRITICAL_SECTION cs; };
struct NvCond   { CONDITION_VARIABLE cv; };

/* ── threads, and stopping them ─────────────────────────────────────────────
 * Every thread has a record in g_threads, from the call that starts it until
 * its function returns. To stop the world the collector suspends each running
 * thread and reads its registers into the record. */

enum { T_STARTING, T_RUNNING, T_DONE };
struct NvThread {
    HANDLE h;                               /* from _beginthreadex: for join and detach */
    HANDLE real;                            /* the thread's own duplicate: for suspending it */
    void (*fn)(void *); void *arg;          /* arg is a root while the thread lives */
    void *stack_base, *stack_top;
    CONTEXT ctx;                            /* registers while suspended */
    int state; bool detached, suspended;
    struct NvThread *next, *prev;
};
static SRWLOCK g_world = SRWLOCK_INIT;      /* guards g_threads; held while the world is stopped */
static NvThread *g_threads;
static NvThread g_main_thread;
static _Thread_local NvThread *t_self;

static void attach_self(NvThread *t) {
    ULONG_PTR lo = 0, hi = 0;
    GetCurrentThreadStackLimits(&lo, &hi);
    t->stack_base = (void *)hi;
    DuplicateHandle(GetCurrentProcess(), GetCurrentThread(), GetCurrentProcess(), &t->real, 0, FALSE, DUPLICATE_SAME_ACCESS);
    t_self = t;
}
static void link_thread(NvThread *t) { t->prev = NULL; t->next = g_threads; if (g_threads) g_threads->prev = t; g_threads = t; }
static void unlink_thread(NvThread *t) {
    if (t->prev) t->prev->next = t->next; else g_threads = t->next;
    if (t->next) t->next->prev = t->prev;
}

void nv_plat_world_init(void) {
    AcquireSRWLockExclusive(&g_world);
    if (!t_self) {
        attach_self(&g_main_thread);
        g_main_thread.state = T_RUNNING;
        link_thread(&g_main_thread);
    }
    ReleaseSRWLockExclusive(&g_world);
}
void *nv_plat_stack_base(void) { return t_self ? t_self->stack_base : NULL; }

void nv_plat_world_stop(void) {
    AcquireSRWLockExclusive(&g_world);
    NvThread *me = t_self;
    for (NvThread *t = g_threads; t; t = t->next) {
        t->suspended = false;
        if (t == me || t->state != T_RUNNING || SuspendThread(t->real) == (DWORD)-1) continue;
        t->ctx.ContextFlags = CONTEXT_INTEGER | CONTEXT_CONTROL;
        if (!GetThreadContext(t->real, &t->ctx)) { ResumeThread(t->real); continue; }
#if defined(_M_ARM64) || defined(__aarch64__)
        t->stack_top = (void *)t->ctx.Sp;
#else
        t->stack_top = (void *)t->ctx.Rsp;
#endif
        t->suspended = true;
    }
}
void nv_plat_world_roots(void (*visit)(void *lo, void *hi)) {
    for (NvThread *t = g_threads; t; t = t->next) {
        visit((void *)&t->arg, (void *)(&t->arg + 1));
        if (!t->suspended) continue;
        visit((void *)&t->ctx, (void *)(&t->ctx + 1));
        visit(t->stack_top, t->stack_base);
    }
}
void nv_plat_world_resume(void) {
    for (NvThread *t = g_threads; t; t = t->next) if (t->suspended) { ResumeThread(t->real); t->suspended = false; }
    ReleaseSRWLockExclusive(&g_world);
}

static unsigned __stdcall tramp(void *p) {
    NvThread *t = p;
    AcquireSRWLockExclusive(&g_world);
    attach_self(t);
    t->state = T_RUNNING;
    ReleaseSRWLockExclusive(&g_world);
    t->fn(t->arg);
    nv_thread_exiting();
    AcquireSRWLockExclusive(&g_world);
    unlink_thread(t);
    t->state = T_DONE;
    bool detached = t->detached;
    ReleaseSRWLockExclusive(&g_world);
    CloseHandle(t->real);
    t_self = NULL;
    if (detached) free(t);
    return 0;
}
NvThread *nv_plat_thread_start(void (*fn)(void *), void *arg) {
    NvThread *t = calloc(1, sizeof *t);
    if (!t) return NULL;
    t->fn = fn; t->arg = arg; t->state = T_STARTING;
    AcquireSRWLockExclusive(&g_world);
    link_thread(t);
    ReleaseSRWLockExclusive(&g_world);
    t->h = (HANDLE)_beginthreadex(NULL, 0, tramp, t, 0, NULL);
    if (!t->h) {
        AcquireSRWLockExclusive(&g_world);
        unlink_thread(t);
        ReleaseSRWLockExclusive(&g_world);
        free(t);
        return NULL;
    }
    return t;
}
void nv_plat_thread_join(NvThread *t)   { if (t) { WaitForSingleObject(t->h, INFINITE); CloseHandle(t->h); free(t); } }
void nv_plat_thread_detach(NvThread *t) {
    if (!t) return;
    CloseHandle(t->h);
    AcquireSRWLockExclusive(&g_world);
    bool done = t->state == T_DONE;
    t->detached = true;
    ReleaseSRWLockExclusive(&g_world);
    if (done) free(t);
}
int  nv_plat_cpu_count(void) { SYSTEM_INFO si; GetSystemInfo(&si); return (int)si.dwNumberOfProcessors; }
void nv_plat_mutex_free(NvMutex *m) { if (m) { DeleteCriticalSection(&m->cs); free(m); } }
void nv_plat_cond_free(NvCond *c)   { free(c); }
NvMutex *nv_plat_mutex_new(void) { NvMutex *m = malloc(sizeof *m); InitializeCriticalSection(&m->cs); return m; }
void nv_plat_mutex_lock(NvMutex *m)   { EnterCriticalSection(&m->cs); }
void nv_plat_mutex_unlock(NvMutex *m) { LeaveCriticalSection(&m->cs); }
NvCond *nv_plat_cond_new(void) { NvCond *c = malloc(sizeof *c); InitializeConditionVariable(&c->cv); return c; }
void nv_plat_cond_wait(NvCond *c, NvMutex *m) { SleepConditionVariableCS(&c->cv, &m->cs, INFINITE); }
bool nv_plat_cond_wait_ms(NvCond *c, NvMutex *m, int64_t ms) { return SleepConditionVariableCS(&c->cv, &m->cs, (DWORD)ms) != 0; }
void nv_plat_cond_signal(NvCond *c)    { WakeConditionVariable(&c->cv); }
void nv_plat_cond_broadcast(NvCond *c) { WakeAllConditionVariable(&c->cv); }

static wchar_t *wide(const char *s) {
    int n = MultiByteToWideChar(CP_UTF8, 0, s, -1, NULL, 0);
    wchar_t *w = malloc((size_t)n * sizeof *w); MultiByteToWideChar(CP_UTF8, 0, s, -1, w, n); return w;
}
static char *narrow(const wchar_t *w) {
    int n = WideCharToMultiByte(CP_UTF8, 0, w, -1, NULL, 0, NULL, NULL);
    char *s = malloc((size_t)n); WideCharToMultiByte(CP_UTF8, 0, w, -1, s, n, NULL, NULL); return s;
}
static DWORD attrs(const char *p) { wchar_t *w = wide(p); DWORD a = GetFileAttributesW(w); free(w); return a; }

bool nv_plat_exists(const char *p)  { return attrs(p) != INVALID_FILE_ATTRIBUTES; }
bool nv_plat_is_dir(const char *p)  { DWORD a = attrs(p); return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_DIRECTORY); }
bool nv_plat_is_file(const char *p) { DWORD a = attrs(p); return a != INVALID_FILE_ATTRIBUTES && !(a & FILE_ATTRIBUTE_DIRECTORY); }
int  nv_plat_mkdir(const char *p)   { wchar_t *w = wide(p); BOOL ok = CreateDirectoryW(w, NULL); free(w); return ok ? 0 : -1; }
int  nv_plat_remove(const char *p)  { wchar_t *w = wide(p); BOOL ok = nv_plat_is_dir(p) ? RemoveDirectoryW(w) : DeleteFileW(w); free(w); return ok ? 0 : -1; }
int  nv_plat_rename(const char *a, const char *b) {
    wchar_t *wa = wide(a), *wb = wide(b); BOOL ok = MoveFileExW(wa, wb, MOVEFILE_REPLACE_EXISTING); free(wa); free(wb); return ok ? 0 : -1;
}
int64_t nv_plat_file_size(const char *p) {
    wchar_t *w = wide(p); WIN32_FILE_ATTRIBUTE_DATA d; BOOL ok = GetFileAttributesExW(w, GetFileExInfoStandard, &d); free(w);
    return ok ? (int64_t)(((uint64_t)d.nFileSizeHigh << 32) | d.nFileSizeLow) : -1;
}
char *nv_plat_cwd(void) { wchar_t b[MAX_PATH]; return GetCurrentDirectoryW(MAX_PATH, b) ? narrow(b) : _strdup("."); }
int  nv_plat_chdir(const char *p) { wchar_t *w = wide(p); BOOL ok = SetCurrentDirectoryW(w); free(w); return ok ? 0 : -1; }
char nv_plat_path_sep(void) { return '\\'; }
char **nv_plat_list_dir(const char *path, int64_t *count) {
    size_t n = strlen(path); char *pat = malloc(n + 3); memcpy(pat, path, n); memcpy(pat + n, "\\*", 3);
    wchar_t *w = wide(pat); free(pat);
    WIN32_FIND_DATAW fd; HANDLE h = FindFirstFileW(w, &fd); free(w); *count = 0;
    if (h == INVALID_HANDLE_VALUE) return NULL;
    int64_t cap = 16; char **names = malloc((size_t)cap * sizeof *names);
    do {
        if (!wcscmp(fd.cFileName, L".") || !wcscmp(fd.cFileName, L"..")) continue;
        if (*count == cap) { cap *= 2; names = realloc(names, (size_t)cap * sizeof *names); }
        names[(*count)++] = narrow(fd.cFileName);
    } while (FindNextFileW(h, &fd));
    FindClose(h);
    return names;
}

char *nv_plat_getenv(const char *n) {
    wchar_t *w = wide(n); wchar_t b[32767]; DWORD k = GetEnvironmentVariableW(w, b, 32767); free(w);
    return k ? narrow(b) : NULL;
}
int nv_plat_setenv(const char *n, const char *v) { wchar_t *wn = wide(n), *wv = wide(v); BOOL ok = SetEnvironmentVariableW(wn, wv); free(wn); free(wv); return ok ? 0 : -1; }
int64_t nv_plat_pid(void) { return (int64_t)GetCurrentProcessId(); }
char *nv_plat_capture(const char *cmd, int *exit_code) {
    FILE *f = _popen(cmd, "r");
    if (!f) { if (exit_code) *exit_code = -1; return NULL; }
    size_t cap = 4096, len = 0; char *buf = malloc(cap);
    for (size_t n; (n = fread(buf + len, 1, cap - len - 1, f)) > 0; ) { len += n; if (len + 1 >= cap) { cap *= 2; buf = realloc(buf, cap); } }
    buf[len] = 0;
    int st = _pclose(f);
    if (exit_code) *exit_code = st;
    return buf;
}

uint64_t nv_plat_entropy(void) {
    uint64_t v = 0;
    if (BCryptGenRandom(NULL, (PUCHAR)&v, sizeof v, BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0) v = (uint64_t)nv_plat_mono_ns();
    return v;
}

/* ── pages ──────────────────────────────────────────────────────────────── */

void *nv_plat_pages_alloc(int64_t bytes) { return VirtualAlloc(NULL, (SIZE_T)bytes, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE); }
void nv_plat_pages_free(void *p, int64_t bytes) { (void)bytes; if (p) VirtualFree(p, 0, MEM_RELEASE); }

#endif
