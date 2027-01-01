/* nv_platform_win32.c — Windows. Written against the Win32 API; not yet built
 * or tested (see docs/status.md, Platforms). */
#if defined(_WIN32)
#define WIN32_LEAN_AND_MEAN
#include "nv_platform.h"
#include <winsock2.h>
#include <ws2tcpip.h>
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
/* Windows keeps one right of the nine, whether a file may be written: the others are given as a file's usually are. */
int64_t nv_plat_file_mode(const char *p) {
    DWORD a = attrs(p);
    if (a == INVALID_FILE_ATTRIBUTES) return -1;
    if (a & FILE_ATTRIBUTE_DIRECTORY) return 0755;
    return a & FILE_ATTRIBUTE_READONLY ? 0444 : 0644;
}
int  nv_plat_chmod(const char *p, int64_t mode) {
    DWORD a = attrs(p);
    if (a == INVALID_FILE_ATTRIBUTES) return -1;
    a = mode & 0200 ? a & ~(DWORD)FILE_ATTRIBUTE_READONLY : a | FILE_ATTRIBUTE_READONLY;
    wchar_t *w = wide(p); BOOL ok = SetFileAttributesW(w, a); free(w); return ok ? 0 : -1;
}
/* A time of the file system counts 100 ns from 1601; 11644473600 seconds lie between that and 1970. */
int64_t nv_plat_file_mtime(const char *p) {
    wchar_t *w = wide(p); WIN32_FILE_ATTRIBUTE_DATA d; BOOL ok = GetFileAttributesExW(w, GetFileExInfoStandard, &d); free(w);
    if (!ok) return INT64_MIN;
    uint64_t t = ((uint64_t)d.ftLastWriteTime.dwHighDateTime << 32) | d.ftLastWriteTime.dwLowDateTime;
    return (int64_t)(t / 10000000) - 11644473600LL;
}
int  nv_plat_set_mtime(const char *p, int64_t seconds) {
    wchar_t *w = wide(p);
    HANDLE h = CreateFileW(w, FILE_WRITE_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE, NULL, OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS, NULL);
    free(w);
    if (h == INVALID_HANDLE_VALUE) return -1;
    uint64_t t = (uint64_t)(seconds + 11644473600LL) * 10000000;
    FILETIME ft; ft.dwLowDateTime = (DWORD)t; ft.dwHighDateTime = (DWORD)(t >> 32);
    BOOL ok = SetFileTime(h, NULL, NULL, &ft); CloseHandle(h); return ok ? 0 : -1;
}
/* A link needs a right that an ordinary user has only in developer mode: without it this fails, and says so by -1. */
int  nv_plat_symlink(const char *target, const char *link) {
    wchar_t *wt = wide(target), *wl = wide(link);
    DWORD flags = 0x2 /* SYMBOLIC_LINK_FLAG_ALLOW_UNPRIVILEGED_CREATE */ | (nv_plat_is_dir(target) ? 0x1 /* a directory */ : 0);
    BOOL ok = CreateSymbolicLinkW(wl, wt, flags); free(wt); free(wl); return ok ? 0 : -1;
}
/* What a link names is not read here. */
char *nv_plat_readlink(const char *p) { (void)p; return NULL; }
bool nv_plat_is_link(const char *p) { DWORD a = attrs(p); return a != INVALID_FILE_ATTRIBUTES && (a & FILE_ATTRIBUTE_REPARSE_POINT); }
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
char *nv_plat_exe_path(void) {
    char raw[4096];
    DWORD n = GetModuleFileNameA(NULL, raw, sizeof raw);
    return n > 0 && n < sizeof raw ? _strdup(raw) : NULL;
}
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

/* ── sockets (Winsock; link with ws2_32) ────────────────────────────────────
 * As in the POSIX file: every socket is non-blocking and every wait is a poll. */

