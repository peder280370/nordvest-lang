/* nv_runtime.h — Nordvest runtime: object model and core API.
 *
 * Portable C11. Nothing here or in nv_core.c includes a system header other
 * than the C standard library; everything platform-specific is declared in
 * nv_platform.h and implemented once per system.
 *
 * Every value the compiler handles is either a primitive (int = int64_t,
 * float = double, bool) or a pointer to a heap object that starts with an
 * NvHeader. In generic positions (array elements, fields, closure arguments)
 * a value travels as a 64-bit word: nv_word.
 */
#ifndef NV_RUNTIME_H
#define NV_RUNTIME_H

#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>
#include <stdbool.h>

typedef int64_t nv_word;

/* How to interpret a word when it is not known to be an object pointer. */
enum { NV_INT = 0, NV_FLOAT = 1, NV_BOOL = 2, NV_UNIT = 3, NV_REF = 4, NV_ENUM = 5, NV_CHAR = 6, NV_STRUCT = 7, NV_FN = 8, NV_TPARAM = 9 };

typedef struct NvDesc {
    int64_t      tag;
    const char **names;     /* NV_ENUM: case names */
    int64_t      count;     /* NV_ENUM: number of cases; NV_TPARAM: index of the hidden field holding the real descriptor */
} NvDesc;

typedef struct NvMethod { const char *sel; void *fn; } NvMethod;

enum { NV_T_CLASS = 0, NV_T_STRUCT = 1, NV_T_RECORD = 2, NV_T_VARIANT = 3, NV_T_BUILTIN = 4 };

typedef struct NvType {
    const char          *name;
    const struct NvType *parent;       /* superclass or sealed base, or NULL */
    int64_t              kind;
    int64_t              nfields;
    const char         **field_names;
    const NvDesc       **field_descs;
    const NvMethod      *methods;      /* word-ABI thunks: nv_word f(void *self, nv_word...) */
    int64_t              nmethods;
    const struct NvType **interfaces;  /* NULL-terminated, may be NULL */
} NvType;

typedef struct NvHeader { int64_t rc; const NvType *type; } NvHeader;

typedef struct NvObj     { NvHeader h; nv_word fields[]; } NvObj;
typedef struct NvStr     { NvHeader h; int64_t len; char data[]; } NvStr;
typedef struct NvArray   { NvHeader h; int64_t len; int64_t cap; nv_word *data; const NvDesc *elem; } NvArray;
/* Bytes, one to a byte: what a Bytes of std.bytes keeps. The bytes are in memory of their own, which holds no reference. */
typedef struct NvBytes   { NvHeader h; int64_t len; int64_t cap; unsigned char *data; } NvBytes;
typedef struct NvBox     { NvHeader h; nv_word value; const NvDesc *desc; } NvBox;
typedef struct NvResult  { NvHeader h; int64_t is_err; nv_word value; const NvDesc *desc; } NvResult;
typedef struct NvTuple   { NvHeader h; int64_t n; const NvDesc **descs; nv_word items[]; } NvTuple;
typedef struct NvClosure { NvHeader h; void *fn; int64_t ncap; nv_word caps[]; } NvClosure;
typedef struct NvCell    { NvHeader h; nv_word value; } NvCell;
typedef struct NvMap     NvMap;

extern const NvType nv_type_str, nv_type_array, nv_type_map, nv_type_box, nv_type_result,
                    nv_type_tuple, nv_type_closure, nv_type_cell;
extern const NvDesc nv_desc_int, nv_desc_word, nv_desc_float, nv_desc_bool, nv_desc_unit, nv_desc_ref, nv_desc_char, nv_desc_struct, nv_desc_fn;
/* The descriptor of every `T?`. It acts as nv_desc_ref and is a separate object so that nv_some can tell
 * a nullable from a reference that is never nil. */
extern const NvDesc nv_desc_opt;

