/* nv_platform_posix.c — macOS, Linux and other POSIX systems. */
#if !defined(_WIN32)
#define _POSIX_C_SOURCE 200809L
#define _DARWIN_C_SOURCE
#define _DEFAULT_SOURCE
#define _GNU_SOURCE
#include "nv_platform.h"
#include <dirent.h>
#include <errno.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>

int64_t nv_atomic_add(int64_t *p, int64_t delta) { return __atomic_add_fetch(p, delta, __ATOMIC_SEQ_CST); }

int64_t nv_plat_wall_ms(void) { struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts); return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000; }
int64_t nv_plat_mono_ns(void) { struct timespec ts; clock_gettime(CLOCK_MONOTONIC, &ts); return (int64_t)ts.tv_sec * 1000000000 + ts.tv_nsec; }
void nv_plat_sleep_ms(int64_t ms) {
    if (ms <= 0) return;
    struct timespec ts = { (time_t)(ms / 1000), (long)(ms % 1000) * 1000000 };
    while (nanosleep(&ts, &ts) == -1 && errno == EINTR) {}
}

struct NvMutex  { pthread_mutex_t m; };
struct NvCond   { pthread_cond_t c; };

/* ── threads, and stopping them ─────────────────────────────────────────────
 * Every thread has a record in g_threads, from the call that starts it until
 * its function returns. To stop the world the collector sends SIGUSR2 to each
 * running thread; the handler notes where its stack ends, reports in, and
 * sleeps until the world resumes. The registers of the interrupted code are in
 * the signal frame, which lies on the thread's own stack above the handler. */

enum { T_STARTING, T_RUNNING, T_DONE };
struct NvThread {
    pthread_t created, self;
    void (*fn)(void *); void *arg;          /* arg is a root while the thread lives */
    void *stack_base;
    void *volatile stack_top;               /* set by the handler */
    _Atomic long acked;                     /* the stop this thread has answered */
    int state; bool detached, signalled;
    struct NvThread *next, *prev;
};
static pthread_mutex_t g_world = PTHREAD_MUTEX_INITIALIZER;     /* guards g_threads; held while the world is stopped */
static NvThread *g_threads;
static NvThread g_main_thread;
static _Thread_local NvThread *t_self;
static _Atomic long g_stop_count, g_stopped;                    /* g_stopped: the stop in force, or 0 */

static void *stack_base_of_self(void) {
#if defined(__APPLE__)
    return pthread_get_stackaddr_np(pthread_self());
#else
    pthread_attr_t a; void *lo = NULL; size_t n = 0;
    if (pthread_getattr_np(pthread_self(), &a) != 0) return NULL;
    pthread_attr_getstack(&a, &lo, &n);
    pthread_attr_destroy(&a);
    return (char *)lo + n;
#endif
}
static void link_thread(NvThread *t) { t->prev = NULL; t->next = g_threads; if (g_threads) g_threads->prev = t; g_threads = t; }
static void unlink_thread(NvThread *t) {
    if (t->prev) t->prev->next = t->next; else g_threads = t->next;
    if (t->next) t->next->prev = t->prev;
}

static void on_suspend(int sig) {
    (void)sig;
    int saved = errno;
    NvThread *me = t_self;
    if (me) {
        volatile uintptr_t here = 0;
        long stop = atomic_load(&g_stopped);
        me->stack_top = (void *)&here;
        atomic_store(&me->acked, stop);
        while (stop != 0 && atomic_load(&g_stopped) == stop) { struct timespec ts = { 0, 50000 }; nanosleep(&ts, NULL); }
    }
    errno = saved;
}

void nv_plat_world_init(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_suspend;
    sa.sa_flags = SA_RESTART;
    sigfillset(&sa.sa_mask);
    sigaction(SIGUSR2, &sa, NULL);
    pthread_mutex_lock(&g_world);
    if (!t_self) {
        NvThread *t = &g_main_thread;
        t->self = pthread_self(); t->stack_base = stack_base_of_self(); t->state = T_RUNNING;
        t_self = t;
        link_thread(t);
    }
    pthread_mutex_unlock(&g_world);
}
void *nv_plat_stack_base(void) { return t_self ? t_self->stack_base : NULL; }