static _Thread_local char t_net_reason[160];
static int64_t net_fail(int e) {
    snprintf(t_net_reason, sizeof t_net_reason, "Winsock error %d", e);
    switch (e) {
        case WSAETIMEDOUT: return NV_NET_TIMEOUT;
        case WSAECONNREFUSED: return NV_NET_REFUSED;
        case WSAEADDRINUSE: return NV_NET_IN_USE;
        case WSAECONNRESET: case WSAECONNABORTED: case WSAENOTCONN: case WSAESHUTDOWN: case WSAENOTSOCK: return NV_NET_CLOSED;
        default: return NV_NET_OTHER;
    }
}
const char *nv_plat_net_reason(void) { return t_net_reason; }
static bool net_start(void) {
    static volatile LONG started;
    if (!started) { WSADATA d; if (WSAStartup(MAKEWORD(2, 2), &d) != 0) return false; InterlockedExchange(&started, 1); }
    return true;
}
/* 1 when the socket can be read (or written), 0 when the time is up, -1 with WSAGetLastError. */
static int net_wait(SOCKET s, short events, int64_t timeout_ms) {
    WSAPOLLFD p = { s, events, 0 };
    int r = WSAPoll(&p, 1, timeout_ms < 0 ? -1 : timeout_ms > 2000000000 ? 2000000000 : (int)timeout_ms);
    return r > 0 ? 1 : r;
}
static void net_prepare(SOCKET s) { u_long on = 1; ioctlsocket(s, FIONBIO, &on); }
static void net_no_delay(SOCKET s) { BOOL on = TRUE; setsockopt(s, IPPROTO_TCP, TCP_NODELAY, (const char *)&on, sizeof on); }
static struct addrinfo *net_resolve(const char *host, int port, bool passive) {
    struct addrinfo hints, *found = NULL; char service[16];
    if (!net_start()) { snprintf(t_net_reason, sizeof t_net_reason, "Winsock did not start"); return NULL; }
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC; hints.ai_socktype = SOCK_STREAM; hints.ai_flags = passive ? AI_PASSIVE : 0;
    snprintf(service, sizeof service, "%d", port);
    int r = getaddrinfo(host && *host ? host : NULL, service, &hints, &found);
    if (r != 0) { snprintf(t_net_reason, sizeof t_net_reason, "Winsock error %d", r); return NULL; }
    return found;
}