/* ── allocation ─────────────────────────────────────────────────────────── */
/* The heap is collected (nv_gc.c): a block lives as long as something points to it or into it. */
void   *nv_alloc(int64_t bytes);                    /* zeroed; may hold references */
void   *nv_alloc_atomic(int64_t bytes);             /* zeroed; holds no references, so it is not scanned */
void   *nv_alloc_final(int64_t bytes, void (*finalise)(void *));   /* finalise runs when the block is found unreachable */
void   *nv_realloc(void *p, int64_t bytes);
void   *nv_realloc_atomic(void *p, int64_t bytes);
void    nv_free(void *p);                           /* optional: gives a large block back early */
void    nv_gc_add_root(void *p, int64_t bytes);     /* memory outside the heap that may hold references */
void    nv_gc_collect(void);
int64_t nv_gc_heap_bytes(void);
void    nv_gc_start(void);
void    nv_gc_report(void);
NvObj  *nv_new(const NvType *type);                 /* zeroed fields */
NvObj  *nv_clone(const NvObj *src);                 /* value copy; nested struct fields are copied */

/* ── panic ──────────────────────────────────────────────────────────────── */
_Noreturn void nv_panic(NvStr *msg);
NvBytes *nv_bytes_new(void);
NvBytes *nv_bytes_from(const void *data, int64_t n);
void     nv_bytes_add(NvBytes *b, const void *data, int64_t n);
_Noreturn void nv_panic_c(const char *msg);

/* A call in progress, as the compiled program records it (LlvmEmitter.beginTrace): the frame of
 * its caller, the function's name and source file, and the line it has reached. Frames live on
 * the stack of the function they describe. Programs built with --release keep no record. */
typedef struct NvFrame {
    struct NvFrame *up;
    const char *const *where;       /* { name, file } */
    int32_t line;
} NvFrame;
extern _Thread_local NvFrame *nv_trace_top;

/* ── strings ────────────────────────────────────────────────────────────── */
NvStr  *nv_str_new(const char *bytes, int64_t len);
NvArray *nv_str_bytes(NvStr *s);   /* the bytes of a string as an array of int */
NvStr  *nv_str_from_c(const char *cstr);
NvStr  *nv_str_concat(NvStr *a, NvStr *b);
bool    nv_str_eq(NvStr *a, NvStr *b);
int64_t nv_str_cmp(NvStr *a, NvStr *b);
int64_t nv_str_len(NvStr *s);
NvStr  *nv_int_to_str(int64_t v);
NvStr  *nv_float_to_str(double v);
NvStr  *nv_bool_to_str(bool v);
NvStr  *nv_char_to_str(int64_t c);
NvStr  *nv_format(nv_word v, const NvDesc *d, NvStr *spec);

/* ── generic operations on words ────────────────────────────────────────── */
NvStr  *nv_to_str(nv_word v, const NvDesc *d);
bool    nv_eq(nv_word a, nv_word b, const NvDesc *d);
int64_t nv_cmp(nv_word a, nv_word b, const NvDesc *d);
int64_t nv_hash(nv_word v, const NvDesc *d);
const char *nv_debug_describe(void *obj);                        /* for debuggers: see nv_lldb.py */
const char *nv_debug_describe_word(nv_word v, const NvDesc *d);

/* ── objects ────────────────────────────────────────────────────────────── */
void   *nv_find_method(const void *obj, const char *sel);     /* NULL if absent */
void   *nv_method(const void *obj, const char *sel);          /* panics if absent */
bool    nv_is_a(const void *obj, const NvType *type);
NvStr  *nv_type_name(const void *obj);

/* ── boxes, results, tuples, closures, cells ────────────────────────────── */
NvBox     *nv_box(nv_word v, const NvDesc *d);
/* `T?`. Where T is a reference that is never nil, a `T?` is that reference or NULL. For any other T (a number,
 * a bool, a char, an enum, another nullable) it is NULL or an NvBox. nv_some wraps a value of the type d
 * describes and nv_opt_value takes it out again; the compiler follows the same rule (optKind in Elaborator.kt). */
static inline bool nv_opt_is_bare(const NvDesc *d) {
    return d && d != &nv_desc_opt && (d->tag == NV_REF || d->tag == NV_STRUCT || d->tag == NV_FN);
}
void      *nv_some(nv_word v, const NvDesc *d);
nv_word    nv_opt_value(void *opt, const NvDesc *d);
NvResult  *nv_ok(nv_word v, const NvDesc *d);
NvResult  *nv_err(nv_word v, const NvDesc *d);
NvTuple   *nv_tuple_new(int64_t n, const NvDesc **descs);
NvClosure *nv_closure_new(void *fn, int64_t ncap);
NvCell    *nv_cell_new(nv_word v);
NvStr     *nv_error_message(void *err);