void nv_plat_world_stop(void) {
    pthread_mutex_lock(&g_world);
    long stop = atomic_fetch_add(&g_stop_count, 1) + 1;
    atomic_store(&g_stopped, stop);
    NvThread *me = t_self;
    for (NvThread *t = g_threads; t; t = t->next) {
        t->signalled = t != me && t->state == T_RUNNING && pthread_kill(t->self, SIGUSR2) == 0;
    }
    for (NvThread *t = g_threads; t; t = t->next) {
        if (!t->signalled) continue;
        while (atomic_load(&t->acked) != stop) { struct timespec ts = { 0, 20000 }; nanosleep(&ts, NULL); }
    }
}
void nv_plat_world_roots(void (*visit)(void *lo, void *hi)) {
    for (NvThread *t = g_threads; t; t = t->next) {
        visit((void *)&t->arg, (void *)(&t->arg + 1));
        if (t->signalled && t->stack_base) visit(t->stack_top, t->stack_base);
    }
}
void nv_plat_world_resume(void) {
    atomic_store(&g_stopped, 0);
    pthread_mutex_unlock(&g_world);
}

static void *tramp(void *p) {
    NvThread *t = p;
    void *base = stack_base_of_self();
    t_self = t;
    pthread_mutex_lock(&g_world);
    t->self = pthread_self(); t->stack_base = base; t->state = T_RUNNING;
    pthread_mutex_unlock(&g_world);
    t->fn(t->arg);
    nv_thread_exiting();
    pthread_mutex_lock(&g_world);
    unlink_thread(t);
    t->state = T_DONE;
    bool detached = t->detached;
    pthread_mutex_unlock(&g_world);
    t_self = NULL;
    if (detached) free(t);
    return NULL;
}
NvThread *nv_plat_thread_start(void (*fn)(void *), void *arg) {
    NvThread *t = calloc(1, sizeof *t);
    if (!t) return NULL;
    t->fn = fn; t->arg = arg; t->state = T_STARTING;
    pthread_mutex_lock(&g_world);
    link_thread(t);
    pthread_mutex_unlock(&g_world);
    if (pthread_create(&t->created, NULL, tramp, t) != 0) {
        pthread_mutex_lock(&g_world);
        unlink_thread(t);
        pthread_mutex_unlock(&g_world);
        free(t);
        return NULL;
    }
    return t;
}
void nv_plat_thread_join(NvThread *t)   { if (t) { pthread_join(t->created, NULL); free(t); } }
void nv_plat_thread_detach(NvThread *t) {
    if (!t) return;
    pthread_detach(t->created);
    pthread_mutex_lock(&g_world);
    bool done = t->state == T_DONE;
    t->detached = true;
    pthread_mutex_unlock(&g_world);
    if (done) free(t);
}
int  nv_plat_cpu_count(void) { long n = sysconf(_SC_NPROCESSORS_ONLN); return n > 0 ? (int)n : 1; }
void nv_plat_mutex_free(NvMutex *m) { if (m) { pthread_mutex_destroy(&m->m); free(m); } }
void nv_plat_cond_free(NvCond *c)   { if (c) { pthread_cond_destroy(&c->c); free(c); } }
NvMutex *nv_plat_mutex_new(void) { NvMutex *m = malloc(sizeof *m); pthread_mutex_init(&m->m, NULL); return m; }
void nv_plat_mutex_lock(NvMutex *m)   { pthread_mutex_lock(&m->m); }
void nv_plat_mutex_unlock(NvMutex *m) { pthread_mutex_unlock(&m->m); }
NvCond *nv_plat_cond_new(void) { NvCond *c = malloc(sizeof *c); pthread_cond_init(&c->c, NULL); return c; }
void nv_plat_cond_wait(NvCond *c, NvMutex *m) { pthread_cond_wait(&c->c, &m->m); }
bool nv_plat_cond_wait_ms(NvCond *c, NvMutex *m, int64_t ms) {
    struct timespec ts; clock_gettime(CLOCK_REALTIME, &ts);
    ts.tv_sec += ms / 1000; ts.tv_nsec += (ms % 1000) * 1000000;
    if (ts.tv_nsec >= 1000000000) { ts.tv_sec++; ts.tv_nsec -= 1000000000; }
    return pthread_cond_timedwait(&c->c, &m->m, &ts) == 0;
}
void nv_plat_cond_signal(NvCond *c)    { pthread_cond_signal(&c->c); }
void nv_plat_cond_broadcast(NvCond *c) { pthread_cond_broadcast(&c->c); }