int64_t nv_plat_net_connect(const char *host, int port, int64_t timeout_ms) {
    struct addrinfo *found = net_resolve(host, port, false);
    if (!found) return NV_NET_UNKNOWN_HOST;
    int64_t result = NV_NET_OTHER;
    for (struct addrinfo *a = found; a; a = a->ai_next) {
        SOCKET s = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (s == INVALID_SOCKET) { result = net_fail(WSAGetLastError()); continue; }
        net_prepare(s);
        int e = connect(s, a->ai_addr, (int)a->ai_addrlen) == 0 ? 0 : WSAGetLastError();
        if (e == WSAEWOULDBLOCK) {
            int w = net_wait(s, POLLWRNORM, timeout_ms);
            int n = sizeof e;
            if (w == 0) e = WSAETIMEDOUT;
            else if (w < 0) e = WSAGetLastError();
            else if (getsockopt(s, SOL_SOCKET, SO_ERROR, (char *)&e, &n) != 0) e = WSAGetLastError();
        }
        if (e == 0) { net_no_delay(s); freeaddrinfo(found); return (int64_t)s; }
        closesocket(s);
        result = net_fail(e);
    }
    freeaddrinfo(found);
    return result;
}
int64_t nv_plat_net_listen(const char *host, int port, int backlog) {
    struct addrinfo *found = net_resolve(host, port, true);
    if (!found) return NV_NET_UNKNOWN_HOST;
    int64_t result = NV_NET_OTHER;
    for (struct addrinfo *a = found; a; a = a->ai_next) {
        SOCKET s = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (s == INVALID_SOCKET) { result = net_fail(WSAGetLastError()); continue; }
        net_prepare(s);
        if (bind(s, a->ai_addr, (int)a->ai_addrlen) == 0 && listen(s, backlog > 0 ? backlog : 128) == 0) { freeaddrinfo(found); return (int64_t)s; }
        result = net_fail(WSAGetLastError());
        closesocket(s);
    }
    freeaddrinfo(found);
    return result;
}
int64_t nv_plat_net_accept(int64_t listener, int64_t timeout_ms) {
    for (;;) {
        int w = net_wait((SOCKET)listener, POLLRDNORM, timeout_ms);
        if (w == 0) return net_fail(WSAETIMEDOUT);
        if (w < 0) return net_fail(WSAGetLastError());
        SOCKET s = accept((SOCKET)listener, NULL, NULL);
        if (s != INVALID_SOCKET) { net_prepare(s); net_no_delay(s); return (int64_t)s; }
        int e = WSAGetLastError();
        if (e != WSAEWOULDBLOCK && e != WSAECONNRESET) return net_fail(e);
    }
}
int64_t nv_plat_net_read(int64_t s, void *buf, int64_t n, int64_t timeout_ms) {
    for (;;) {
        int got = recv((SOCKET)s, (char *)buf, n > 1 << 30 ? 1 << 30 : (int)n, 0);
        if (got >= 0) return got;
        int e = WSAGetLastError();
        if (e != WSAEWOULDBLOCK) return net_fail(e);
        int w = net_wait((SOCKET)s, POLLRDNORM, timeout_ms);
        if (w == 0) return net_fail(WSAETIMEDOUT);
        if (w < 0) return net_fail(WSAGetLastError());
    }
}
int64_t nv_plat_net_write(int64_t s, const void *buf, int64_t n, int64_t timeout_ms) {
    for (int64_t done = 0; done < n; ) {
        int64_t rest = n - done;
        int put = send((SOCKET)s, (const char *)buf + done, rest > 1 << 30 ? 1 << 30 : (int)rest, 0);
        if (put >= 0) { done += put; continue; }
        int e = WSAGetLastError();
        if (e != WSAEWOULDBLOCK) return net_fail(e);
        int w = net_wait((SOCKET)s, POLLWRNORM, timeout_ms);
        if (w == 0) return net_fail(WSAETIMEDOUT);
        if (w < 0) return net_fail(WSAGetLastError());
    }
    return n;
}
void nv_plat_net_finish(int64_t s) { shutdown((SOCKET)s, SD_SEND); }
void nv_plat_net_close(int64_t s)  { closesocket((SOCKET)s); }
static bool net_name(int64_t s, bool remote, struct sockaddr_storage *a) {
    int n = sizeof *a;
    return (remote ? getpeername((SOCKET)s, (struct sockaddr *)a, &n) : getsockname((SOCKET)s, (struct sockaddr *)a, &n)) == 0;
}
int nv_plat_net_port(int64_t s) {
    struct sockaddr_storage a;
    if (!net_name(s, false, &a)) return -1;
    return a.ss_family == AF_INET6 ? ntohs(((struct sockaddr_in6 *)&a)->sin6_port) : ntohs(((struct sockaddr_in *)&a)->sin_port);
}
char *nv_plat_net_address(int64_t s, bool remote) {
    struct sockaddr_storage a; char host[64], out[96];
    if (!net_name(s, remote, &a)) return NULL;
    if (a.ss_family == AF_INET6) {
        struct sockaddr_in6 *v6 = (struct sockaddr_in6 *)&a;
        if (!inet_ntop(AF_INET6, &v6->sin6_addr, host, sizeof host)) return NULL;
        snprintf(out, sizeof out, "[%s]:%d", host, ntohs(v6->sin6_port));
    } else {
        struct sockaddr_in *v4 = (struct sockaddr_in *)&a;
        if (!inet_ntop(AF_INET, &v4->sin_addr, host, sizeof host)) return NULL;
        snprintf(out, sizeof out, "%s:%d", host, ntohs(v4->sin_port));
    }
    return _strdup(out);
}

bool nv_plat_random(void *buffer, int64_t count) {
    return BCryptGenRandom(NULL, (PUCHAR)buffer, (ULONG)count, BCRYPT_USE_SYSTEM_PREFERRED_RNG) == 0;
}

uint64_t nv_plat_entropy(void) {
    uint64_t v = 0;
    if (BCryptGenRandom(NULL, (PUCHAR)&v, sizeof v, BCRYPT_USE_SYSTEM_PREFERRED_RNG) != 0) v = (uint64_t)nv_plat_mono_ns();
    return v;
}

/* ── pages ──────────────────────────────────────────────────────────────── */

void *nv_plat_pages_alloc(int64_t bytes) { return VirtualAlloc(NULL, (SIZE_T)bytes, MEM_COMMIT | MEM_RESERVE, PAGE_READWRITE); }
void nv_plat_pages_free(void *p, int64_t bytes) { (void)bytes; if (p) VirtualFree(p, 0, MEM_RELEASE); }

/* ── standard output ────────────────────────────────────────────────────────
 * Written out at once, each time: right, and slower than the thread of the POSIX file for a program
 * that prints very many lines. Nothing has been run here (ADR-011). */
void nv_plat_out_written(void) { fflush(stdout); }

/* ── signals ────────────────────────────────────────────────────────────────
 * Windows has no signals. What it has that a program is told in the same way is what its console
 * says: Ctrl-C (the interrupt), Ctrl-Break (quit), the window being closed (hangup), and the user
 * logging off or the machine shutting down (terminate). The console calls on_console on a thread
 * it makes for the purpose, which may lock and wake as any thread may. */