/* ── arrays ─────────────────────────────────────────────────────────────── */
NvArray *nv_array_new(int64_t cap, const NvDesc *elem);
NvArray *nv_array_sized(int64_t n, const NvDesc *elem);
void     nv_array_push(NvArray *a, nv_word v);
void     nv_array_bounds(int64_t i, int64_t len);          /* panics: index out of bounds */
nv_word  nv_array_get(NvArray *a, int64_t i);
void     nv_array_set(NvArray *a, int64_t i, nv_word v);
int64_t  nv_array_len(NvArray *a);
NvArray *nv_array_slice(NvArray *a, int64_t from, int64_t to);
NvArray *nv_array_copy(NvArray *a);
NvArray *nv_array_concat(NvArray *a, NvArray *b);
NvArray *nv_range(int64_t from, int64_t to_exclusive);
bool     nv_array_contains(NvArray *a, nv_word v);
int64_t  nv_array_index_of(NvArray *a, nv_word v);
NvArray *nv_array_sorted(NvArray *a);
void     nv_array_sort_in_place(NvArray *a);
NvArray *nv_array_reversed(NvArray *a);
NvStr   *nv_array_join(NvArray *a, NvStr *sep);
nv_word  nv_array_pop(NvArray *a);
void     nv_array_insert(NvArray *a, int64_t i, nv_word v);
nv_word  nv_array_remove_at(NvArray *a, int64_t i);
void     nv_array_clear(NvArray *a);

/* ── maps (insertion ordered) ───────────────────────────────────────────── */
NvMap   *nv_map_make(const NvDesc *key, const NvDesc *val);
void     nv_map_set(NvMap *m, nv_word k, nv_word v);
bool     nv_map_has(NvMap *m, nv_word k);
nv_word  nv_map_get(NvMap *m, nv_word k);                 /* panics if absent */
bool     nv_map_find(NvMap *m, nv_word k, nv_word *out);
bool     nv_map_remove(NvMap *m, nv_word k);
int64_t  nv_map_len(NvMap *m);
const NvDesc *nv_map_value_desc(NvMap *m);
NvArray *nv_map_keys(NvMap *m);
NvArray *nv_map_values(NvMap *m);

/* ── numbers ────────────────────────────────────────────────────────────── */
int64_t nv_ipow(int64_t base, int64_t exp);
int64_t nv_ipow_checked(int64_t base, int64_t exp);   /* panics when the result does not fit */
_Noreturn void nv_overflow(void);
int64_t nv_idiv(int64_t a, int64_t b);      /* floor division; panics on zero */
int64_t nv_imod(int64_t a, int64_t b);

/* ── output ─────────────────────────────────────────────────────────────── */
void nv_print(NvStr *s);
void nv_println(NvStr *s);
void nv_eprintln(NvStr *s);

/* ── buffers and kernels (nv_gpu.c) ─────────────────────────────────────── */
/* A Buffer<T> is packed numbers in page-aligned memory outside the heap, which a graphics
 * processor that shares memory with the CPU can use where it is. `gpu` is what the platform's
 * back end has made of the memory (nv_platform_metal.m), dropped with the buffer. */
enum { NV_B_F32 = 0, NV_B_I32 = 1, NV_B_F32X4 = 2, NV_B_I64 = 3 };
typedef struct NvBuffer { NvHeader h; int64_t len; int64_t kind; void *data; int64_t bytes; void *gpu; void (*drop)(void *gpu); } NvBuffer;
NvBytes  *nv_buffer_to_bytes(NvBuffer *b);
NvBuffer *nv_buffer_from_bytes(NvBytes *s, int64_t kind);
NvBuffer *nv_buffer_from_each_byte(NvBytes *s);
extern const NvType nv_type_buffer;

/* A `gpu` expression, as the compiler describes it (backend/Kernels.kt writes one of these in C
 * for each). `twin` is the body compiled for the CPU: it computes the rows, or the groups of a
 * reduction, from `lo` up to `hi`. `backend` runs the Metal source instead and answers false
 * when there is nothing to run it on. */
