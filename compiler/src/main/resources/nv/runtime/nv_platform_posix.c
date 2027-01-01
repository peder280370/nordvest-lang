/* nv_platform_posix.c — macOS, Linux and other POSIX systems. */
#if !defined(_WIN32)
#define _POSIX_C_SOURCE 200809L
#define _DARWIN_C_SOURCE
#define _DEFAULT_SOURCE
#define _GNU_SOURCE
#include "nv_platform.h"
#include <dirent.h>
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <netdb.h>
#include <netinet/in.h>
#include <netinet/tcp.h>
#include <poll.h>
#include <pthread.h>
#include <signal.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/mman.h>
#include <sys/socket.h>
#include <sys/stat.h>
#include <sys/time.h>
#include <sys/wait.h>
#include <time.h>
#include <unistd.h>
#if defined(__APPLE__)
#include <mach-o/dyld.h>
#endif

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
    pthread_t self;
    pthread_mutex_t ending; pthread_cond_t ended;   /* for the thread that waits for this one */
    void (*fn)(void *); void *arg;          /* arg is a root while the thread lives */
    void *stack_base;
    void *volatile stack_top;               /* set by the handler */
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

/* A stopped thread says so by a byte into g_acks, which the collector reads one of for each thread it
   stopped, and then sleeps until the stop it answered is over: the collector changes g_stopped and sends
   it SIGUSR1, which is let in only while it sleeps (sigsuspend), so the news cannot slip past between the
   look and the sleep. Nothing wakes only to look. (Threads that looked, every 50 µs, took the processor
   from the collector they waited for: with a collection at every allocation and the machine busy, a
   program was a hundred times slower.) A SIGUSR1 that comes late, for a stop already over, wakes a
   thread that looks again and sleeps on. */
static int g_acks[2] = { -1, -1 };
static int g_signalled;                                         /* how many threads the stop in force stopped */

static void release(NvThread *t) { pthread_mutex_destroy(&t->ending); pthread_cond_destroy(&t->ended); free(t); }

static void on_resume(int sig) { (void)sig; }

static void on_suspend(int sig) {
    (void)sig;
    int saved = errno;
    NvThread *me = t_self;
    if (me) {
        volatile uintptr_t here = 0;
        long stop = atomic_load(&g_stopped);
        char b = 0;
        sigset_t wake;
        sigfillset(&wake); sigdelset(&wake, SIGUSR1);
        me->stack_top = (void *)&here;
        while (write(g_acks[1], &b, 1) < 0 && errno == EINTR) { }
        while (stop != 0 && atomic_load(&g_stopped) == stop) sigsuspend(&wake);
    }
    errno = saved;
}

void nv_plat_world_init(void) {
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = on_suspend;
    sa.sa_flags = SA_RESTART;
    sigfillset(&sa.sa_mask);
    if (g_acks[0] < 0 && pipe(g_acks) != 0) { perror("nordvest: no pipe for the collector"); abort(); }
    for (int i = 0; i < 2; i++) fcntl(g_acks[i], F_SETFD, FD_CLOEXEC);
    sigaction(SIGUSR2, &sa, NULL);
    sa.sa_handler = on_resume;
    sigaction(SIGUSR1, &sa, NULL);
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
    atomic_store(&g_stopped, atomic_fetch_add(&g_stop_count, 1) + 1);
    NvThread *me = t_self;
    g_signalled = 0;
    for (NvThread *t = g_threads; t; t = t->next) {
        t->signalled = t != me && t->state == T_RUNNING && pthread_kill(t->self, SIGUSR2) == 0;
        if (t->signalled) g_signalled++;
    }
    /* Each stopped thread has set its stack_top before its byte. */
    for (int i = 0; i < g_signalled; i++) { char b; while (read(g_acks[0], &b, 1) < 0 && errno == EINTR) { } }
}
void nv_plat_world_roots(void (*visit)(void *lo, void *hi)) {
    for (NvThread *t = g_threads; t; t = t->next) {
        visit((void *)&t->arg, (void *)(&t->arg + 1));
        if (t->signalled && t->stack_base) visit(t->stack_top, t->stack_base);
    }
}
void nv_plat_world_resume(void) {
    atomic_store(&g_stopped, 0);
    for (NvThread *t = g_threads; t; t = t->next) if (t->signalled) pthread_kill(t->self, SIGUSR1);
    g_signalled = 0;
    pthread_mutex_unlock(&g_world);
}

