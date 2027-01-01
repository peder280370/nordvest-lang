/* nv_platform.h — the only door to the operating system.
 *
 * Implemented by nv_platform_posix.c and nv_platform_win32.c. No other
 * runtime file may include a system header.
 */
#ifndef NV_PLATFORM_H
#define NV_PLATFORM_H

#include <stdint.h>
#include <stdbool.h>

/* atomics */
int64_t nv_atomic_add(int64_t *p, int64_t delta);   /* returns the new value */

/* clocks */
int64_t nv_plat_wall_ms(void);          /* milliseconds since the Unix epoch */
int64_t nv_plat_mono_ns(void);          /* monotonic nanoseconds */
void    nv_plat_sleep_ms(int64_t ms);

/* threads */
typedef struct NvThread NvThread;
typedef struct NvMutex  NvMutex;
typedef struct NvCond   NvCond;
NvThread *nv_plat_thread_start(void (*fn)(void *), void *arg);
void      nv_plat_thread_join(NvThread *t);
void      nv_plat_thread_detach(NvThread *t);
int       nv_plat_cpu_count(void);
NvMutex  *nv_plat_mutex_new(void);
void      nv_plat_mutex_free(NvMutex *m);
void      nv_plat_cond_free(NvCond *c);
void      nv_plat_mutex_lock(NvMutex *m);
void      nv_plat_mutex_unlock(NvMutex *m);
NvCond   *nv_plat_cond_new(void);
void      nv_plat_cond_wait(NvCond *c, NvMutex *m);
bool      nv_plat_cond_wait_ms(NvCond *c, NvMutex *m, int64_t ms);   /* false on timeout */
void      nv_plat_cond_signal(NvCond *c);
void      nv_plat_cond_broadcast(NvCond *c);

/* Stopping the world, for the collector (nv_gc.c). The threads concerned are the main
 * thread and those started by nv_plat_thread_start. Stacks grow downwards on every
 * supported target, so a stack is the range from its current top up to its base.
 * Between stop and resume the caller must not call malloc or free: a stopped thread
 * may be in the middle of either. */
void  nv_plat_world_init(void);                 /* once, on the main thread */
void *nv_plat_stack_base(void);                 /* of the calling thread; NULL for a thread not known here */
void  nv_plat_world_stop(void);                 /* returns when every other thread is suspended */
void  nv_plat_world_roots(void (*visit)(void *lo, void *hi));   /* their stacks and registers, and the arguments of threads still starting */
void  nv_plat_world_resume(void);
void  nv_thread_exiting(void);                  /* implemented by the runtime: called on a thread about to end */

/* files and directories; paths are UTF-8 */
bool    nv_plat_exists(const char *path);
bool    nv_plat_is_file(const char *path);
bool    nv_plat_is_dir(const char *path);
int     nv_plat_mkdir(const char *path);            /* 0 on success */
int     nv_plat_remove(const char *path);           /* file or empty directory */
int     nv_plat_rename(const char *from, const char *to);
int64_t nv_plat_file_size(const char *path);        /* -1 if unavailable */
int64_t nv_plat_file_mode(const char *path);        /* the rights as Unix has them (0..07777), -1 if unavailable */
int     nv_plat_chmod(const char *path, int64_t mode);   /* 0 on success */
int64_t nv_plat_file_mtime(const char *path);       /* seconds since 1970, INT64_MIN if unavailable */
int     nv_plat_set_mtime(const char *path, int64_t seconds);
int     nv_plat_symlink(const char *target, const char *link);   /* a link at `link` that names `target` */
char   *nv_plat_readlink(const char *path);         /* what a link names, malloc'd; NULL if it is none */
bool    nv_plat_is_link(const char *path);          /* the path itself, not what it leads to */
char   *nv_plat_cwd(void);                          /* malloc'd */
int     nv_plat_chdir(const char *path);
char  **nv_plat_list_dir(const char *path, int64_t *count);   /* malloc'd names, or NULL */
char    nv_plat_path_sep(void);

/* processes and environment */
/* On a Mac, built with NV_KEYCHAIN (nv_platform_keychain.c, which only a program that encrypts links): each
   certificate that the user or the administrator has added to the keychain and marked as trusted for
   servers, as DER; gives how many. */