enum { NV_K_MAP = 0, NV_K_SUM = 1, NV_K_PRODUCT = 2, NV_K_ALL = 3, NV_K_ANY = 4 };
/* What went wrong in a kernel: a bit each, since a thread may note several. */
enum { NV_E_INDEX = 1, NV_E_DIVIDE = 2, NV_E_FIT = 4, NV_E_FAILED = 8, NV_E_POWER = 16, NV_E_LONG = 32 };
#define NV_GROUP 1024           /* the terms each thread of a reduction adds up */
typedef struct NvKernel NvKernel;
typedef void (*NvTwin)(int64_t i0, int64_t j0, int64_t ni, int64_t nj, int64_t lo, int64_t hi, void *out, const nv_word *args, int32_t *err);
typedef int (*NvBackend)(NvKernel *k, int64_t i0, int64_t j0, int64_t ni, int64_t nj, NvBuffer *out, int64_t gw, int64_t gh, const nv_word *args, int32_t *err);
struct NvKernel {
    const char *where;          /* file and line, for a panic */
    const char *source;         /* Metal Shading Language; the entry point is nv_kernel */
    NvTwin      twin;
    NvBackend   backend;        /* NULL where there is none */
    int64_t     dims;           /* 1 or 2 */
    int64_t     out;            /* the kind of buffer it fills: for a reduction, of the partial results */
    int64_t     op;
    const char *args;           /* one letter for each value it takes: i, f, b, or B for a buffer */
    void       *state;          /* the back end's, once it has compiled the source */
};
NvBuffer *nv_buffer_new(int64_t kind, int64_t len);
void     *nv_buffer_data(NvBuffer *b);
int64_t   nv_buffer_len(NvBuffer *b);
void      nv_gc_external(int64_t bytes);            /* memory outside the heap that dies with a heap object */

static inline nv_word nv_from_f(double d) { union { double d; nv_word w; } u; u.d = d; return u.w; }
static inline double  nv_to_f(nv_word w)  { union { double d; nv_word w; } u; u.w = w; return u.d; }
#define NV_W(p) ((nv_word)(intptr_t)(p))
#define NV_P(w) ((void *)(intptr_t)(w))

/* Data attached to an object by identity (file handles, compiled patterns). */
/* A connection of std.net, as nv_lib.c and nv_tls.c share it. One that is encrypted has `tls` and the
   functions that read and write through it; they answer as nv_plat_net_read and _write do, and have said
   why with nv_net_fail when the answer is below 0. nv_lib.c names nothing of nv_tls.c, so a program that
   never encrypts links none of it. */
enum { NV_NET_BUF = 16384 };
typedef struct NvTlsOps {
    int64_t (*read)(void *tls, void *buf, int64_t n);
    int64_t (*write)(void *tls, const void *buf, int64_t n);
    void    (*finish)(void *tls);                  /* nothing more will be written: says goodbye to the other side */
    void    (*free)(void *tls);                    /* frees tls, and sends nothing */
} NvTlsOps;
/* `fd` is -1 from the moment the connection is closed. The socket itself is closed, and `tls` freed, only
   when no task is inside a call on it (`users`, `ending`): were it closed under a task that waits on it,
   the system could give its number to the next socket, and that task would read another's connection. */
typedef struct NvNetSock {
    int64_t fd, timeout_ms; int64_t pos, len; void *tls; const NvTlsOps *ops;
    _Atomic int64_t users, ending;                 /* tasks inside a call; the socket still to close, or -1 */
    unsigned char buf[NV_NET_BUF];
} NvNetSock;
NvNetSock *nv_net_sock(NvStr *handle);             /* NULL, with the failure said, if it is closed */
bool       nv_net_hold(NvNetSock *s);              /* before a call that uses s->fd; false, and not held, if it is closed */
void       nv_net_release(NvNetSock *s);           /* after it */
unsigned char *nv_base64_all(NvStr *s, int64_t *count);   /* all of a Base64 text (either alphabet) as bytes, malloc'd; NULL if it is not Base64 */
void      *nv_net_fail(int64_t code, const char *text);   /* says why a call failed (text NULL: the system's words); gives NULL */

void  nv_handle_put(void *key, void *value);
void *nv_handle_get(void *key);
void *nv_handle_take(void *key);

#endif