static volatile LONG64 g_sig_arrived[NV_SIG_COUNT];
static volatile LONG g_sig_what[NV_SIG_COUNT];           /* NV_SIG_KEEP + 1 and so on; 0 is the system's own way */
static CRITICAL_SECTION g_sig_lock;
static CONDITION_VARIABLE g_sig_came;
static INIT_ONCE g_sig_once = INIT_ONCE_STATIC_INIT;

static void signal_arrived(int sig) {
    EnterCriticalSection(&g_sig_lock);
    g_sig_arrived[sig]++;
    WakeAllConditionVariable(&g_sig_came);
    LeaveCriticalSection(&g_sig_lock);
}
static BOOL WINAPI on_console(DWORD kind) {
    int sig = kind == CTRL_C_EVENT ? NV_SIG_INTERRUPT : kind == CTRL_BREAK_EVENT ? NV_SIG_QUIT : kind == CTRL_CLOSE_EVENT ? NV_SIG_HANGUP : NV_SIG_TERMINATE;
    LONG what = g_sig_what[sig];
    if (what == NV_SIG_IGNORE + 1) return TRUE;
    if (what != NV_SIG_KEEP + 1) return FALSE;          /* the system's own way: the process ends */
    signal_arrived(sig);
    return TRUE;
}
static BOOL CALLBACK signal_begin(PINIT_ONCE once, PVOID arg, PVOID *out) {
    (void)once; (void)arg; (void)out;
    InitializeCriticalSection(&g_sig_lock);
    InitializeConditionVariable(&g_sig_came);
    return SetConsoleCtrlHandler(on_console, TRUE);
}
static bool signal_known(int sig) { return sig == NV_SIG_INTERRUPT || sig == NV_SIG_TERMINATE || sig == NV_SIG_HANGUP || sig == NV_SIG_QUIT; }
bool nv_plat_signal_set(int sig, int what) {
    if (!signal_known(sig)) return false;
    if (!InitOnceExecuteOnce(&g_sig_once, signal_begin, NULL, NULL)) return false;
    InterlockedExchange(&g_sig_what[sig], what == NV_SIG_DEFAULT ? 0 : what + 1);
    return true;
}
int64_t nv_plat_signal_count(int sig) { return sig < 0 || sig >= NV_SIG_COUNT ? 0 : (int64_t)g_sig_arrived[sig]; }
int nv_plat_signal_wait(int64_t *seen, int64_t timeout_ms) {
    if (!InitOnceExecuteOnce(&g_sig_once, signal_begin, NULL, NULL)) return -1;
    ULONGLONG until = GetTickCount64() + (ULONGLONG)(timeout_ms > 0 ? timeout_ms : 0);
    EnterCriticalSection(&g_sig_lock);
    for (;;) {
        for (int i = 0; i < NV_SIG_COUNT; i++) {
            if (seen[i] < 0 || g_sig_arrived[i] <= seen[i]) continue;
            seen[i]++;
            LeaveCriticalSection(&g_sig_lock);
            return i;
        }
        ULONGLONG now = GetTickCount64();
        if (timeout_ms >= 0 && now >= until) break;
        SleepConditionVariableCS(&g_sig_came, &g_sig_lock, timeout_ms < 0 ? INFINITE : (DWORD)(until - now));
    }
    LeaveCriticalSection(&g_sig_lock);
    return -1;
}
/* To this process, a signal that is kept arrives as if the console had said it, and one that is not ends
   it. Another process can only be ended. */
bool nv_plat_signal_send(int64_t pid, int sig) {
    if (sig < 0 || sig >= NV_SIG_COUNT) return false;
    if (pid == (int64_t)GetCurrentProcessId()) {
        if (signal_known(sig) && g_sig_what[sig] == NV_SIG_IGNORE + 1) return true;
        if (signal_known(sig) && g_sig_what[sig] == NV_SIG_KEEP + 1) { signal_arrived(sig); return true; }
        if (sig == NV_SIG_KILL || signal_known(sig)) ExitProcess(3);
        return false;
    }
    if (sig != NV_SIG_KILL && sig != NV_SIG_TERMINATE) return false;
    HANDLE h = OpenProcess(PROCESS_TERMINATE, FALSE, (DWORD)pid);
    if (!h) return false;
    BOOL ok = TerminateProcess(h, 1);
    CloseHandle(h);
    return ok != 0;
}

#endif