int64_t nv_plat_keychain_roots(void (*each)(const unsigned char *der, int64_t size, void *ctx), void *ctx);
char   *nv_plat_getenv(const char *name);           /* malloc'd, or NULL */
int     nv_plat_setenv(const char *name, const char *value);
int64_t nv_plat_pid(void);
char   *nv_plat_capture(const char *command, int *exit_code);  /* malloc'd stdout, or NULL */
char   *nv_plat_exe_path(void);                    /* malloc'd: the file this program was started from, links followed; NULL where the system does not say */

/* memory by the page, zeroed, for what a graphics processor is to share; bytes is a multiple of 16384 */
void *nv_plat_pages_alloc(int64_t bytes);         /* NULL when there is none */
void  nv_plat_pages_free(void *p, int64_t bytes);

/* TCP sockets, over IPv4 and IPv6. A socket is a number of 0 or more. A call that fails gives one of the
 * NV_NET_… below, which are negative. timeout_ms below 0 waits as long as it takes. No call here raises a
 * signal, and each goes on after one that the collector sent. */
enum { NV_NET_TIMEOUT = -1, NV_NET_REFUSED = -2, NV_NET_UNKNOWN_HOST = -3, NV_NET_IN_USE = -4,
       NV_NET_CLOSED = -5, NV_NET_OTHER = -6,
       NV_NET_UNTRUSTED = -7 };            /* not the platform's: the certificate of the other side was not accepted (nv_tls.c) */
int64_t nv_plat_net_connect(const char *host, int port, int64_t timeout_ms);
int64_t nv_plat_net_listen(const char *host, int port, int backlog);       /* port 0: one the system chooses */
int64_t nv_plat_net_accept(int64_t listener, int64_t timeout_ms);
int64_t nv_plat_net_read(int64_t s, void *buf, int64_t n, int64_t timeout_ms);          /* the bytes read, of 1 to n; 0 once the other side has closed */
int64_t nv_plat_net_write(int64_t s, const void *buf, int64_t n, int64_t timeout_ms);   /* n, all of it written; the timeout is for each wait */
void    nv_plat_net_finish(int64_t s);                  /* nothing more will be written; reading goes on */
void    nv_plat_net_close(int64_t s);
int     nv_plat_net_port(int64_t s);                    /* the port on this side, or -1 */
char   *nv_plat_net_address(int64_t s, bool remote);    /* malloc'd "127.0.0.1:8080" or "[::1]:8080", or NULL */
const char *nv_plat_net_reason(void);                   /* the system's words for the last failure on this thread */

/* Standard output was written to: what the C library holds of it is written out within NV_OUT_WAIT
 * milliseconds, however long the program then says nothing. Costs a read of a flag where that is
 * already seen to. Called after the write, by any thread. */
#define NV_OUT_WAIT 100
void    nv_plat_out_written(void);

/* Signals: what the system, the terminal or another process tells this one. A signal is one of the
 * NV_SIG_… below, whatever number the system gives it. SIGUSR1 and SIGUSR2 are not among them: the
 * collector stops and starts the threads with those (nv_plat_world_stop). */
enum { NV_SIG_INTERRUPT, NV_SIG_TERMINATE, NV_SIG_HANGUP, NV_SIG_QUIT, NV_SIG_PIPE, NV_SIG_CHILD,
       NV_SIG_WINDOW, NV_SIG_CONTINUE, NV_SIG_KILL, NV_SIG_STOP, NV_SIG_COUNT };
enum { NV_SIG_KEEP, NV_SIG_DEFAULT, NV_SIG_IGNORE };
/* What the process does with a signal from now on: keeps it (each arrival is counted and does nothing
 * else), what the system does by itself, or nothing. False where it cannot be: for the two that no
 * process is asked about, and for a signal the system does not have. */
bool    nv_plat_signal_set(int sig, int what);
int64_t nv_plat_signal_count(int sig);                  /* how many times a kept signal has arrived */
/* seen[NV_SIG_COUNT] is, for each signal, how many of its arrivals the caller has had, or below 0 for
 * a signal it does not ask for. Waits until one has arrived more often than that, counts one more of
 * it as had, and gives the signal; -1 when the time is up (timeout_ms below 0: it never is). */
int     nv_plat_signal_wait(int64_t *seen, int64_t timeout_ms);
bool    nv_plat_signal_send(int64_t pid, int sig);      /* false if there is no such process, or it may not be told */

/* randomness */
uint64_t nv_plat_entropy(void);
bool     nv_plat_random(void *buffer, int64_t count);   /* bytes fit for secrets, from the system; false if it gave none */

#endif