/* The collector's signal is kept out of the system's own thread functions. A thread stopped inside
   pthread_create, pthread_detach or its own exit holds the lock of the system's list of threads, and
   the collector, which needs that lock for pthread_kill, would wait for it for ever. So a thread is
   made with the signal blocked (and starts with it blocked, until it is in g_threads as running),
   is out of g_threads, where the collector finds whom to stop, before it ends, and is never joined
   or detached by the system: every thread is made detached,
   and nv_plat_thread_join waits on a condition that the thread signals as the last thing it does. */
static void stops(int how) {
    sigset_t s;
    sigemptyset(&s); sigaddset(&s, SIGUSR2);
    pthread_sigmask(how, &s, NULL);
}

static void *tramp(void *p) {
    NvThread *t = p;
    void *base = stack_base_of_self();
    t_self = t;
    pthread_mutex_lock(&g_world);
    t->self = pthread_self(); t->stack_base = base; t->state = T_RUNNING;
    pthread_mutex_unlock(&g_world);
    stops(SIG_UNBLOCK);
    t->fn(t->arg);
    nv_thread_exiting();
    pthread_mutex_lock(&g_world);           /* a stop in force is answered here; none comes after */
    unlink_thread(t);
    pthread_mutex_unlock(&g_world);
    t_self = NULL;
    pthread_mutex_lock(&t->ending);
    t->state = T_DONE;
    bool detached = t->detached;
    pthread_cond_broadcast(&t->ended);
    pthread_mutex_unlock(&t->ending);       /* a thread that waited may free t from here on */
    if (detached) release(t);
    return NULL;
}
NvThread *nv_plat_thread_start(void (*fn)(void *), void *arg) {
    NvThread *t = calloc(1, sizeof *t);
    if (!t) return NULL;
    t->fn = fn; t->arg = arg; t->state = T_STARTING;
    pthread_mutex_init(&t->ending, NULL); pthread_cond_init(&t->ended, NULL);
    pthread_mutex_lock(&g_world);
    link_thread(t);
    pthread_mutex_unlock(&g_world);
    pthread_attr_t detached;
    pthread_t made;
    pthread_attr_init(&detached);
    pthread_attr_setdetachstate(&detached, PTHREAD_CREATE_DETACHED);
    stops(SIG_BLOCK);
    int failed = pthread_create(&made, &detached, tramp, t);
    stops(SIG_UNBLOCK);
    pthread_attr_destroy(&detached);
    if (failed) {
        pthread_mutex_lock(&g_world);
        unlink_thread(t);
        pthread_mutex_unlock(&g_world);
        release(t);
        return NULL;
    }
    return t;
}
void nv_plat_thread_join(NvThread *t) {
    if (!t) return;
    pthread_mutex_lock(&t->ending);
    while (t->state != T_DONE) pthread_cond_wait(&t->ended, &t->ending);
    pthread_mutex_unlock(&t->ending);
    release(t);
}
void nv_plat_thread_detach(NvThread *t) {
    if (!t) return;
    pthread_mutex_lock(&t->ending);
    bool done = t->state == T_DONE;
    t->detached = true;
    pthread_mutex_unlock(&t->ending);
    if (done) release(t);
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
/* A link is removed as the link it is, whatever it leads to. */
int  nv_plat_remove(const char *p)  { struct stat st; return (lstat(p, &st) == 0 && S_ISDIR(st.st_mode) ? rmdir(p) : unlink(p)) == 0 ? 0 : -1; }
int  nv_plat_rename(const char *a, const char *b) { return rename(a, b) == 0 ? 0 : -1; }
int64_t nv_plat_file_size(const char *p) { struct stat st; return stat(p, &st) == 0 ? (int64_t)st.st_size : -1; }
int64_t nv_plat_file_mode(const char *p) { struct stat st; return stat(p, &st) == 0 ? (int64_t)(st.st_mode & 07777) : -1; }
int  nv_plat_chmod(const char *p, int64_t mode) { return chmod(p, (mode_t)(mode & 07777)) == 0 ? 0 : -1; }
int64_t nv_plat_file_mtime(const char *p) { struct stat st; return stat(p, &st) == 0 ? (int64_t)st.st_mtime : INT64_MIN; }
int  nv_plat_set_mtime(const char *p, int64_t seconds) {
    struct timeval tv[2]; tv[0].tv_sec = (time_t)seconds; tv[0].tv_usec = 0; tv[1] = tv[0];
    return utimes(p, tv) == 0 ? 0 : -1;
}
int  nv_plat_symlink(const char *target, const char *link) { return symlink(target, link) == 0 ? 0 : -1; }
char *nv_plat_readlink(const char *p) {
    char b[4096]; ssize_t n = readlink(p, b, sizeof b - 1);
    if (n < 0) return NULL;
    b[n] = 0; return strdup(b);
}
bool nv_plat_is_link(const char *p) { struct stat st; return lstat(p, &st) == 0 && S_ISLNK(st.st_mode); }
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

/* ── sockets ────────────────────────────────────────────────────────────────
 * Every socket is non-blocking and every wait is a poll, so that a timeout is
 * the same for connect, accept, read and write. The collector's signal ends a
 * poll early (EINTR): the wait then goes on for what is left of its time. */

static _Thread_local char t_net_reason[160];
static int64_t net_fail(int e) {
    snprintf(t_net_reason, sizeof t_net_reason, "%s", strerror(e));
    switch (e) {
        case ETIMEDOUT: return NV_NET_TIMEOUT;
        case ECONNREFUSED: return NV_NET_REFUSED;
        case EADDRINUSE: return NV_NET_IN_USE;
        case EPIPE: case ECONNRESET: case ECONNABORTED: case ENOTCONN: case EBADF: return NV_NET_CLOSED;
        default: return NV_NET_OTHER;
    }
}
const char *nv_plat_net_reason(void) { return t_net_reason; }

/* Waits until the socket can be read (or written). 1 when it can, 0 when the time is up, -1 with errno. */
static int net_wait(int fd, short events, int64_t timeout_ms) {
    int64_t end = timeout_ms < 0 ? 0 : nv_plat_mono_ns() / 1000000 + timeout_ms;
    for (;;) {
        int64_t left = timeout_ms < 0 ? -1 : end - nv_plat_mono_ns() / 1000000;
        if (timeout_ms >= 0 && left < 0) left = 0;
        struct pollfd p = { fd, events, 0 };
        int r = poll(&p, 1, left > 2000000000 ? 2000000000 : (int)left);
        if (r > 0) return 1;
        if (r == 0) return 0;
        if (errno != EINTR) return -1;
    }
}
static void net_prepare(int fd) {
    fcntl(fd, F_SETFL, fcntl(fd, F_GETFL, 0) | O_NONBLOCK);
    fcntl(fd, F_SETFD, FD_CLOEXEC);
#if defined(SO_NOSIGPIPE)
    int on = 1; setsockopt(fd, SOL_SOCKET, SO_NOSIGPIPE, &on, sizeof on);
#endif
}
static void net_no_delay(int fd) { int on = 1; setsockopt(fd, IPPROTO_TCP, TCP_NODELAY, &on, sizeof on); }
static struct addrinfo *net_resolve(const char *host, int port, bool passive) {
    struct addrinfo hints, *found = NULL; char service[16];
    memset(&hints, 0, sizeof hints);
    hints.ai_family = AF_UNSPEC; hints.ai_socktype = SOCK_STREAM; hints.ai_flags = passive ? AI_PASSIVE : 0;
    snprintf(service, sizeof service, "%d", port);
    int r = getaddrinfo(host && *host ? host : NULL, service, &hints, &found);
    if (r != 0) { snprintf(t_net_reason, sizeof t_net_reason, "%s", gai_strerror(r)); return NULL; }
    return found;
}

int64_t nv_plat_net_connect(const char *host, int port, int64_t timeout_ms) {
    struct addrinfo *found = net_resolve(host, port, false);
    if (!found) return NV_NET_UNKNOWN_HOST;
    int64_t result = NV_NET_OTHER;
    for (struct addrinfo *a = found; a; a = a->ai_next) {
        int fd = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (fd < 0) { result = net_fail(errno); continue; }
        net_prepare(fd);
        int r; do r = connect(fd, a->ai_addr, a->ai_addrlen); while (r < 0 && errno == EINTR);
        int e = r == 0 ? 0 : errno;
        if (e == EINPROGRESS) {
            int w = net_wait(fd, POLLOUT, timeout_ms);
            socklen_t n = sizeof e;
            if (w == 0) e = ETIMEDOUT;
            else if (w < 0) e = errno;
            else if (getsockopt(fd, SOL_SOCKET, SO_ERROR, &e, &n) < 0) e = errno;
        }
        if (e == 0) { net_no_delay(fd); freeaddrinfo(found); return fd; }
        close(fd);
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
        int fd = socket(a->ai_family, a->ai_socktype, a->ai_protocol);
        if (fd < 0) { result = net_fail(errno); continue; }
        net_prepare(fd);
        int on = 1; setsockopt(fd, SOL_SOCKET, SO_REUSEADDR, &on, sizeof on);
        if (bind(fd, a->ai_addr, a->ai_addrlen) == 0 && listen(fd, backlog > 0 ? backlog : 128) == 0) { freeaddrinfo(found); return fd; }
        result = net_fail(errno);
        close(fd);
    }
    freeaddrinfo(found);
    return result;
}
int64_t nv_plat_net_accept(int64_t listener, int64_t timeout_ms) {
    for (;;) {
        int w = net_wait((int)listener, POLLIN, timeout_ms);
        if (w == 0) return net_fail(ETIMEDOUT);
        if (w < 0) return net_fail(errno);
        int fd = accept((int)listener, NULL, NULL);
        if (fd >= 0) { net_prepare(fd); net_no_delay(fd); return fd; }
        /* Someone who gave up before being accepted is no failure of the listener. */
        if (errno != EINTR && errno != EAGAIN && errno != EWOULDBLOCK && errno != ECONNABORTED) return net_fail(errno);
    }
}
int64_t nv_plat_net_read(int64_t s, void *buf, int64_t n, int64_t timeout_ms) {
    for (;;) {
        ssize_t got = recv((int)s, buf, (size_t)n, 0);
        if (got >= 0) return (int64_t)got;
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return net_fail(errno);
        int w = net_wait((int)s, POLLIN, timeout_ms);
        if (w == 0) return net_fail(ETIMEDOUT);
        if (w < 0) return net_fail(errno);
    }
}
int64_t nv_plat_net_write(int64_t s, const void *buf, int64_t n, int64_t timeout_ms) {
#if defined(MSG_NOSIGNAL)
    int flags = MSG_NOSIGNAL;
#else
    int flags = 0;
#endif
    for (int64_t done = 0; done < n; ) {
        ssize_t put = send((int)s, (const char *)buf + done, (size_t)(n - done), flags);
        if (put >= 0) { done += put; continue; }
        if (errno == EINTR) continue;
        if (errno != EAGAIN && errno != EWOULDBLOCK) return net_fail(errno);
        int w = net_wait((int)s, POLLOUT, timeout_ms);
        if (w == 0) return net_fail(ETIMEDOUT);
        if (w < 0) return net_fail(errno);
    }
    return n;
}
void nv_plat_net_finish(int64_t s) { shutdown((int)s, SHUT_WR); }
void nv_plat_net_close(int64_t s)  { close((int)s); }
static bool net_name(int64_t s, bool remote, struct sockaddr_storage *a) {
    socklen_t n = sizeof *a;
    return (remote ? getpeername((int)s, (struct sockaddr *)a, &n) : getsockname((int)s, (struct sockaddr *)a, &n)) == 0;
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
    return strdup(out);
}

char *nv_plat_exe_path(void) {
    char raw[4096];
#if defined(__APPLE__)
    uint32_t size = sizeof raw;
    if (_NSGetExecutablePath(raw, &size) != 0) return NULL;
#elif defined(__linux__)
    ssize_t n = readlink("/proc/self/exe", raw, sizeof raw - 1);
    if (n <= 0) return NULL;
    raw[n] = 0;
#else
    return NULL;
#endif
    char *whole = realpath(raw, NULL);          /* malloc'd */
    return whole ? whole : strdup(raw);
}

bool nv_plat_random(void *buffer, int64_t count) {
    int fd;
    do fd = open("/dev/urandom", O_RDONLY | O_CLOEXEC); while (fd < 0 && errno == EINTR);
    if (fd < 0) return false;
    int64_t got = 0;
    while (got < count) {
        ssize_t n = read(fd, (char *)buffer + got, (size_t)(count - got));
        if (n > 0) got += n;
        else if (n < 0 && errno == EINTR) continue;      /* the collector's signal */
        else break;
    }
    close(fd);
    return got == count;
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

/* ── standard output ────────────────────────────────────────────────────────
 * To a terminal the C library writes each line as it ends. To a pipe or a file it waits for some
 * kilobytes, so the lines of a long run under `tee` would come minutes late. A thread of our own,
 * which the collector does not know and which has every signal blocked, is woken by the first write
 * after a flush, sleeps NV_OUT_WAIT and flushes: a program that prints a million lines pays a flush
 * ten times a second, and one that prints a line and then computes for an hour has its line out. */
enum { OUT_UNKNOWN, OUT_BY_LINE, OUT_BY_CLOCK, OUT_AT_ONCE };
static atomic_int g_out_waits;                           /* something is written that no flush is yet due for */
static int g_out_how = OUT_UNKNOWN;                      /* under g_out_lock until it is known, and the same ever after */
static atomic_int g_out_known;
static pthread_mutex_t g_out_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_out_came = PTHREAD_COND_INITIALIZER;

static void *out_flusher(void *arg) {
    (void)arg;
    for (;;) {
        pthread_mutex_lock(&g_out_lock);
        while (!atomic_load(&g_out_waits)) pthread_cond_wait(&g_out_came, &g_out_lock);
        pthread_mutex_unlock(&g_out_lock);
        struct timespec wait = { NV_OUT_WAIT / 1000, (NV_OUT_WAIT % 1000) * 1000000L };
        nanosleep(&wait, NULL);
        atomic_store(&g_out_waits, 0);                   /* before the flush: what is written from here on asks anew */
        fflush(stdout);
    }
    return NULL;
}
static int out_how(void) {
    if (atomic_load(&g_out_known)) return g_out_how;
    pthread_mutex_lock(&g_out_lock);
    if (g_out_how == OUT_UNKNOWN) {
        if (isatty(STDOUT_FILENO)) g_out_how = OUT_BY_LINE;
        else {
            sigset_t all, before; pthread_t made; pthread_attr_t detached;
            pthread_attr_init(&detached);
            pthread_attr_setdetachstate(&detached, PTHREAD_CREATE_DETACHED);
            sigfillset(&all);
            pthread_sigmask(SIG_SETMASK, &all, &before);
            g_out_how = pthread_create(&made, &detached, out_flusher, NULL) == 0 ? OUT_BY_CLOCK : OUT_AT_ONCE;
            pthread_sigmask(SIG_SETMASK, &before, NULL);
            pthread_attr_destroy(&detached);
        }
        atomic_store(&g_out_known, 1);
    }
    pthread_mutex_unlock(&g_out_lock);
    return g_out_how;
}
void nv_plat_out_written(void) {
    if (atomic_load(&g_out_waits)) return;
    int how = out_how();
    if (how == OUT_AT_ONCE) fflush(stdout);
    if (how != OUT_BY_CLOCK || atomic_exchange(&g_out_waits, 1)) return;
    pthread_mutex_lock(&g_out_lock);
    pthread_cond_signal(&g_out_came);
    pthread_mutex_unlock(&g_out_lock);
}

/* ── signals ────────────────────────────────────────────────────────────────
 * A handler may do next to nothing: it counts the arrival and writes a byte to a pipe. A thread of
 * its own reads the pipe and wakes those who wait, which a handler could not do itself. That
 * thread is no thread of the program's: it is not in g_threads, every signal is kept from it, and
 * it touches no memory of the heap, so the collector neither stops it nor needs to. */
static const int SIG_NUMBER[NV_SIG_COUNT] = { SIGINT, SIGTERM, SIGHUP, SIGQUIT, SIGPIPE, SIGCHLD, SIGWINCH, SIGCONT, SIGKILL, SIGSTOP };
static _Atomic int64_t g_sig_arrived[NV_SIG_COUNT];
static int g_sig_news[2] = { -1, -1 };
static pthread_mutex_t g_sig_lock = PTHREAD_MUTEX_INITIALIZER;
static pthread_cond_t g_sig_came = PTHREAD_COND_INITIALIZER;

static void on_signal(int number) {
    int saved = errno; char b = 0;
    for (int i = 0; i < NV_SIG_COUNT; i++) if (SIG_NUMBER[i] == number) atomic_fetch_add(&g_sig_arrived[i], 1);
    if (write(g_sig_news[1], &b, 1) < 0) { }            /* a pipe that is full holds news enough */
    errno = saved;
}
static void *signal_news(void *arg) {
    (void)arg;
    for (;;) {
        char buf[64];
        if (read(g_sig_news[0], buf, sizeof buf) < 0 && errno != EINTR) return NULL;
        pthread_mutex_lock(&g_sig_lock);
        pthread_cond_broadcast(&g_sig_came);
        pthread_mutex_unlock(&g_sig_lock);
    }
}
/* The pipe and the thread that reads it, made when the first signal is kept. */
static bool signal_ready(void) {
    pthread_mutex_lock(&g_sig_lock);
    bool ready = g_sig_news[0] >= 0;
    if (!ready && pipe(g_sig_news) == 0) {
        for (int i = 0; i < 2; i++) fcntl(g_sig_news[i], F_SETFD, FD_CLOEXEC);
        fcntl(g_sig_news[1], F_SETFL, fcntl(g_sig_news[1], F_GETFL) | O_NONBLOCK);
        sigset_t all, before; pthread_t made; pthread_attr_t detached;
        pthread_attr_init(&detached);
        pthread_attr_setdetachstate(&detached, PTHREAD_CREATE_DETACHED);
        sigfillset(&all);
        pthread_sigmask(SIG_SETMASK, &all, &before);    /* the new thread starts with what its maker has: every signal kept out */
        ready = pthread_create(&made, &detached, signal_news, NULL) == 0;
        pthread_sigmask(SIG_SETMASK, &before, NULL);
        pthread_attr_destroy(&detached);
        if (!ready) { close(g_sig_news[0]); close(g_sig_news[1]); g_sig_news[0] = g_sig_news[1] = -1; }
    }
    pthread_mutex_unlock(&g_sig_lock);
    return ready;
}
bool nv_plat_signal_set(int sig, int what) {
    if (sig < 0 || sig >= NV_SIG_KILL) return false;
    if (what == NV_SIG_KEEP && !signal_ready()) return false;
    struct sigaction sa;
    memset(&sa, 0, sizeof sa);
    sa.sa_handler = what == NV_SIG_KEEP ? on_signal : what == NV_SIG_IGNORE ? SIG_IGN : SIG_DFL;
    sa.sa_flags = SA_RESTART;
    sigfillset(&sa.sa_mask);
    return sigaction(SIG_NUMBER[sig], &sa, NULL) == 0;
}
int64_t nv_plat_signal_count(int sig) { return sig < 0 || sig >= NV_SIG_COUNT ? 0 : atomic_load(&g_sig_arrived[sig]); }
int nv_plat_signal_wait(int64_t *seen, int64_t timeout_ms) {
    struct timespec until;
    clock_gettime(CLOCK_REALTIME, &until);
    if (timeout_ms > 0) {
        until.tv_sec += timeout_ms / 1000; until.tv_nsec += (timeout_ms % 1000) * 1000000;
        if (until.tv_nsec >= 1000000000) { until.tv_sec++; until.tv_nsec -= 1000000000; }
    }
    pthread_mutex_lock(&g_sig_lock);
    for (;;) {
        for (int i = 0; i < NV_SIG_COUNT; i++) {
            if (seen[i] < 0 || atomic_load(&g_sig_arrived[i]) <= seen[i]) continue;
            seen[i]++;
            pthread_mutex_unlock(&g_sig_lock);
            return i;
        }
        if (timeout_ms < 0) pthread_cond_wait(&g_sig_came, &g_sig_lock);
        else if (timeout_ms == 0 || pthread_cond_timedwait(&g_sig_came, &g_sig_lock, &until) == ETIMEDOUT) break;
    }
    pthread_mutex_unlock(&g_sig_lock);
    return -1;
}
bool nv_plat_signal_send(int64_t pid, int sig) {
    return sig >= 0 && sig < NV_SIG_COUNT && pid > 0 && kill((pid_t)pid, SIG_NUMBER[sig]) == 0;
}

#endif