bool nv_plat_exists(const char *p)  { struct stat st; return stat(p, &st) == 0; }
bool nv_plat_is_file(const char *p) { struct stat st; return stat(p, &st) == 0 && S_ISREG(st.st_mode); }
bool nv_plat_is_dir(const char *p)  { struct stat st; return stat(p, &st) == 0 && S_ISDIR(st.st_mode); }
int  nv_plat_mkdir(const char *p)   { return mkdir(p, 0777) == 0 ? 0 : -1; }
int  nv_plat_remove(const char *p)  { return (nv_plat_is_dir(p) ? rmdir(p) : unlink(p)) == 0 ? 0 : -1; }
int  nv_plat_rename(const char *a, const char *b) { return rename(a, b) == 0 ? 0 : -1; }
int64_t nv_plat_file_size(const char *p) { struct stat st; return stat(p, &st) == 0 ? (int64_t)st.st_size : -1; }
char *nv_plat_cwd(void) { char b[4096]; return getcwd(b, sizeof b) ? strdup(b) : strdup("."); }
int  nv_plat_chdir(const char *p) { return chdir(p) == 0 ? 0 : -1; }
char nv_plat_path_sep(void) { return '/'; }
char **nv_plat_list_dir(const char *path, int64_t *count) {
    DIR *d = opendir(path); *count = 0;
    if (!d) return NULL;
    int64_t cap = 16; char **names = malloc((size_t)cap * sizeof *names);
    for (struct dirent *e; (e = readdir(d)); ) {
        if (!strcmp(e->d_name, ".") || !strcmp(e->d_name, "..")) continue;
        if (*count == cap) { cap *= 2; names = realloc(names, (size_t)cap * sizeof *names); }
        names[(*count)++] = strdup(e->d_name);
    }
    closedir(d);
    return names;
}

char *nv_plat_getenv(const char *n) { const char *v = getenv(n); return v ? strdup(v) : NULL; }
int   nv_plat_setenv(const char *n, const char *v) { return setenv(n, v, 1); }
int64_t nv_plat_pid(void) { return (int64_t)getpid(); }
char *nv_plat_capture(const char *cmd, int *exit_code) {
    FILE *f = popen(cmd, "r");
    if (!f) { if (exit_code) *exit_code = -1; return NULL; }
    size_t cap = 4096, len = 0; char *buf = malloc(cap);
    for (size_t n; (n = fread(buf + len, 1, cap - len - 1, f)) > 0; ) { len += n; if (len + 1 >= cap) { cap *= 2; buf = realloc(buf, cap); } }
    buf[len] = 0;
    int st = pclose(f);
    if (exit_code) *exit_code = WIFEXITED(st) ? WEXITSTATUS(st) : -1;
    return buf;
}

uint64_t nv_plat_entropy(void) {
    uint64_t v = 0; FILE *f = fopen("/dev/urandom", "rb");
    if (f) { if (fread(&v, sizeof v, 1, f) != 1) v = 0; fclose(f); }
    if (!v) v = (uint64_t)nv_plat_mono_ns() ^ ((uint64_t)getpid() << 32);
    return v;
}

/* ── pages ──────────────────────────────────────────────────────────────── */

void *nv_plat_pages_alloc(int64_t bytes) {
    void *p = mmap(NULL, (size_t)bytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANON, -1, 0);
    return p == MAP_FAILED ? NULL : p;
}
void nv_plat_pages_free(void *p, int64_t bytes) { if (p) munmap(p, (size_t)bytes); }

#endif
