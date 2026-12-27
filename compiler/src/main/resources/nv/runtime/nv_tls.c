/* nv_tls.c — TLS for std.net: a connection that is encrypted, as a client and as a server.
 *
 * The protocol is Mbed TLS (runtime/mbedtls, as it came, with the two nv_*_config.h files beside it).
 * This file is the only one that names it. It is compiled, with the library, the first time a program
 * that encrypts is linked, and linked only into such programs (Toolchain.TLS): nv_lib.c reaches it
 * through the functions a connection carries (NvTlsOps), never by name.
 *
 * Bytes travel through the runtime's own sockets (nv_plat_net_read and _write), so time limits, the
 * collector's signal and closing from another task are as for a plain connection. The memory of a
 * session is malloc's, outside the collector's heap, and holds no object but the connection it is
 * on, which the handle table keeps while it is open.
 *
 * One task at a time uses an encrypted connection: Mbed TLS does not let one read while another writes. */
#include "nv_runtime.h"
#include "nv_platform.h"
#include <mbedtls/ssl.h>
#include <mbedtls/x509_crt.h>
#include <mbedtls/pk.h>
#include <mbedtls/error.h>
#include <psa/crypto.h>
#include <stdatomic.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* What the two functions that carry bytes answer to Mbed TLS when the socket failed; the reason is kept in Tls.failed. */
#define NV_BIO_FAILED (-0x004C)                 /* MBEDTLS_ERR_NET_RECV_FAILED, which needs no net_sockets.c */

typedef struct {
    mbedtls_ssl_context ssl;
    mbedtls_ssl_config conf;                    /* a client's own; a server's is its identity's */
    mbedtls_x509_crt trust;                     /* the certificates a client was told to trust besides the system's */
    mbedtls_x509_crt *tail;                     /* the last of them while the system's hang behind it, which are not this one's to free */
    char pin[65];                               /* the SHA-256, in hex, of the one certificate a client accepts; "" for any that is trusted */
    bool client;
    NvNetSock *sock;
    int64_t failed;                             /* NV_NET_… of the socket, if it failed under the protocol */
} Tls;

/* Who a server is: its certificates, its own first, and the private key of that one. */
typedef struct {
    mbedtls_ssl_config conf; mbedtls_x509_crt chain; mbedtls_pk_context key;
    mbedtls_x509_crt clients;                   /* the authorities whose certificates a server asks its clients for; empty if it asks for none */
} Identity;

/* ── once for the program ─────────────────────────────────────────────────── */

static atomic_flag g_busy = ATOMIC_FLAG_INIT;   /* held for a moment only: while the lock below is made */
static NvMutex *g_lock;
static bool g_ready;
static mbedtls_x509_crt g_roots; static int g_roots_state;      /* 0 not read, 1 read, -1 none found */
static char g_roots_why[200];

static void lock(void) {
    while (atomic_flag_test_and_set(&g_busy)) { }
    if (!g_lock) g_lock = nv_plat_mutex_new();
    atomic_flag_clear(&g_busy);
    nv_plat_mutex_lock(g_lock);
}
static void unlock(void) { nv_plat_mutex_unlock(g_lock); }

/* Mbed TLS's words for one of its numbers. */
static const char *words(int ret, char *buf, size_t size) {
    mbedtls_strerror(ret, buf, size);
    if (!buf[0]) snprintf(buf, size, "Mbed TLS error -0x%04x", (unsigned)-ret);
    return buf;
}

static bool ready(void) {
    lock();
    if (!g_ready) g_ready = psa_crypto_init() == PSA_SUCCESS;
    bool ok = g_ready;
    unlock();
    if (!ok) nv_net_fail(NV_NET_OTHER, "the cryptography could not be started");
    return ok;
}

/* A whole file with a 0 after it (malloc'd), which is how Mbed TLS takes PEM; NULL if it cannot be read. */
static unsigned char *file_text(const char *path, size_t *size) {
    FILE *f = fopen(path, "rb");
    if (!f) return NULL;
    size_t cap = 1 << 16, len = 0, got; unsigned char *buf = malloc(cap);
    while ((got = fread(buf + len, 1, cap - len - 1, f)) > 0) { len += got; if (cap - len < 4096) buf = realloc(buf, cap *= 2); }
    fclose(f);
    buf[len] = 0; *size = len + 1;
    return buf;
}

/* The certificate authorities of the JDK that built the program, as PEM text with its 0 (Toolchain.tlsRoots). */
extern const char nv_tls_roots[];
extern const unsigned long nv_tls_roots_size;

#ifdef NV_KEYCHAIN
static void keychain_root(const unsigned char *der, int64_t n, void *roots) { mbedtls_x509_crt_parse_der(roots, der, (size_t)n); }
#endif

/* The certificate authorities to trust. The file SSL_CERT_FILE names, if it names one, and no other.
   Else the file this system keeps, where it keeps one, and with them those the program carries: a
   system's file may be old (macOS's is), and Windows has none. On a Mac also those added to the
   keychain as trusted, which no file holds. */
static mbedtls_x509_crt *system_roots(void) {
    static const char *const PLACES[] = { "/etc/ssl/cert.pem", "/etc/ssl/certs/ca-certificates.crt", "/etc/pki/tls/certs/ca-bundle.crt",
        "/etc/ssl/ca-bundle.pem", "/etc/pki/ca-trust/extracted/pem/tls-ca-bundle.pem", NULL };
    lock();
    if (g_roots_state == 0) {
        mbedtls_x509_crt_init(&g_roots);
        g_roots_state = -1;
        char *named = nv_plat_getenv("SSL_CERT_FILE");
        snprintf(g_roots_why, sizeof g_roots_why, "%s", named && named[0]
            ? "the file that SSL_CERT_FILE names holds no certificate that could be read"
            : "no certificate authorities are known: the program carries none and this system keeps no file of them; name one (PEM) in SSL_CERT_FILE");
        bool found = false;
        for (int i = named && named[0] ? -1 : 0; !found && (i < 0 || PLACES[i]); i++) {
            size_t size; unsigned char *text = file_text(i < 0 ? named : PLACES[i], &size);
            if (text) {
                /* Above 0 is how many of the file's certificates were not understood; the rest are taken. */
                found = mbedtls_x509_crt_parse(&g_roots, text, size) >= 0 && g_roots.raw.p;
                free(text);
            }
            if (i < 0) break;                   /* a file that is named is the only one tried */
        }
        if (!(named && named[0]) && nv_tls_roots_size > 1) mbedtls_x509_crt_parse(&g_roots, (const unsigned char *)nv_tls_roots, nv_tls_roots_size);
#ifdef NV_KEYCHAIN
        /* And those that this user or this machine's administrator has added to the keychain and marked as
           trusted: a company's own authority, or one made for development. */
        if (!(named && named[0])) nv_plat_keychain_roots(keychain_root, &g_roots);
#endif
        if (g_roots.raw.p) g_roots_state = 1;
        free(named);
    }
    bool ok = g_roots_state > 0;
    unlock();
    if (!ok) nv_net_fail(NV_NET_UNTRUSTED, g_roots_why);
    return ok ? &g_roots : NULL;
}

/* ── bytes under the protocol ─────────────────────────────────────────────── */

static int bio_send(void *ctx, const unsigned char *buf, size_t n) {
    Tls *t = ctx;
    int64_t r = nv_plat_net_write(t->sock->fd, buf, (int64_t)n, t->sock->timeout_ms);
    if (r >= 0) return (int)n;
    t->failed = r;
    return r == NV_NET_TIMEOUT ? MBEDTLS_ERR_SSL_TIMEOUT : NV_BIO_FAILED;
}
static int bio_recv(void *ctx, unsigned char *buf, size_t n) {
    Tls *t = ctx;
    int64_t r = nv_plat_net_read(t->sock->fd, buf, (int64_t)n, t->sock->timeout_ms);
    if (r >= 0) return (int)r;                  /* 0: the other side closed, which Mbed TLS calls MBEDTLS_ERR_SSL_CONN_EOF */
    t->failed = r;
    return r == NV_NET_TIMEOUT ? MBEDTLS_ERR_SSL_TIMEOUT : NV_BIO_FAILED;
}

/* Says why a call of Mbed TLS failed, in the terms of std.net, and gives the NV_NET_… of it. */
static int64_t failed(Tls *t, int ret, const char *doing) {
    char why[160], text[200];
    if (t->failed) { int64_t code = t->failed; t->failed = 0; nv_net_fail(code, NULL); return code; }
    if (ret == MBEDTLS_ERR_SSL_TIMEOUT) { nv_net_fail(NV_NET_TIMEOUT, "timed out"); return NV_NET_TIMEOUT; }
    if (ret == MBEDTLS_ERR_SSL_CONN_EOF) { nv_net_fail(NV_NET_CLOSED, "the other side closed in the middle of it"); return NV_NET_CLOSED; }
    snprintf(text, sizeof text, "%s: %s", doing, words(ret, why, sizeof why));
    nv_net_fail(NV_NET_OTHER, text);
    return NV_NET_OTHER;
}
static bool again(int ret) {
    return ret == MBEDTLS_ERR_SSL_WANT_READ || ret == MBEDTLS_ERR_SSL_WANT_WRITE
#ifdef MBEDTLS_ERR_SSL_RECEIVED_NEW_SESSION_TICKET
        || ret == MBEDTLS_ERR_SSL_RECEIVED_NEW_SESSION_TICKET      /* TLS 1.3 sends them after the handshake: not what was asked for */
#endif
        ;
}

static int64_t tls_read(void *tls, void *buf, int64_t n) {
    Tls *t = tls; int ret;
    do ret = mbedtls_ssl_read(&t->ssl, buf, (size_t)n); while (again(ret));
    if (ret >= 0) return ret;
    if (ret == MBEDTLS_ERR_SSL_PEER_CLOSE_NOTIFY || (ret == MBEDTLS_ERR_SSL_CONN_EOF && !t->failed)) return 0;
    return failed(t, ret, "read");
}
static int64_t tls_write(void *tls, const void *buf, int64_t n) {
    Tls *t = tls;
    for (int64_t done = 0; done < n; ) {
        int ret = mbedtls_ssl_write(&t->ssl, (const unsigned char *)buf + done, (size_t)(n - done));
        if (ret > 0) done += ret;
        else if (!again(ret)) return failed(t, ret, "write");
    }
    return n;
}
static void tls_finish(void *tls) {
    Tls *t = tls; int ret;
    do ret = mbedtls_ssl_close_notify(&t->ssl); while (again(ret));
    t->failed = 0;
}
static void tls_free(Tls *t) {
    mbedtls_ssl_free(&t->ssl);
    if (t->tail) t->tail->next = NULL;
    if (t->client) { mbedtls_ssl_config_free(&t->conf); mbedtls_x509_crt_free(&t->trust); }
    free(t);
}
static void tls_end(void *tls) { tls_free(tls); }

static const NvTlsOps OPS = { tls_read, tls_write, tls_finish, tls_end };

/* The SHA-256 of the certificate the other side showed, as 64 hex digits; "" if it showed none. */
static void shown(Tls *t, char hex[65]) {
    unsigned char hash[32]; size_t n = 0;
    const mbedtls_x509_crt *crt = mbedtls_ssl_get_peer_cert(&t->ssl);
    hex[0] = 0;
    if (!crt || psa_hash_compute(PSA_ALG_SHA_256, crt->raw.p, crt->raw.len, hash, sizeof hash, &n) != PSA_SUCCESS) return;
    for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", hash[i]);
}
/* A pin as it may be written (hex in either case, colons or spaces between) into 64 hex digits; false if it is not one. */
static bool pinned(NvStr *pin, char out[65]) {
    int n = 0;
    for (int64_t i = 0; i < pin->len; i++) {
        char c = pin->data[i];
        if (c == ':' || c == ' ') continue;
        if (c >= 'A' && c <= 'F') c = (char)(c - 'A' + 'a');
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')) || n == 64) return false;
        out[n++] = c;
    }
    out[n] = 0;
    return n == 64;
}

/* Greets the other side and, if that goes well, makes the connection an encrypted one. */
static bool greet(Tls *t, NvNetSock *s, const mbedtls_ssl_config *conf, const char *host) {
    int ret = mbedtls_ssl_setup(&t->ssl, conf);
    if (ret == 0 && host) ret = mbedtls_ssl_set_hostname(&t->ssl, host);
    if (ret != 0) { failed(t, ret, "set up TLS"); tls_free(t); return false; }
    mbedtls_ssl_set_bio(&t->ssl, t, bio_send, bio_recv, NULL);
    if (!nv_net_hold(s)) { tls_free(t); return false; }
    do ret = mbedtls_ssl_handshake(&t->ssl); while (again(ret));
    nv_net_release(s);
    if (ret != 0) { failed(t, ret, "the TLS handshake"); tls_free(t); return false; }
    /* A client has let the handshake finish whatever the certificate, so as to say what was wrong with it
       and which one it was; nothing has been sent or read under it yet. */
    char hex[65], info[400], text[200];
    uint32_t flags = t->client ? mbedtls_ssl_get_verify_result(&t->ssl) : 0;
    if (t->pin[0]) {
        shown(t, hex);
        volatile unsigned char differ = 0;
        for (int i = 0; i < 64; i++) differ |= (unsigned char)(hex[i] ^ t->pin[i]);
        if (hex[0] && !differ) flags = 0;
        else { snprintf(text, sizeof text, "it is not the pinned one: its SHA-256 is %s", hex[0] ? hex : "unknown, since none was shown"); flags = 1; }
    } else if (flags) {
        int n = mbedtls_x509_crt_verify_info(info, sizeof info, "", flags);
        while (n > 0 && (info[n - 1] == '\n' || info[n - 1] == ' ')) info[--n] = 0;
        for (char *p = info; *p; p++) if (*p == '\n') *p = ';';
        shown(t, hex);
        snprintf(text, sizeof text, "%.110s (its SHA-256 is %s)", n > 0 ? info : "it was not accepted", hex);
    }
    if (flags) { tls_finish(t); nv_net_fail(NV_NET_UNTRUSTED, text); tls_free(t); return false; }
    s->tls = t; s->ops = &OPS;
    return true;
}

static Tls *tls_new(NvNetSock *s, bool client) {
    Tls *t = calloc(1, sizeof *t);
    t->sock = s; t->client = client;
    mbedtls_ssl_init(&t->ssl);
    if (client) { mbedtls_ssl_config_init(&t->conf); mbedtls_x509_crt_init(&t->trust); }
    return t;
}
static NvNetSock *plain(NvStr *h) {
    NvNetSock *s = nv_net_sock(h);
    if (!s) return NULL;
    if (s->tls) return nv_net_fail(NV_NET_OTHER, "the connection is encrypted already");
    if (s->pos < s->len) return nv_net_fail(NV_NET_OTHER, "something was read from the connection before it was encrypted");
    return s;
}

/* ── what std.net calls ───────────────────────────────────────────────────── */

/* Encrypts a connection that was just made, as the side that asked for it, and checks who the other
   side is. Without a pin it must show a certificate for `host`, in date, that an authority signed which
   is trusted: those of the system and the program (system_roots), and those of `trust`, PEM text, if
   that is not NULL. With a pin, 64 hex digits, it must show the one certificate whose SHA-256 that is,
   and nothing else about it is asked: this is for a certificate of one's own making. With an identity,
   that is the certificate this side shows if the other asks for one (mutual TLS). False, with the
   reason said, if it does not; the connection is then of no more use. */
bool nv_tls_client(NvStr *h, NvStr *host, NvStr *trust, NvStr *pin, NvStr *identity) {
    NvNetSock *s = plain(h);
    if (!s || !ready()) return false;
    Identity *id = identity ? nv_handle_get(identity) : NULL;
    if (identity && !id) { nv_net_fail(NV_NET_OTHER, "not a TLS identity"); return false; }
    Tls *t = tls_new(s, true);
    if (pin && !pinned(pin, t->pin)) { tls_free(t); nv_net_fail(NV_NET_UNTRUSTED, "the pin is not a SHA-256: 64 hex digits"); return false; }
    mbedtls_x509_crt *roots = t->pin[0] ? NULL : system_roots();
    if (trust && !t->pin[0]) {
        if (mbedtls_x509_crt_parse(&t->trust, (const unsigned char *)trust->data, (size_t)trust->len + 1) < 0 || !t->trust.raw.p) {
            tls_free(t); nv_net_fail(NV_NET_UNTRUSTED, "the certificates to trust are not PEM text"); return false;
        }
        /* The system's come after the ones given: the list is read only, and taken apart again before it is freed. */
        for (t->tail = &t->trust; t->tail->next; t->tail = t->tail->next) { }
        t->tail->next = roots;
        roots = &t->trust;
    }
    if (!roots && !t->pin[0]) { tls_free(t); return false; }      /* system_roots has said why */
    int ret = mbedtls_ssl_config_defaults(&t->conf, MBEDTLS_SSL_IS_CLIENT, MBEDTLS_SSL_TRANSPORT_STREAM, MBEDTLS_SSL_PRESET_DEFAULT);
    if (ret != 0) { failed(t, ret, "set up TLS"); tls_free(t); return false; }
    /* OPTIONAL: the certificate is checked and the handshake goes on; greet() reads the verdict and decides. */
    mbedtls_ssl_conf_authmode(&t->conf, MBEDTLS_SSL_VERIFY_OPTIONAL);
    mbedtls_ssl_conf_ca_chain(&t->conf, roots, NULL);
    if (id && (ret = mbedtls_ssl_conf_own_cert(&t->conf, &id->chain, &id->key)) != 0) { failed(t, ret, "set up TLS"); tls_free(t); return false; }
    return greet(t, s, &t->conf, host->data);
}

/* The SHA-256 of an identity's own certificate, as 64 hex digits: what a client pins. */
NvStr *nv_tls_fingerprint(NvStr *identity) {
    Identity *id = nv_handle_get(identity);
    unsigned char hash[32]; size_t n = 0; char hex[65] = "";
    if (id && psa_hash_compute(PSA_ALG_SHA_256, id->chain.raw.p, id->chain.raw.len, hash, sizeof hash, &n) == PSA_SUCCESS)
        for (int i = 0; i < 32; i++) snprintf(hex + 2 * i, 3, "%02x", hash[i]);
    return nv_str_new(hex, (int64_t)strlen(hex));
}

/* Who a server is, from PEM text: its certificate, followed by those of whoever signed it up to an
   authority, and the private key of the first. NULL, with the reason said, if either cannot be read or
   they do not belong together. With `clients`, PEM text of authorities, a server of this identity asks
   whoever connects for a certificate that one of them signed, and goes no further without one.
   An identity lasts as long as the program. */
NvStr *nv_tls_identity(NvStr *certificates, NvStr *key, NvStr *clients) {
    char why[160], text[200];
    if (!ready()) return NULL;
    Identity *id = calloc(1, sizeof *id);
    mbedtls_ssl_config_init(&id->conf); mbedtls_x509_crt_init(&id->chain); mbedtls_pk_init(&id->key); mbedtls_x509_crt_init(&id->clients);
    const char *what = "the certificate";
    int ret = mbedtls_x509_crt_parse(&id->chain, (const unsigned char *)certificates->data, (size_t)certificates->len + 1);
    if (ret == 0) { what = "the private key"; ret = mbedtls_pk_parse_key(&id->key, (const unsigned char *)key->data, (size_t)key->len + 1, NULL, 0); }
    if (ret == 0) { what = "the identity"; ret = mbedtls_ssl_config_defaults(&id->conf, MBEDTLS_SSL_IS_SERVER, MBEDTLS_SSL_TRANSPORT_STREAM, MBEDTLS_SSL_PRESET_DEFAULT); }
    bool pair = true;
    if (ret == 0) { what = "the certificate and the key together"; pair = mbedtls_pk_check_pair(&id->chain.pk, &id->key) == 0; ret = pair ? 0 : -1; }
    if (ret == 0) ret = mbedtls_ssl_conf_own_cert(&id->conf, &id->chain, &id->key);
    if (ret == 0 && clients) {
        what = "the authorities of the clients' certificates";
        ret = mbedtls_x509_crt_parse(&id->clients, (const unsigned char *)clients->data, (size_t)clients->len + 1);
        if (ret == 0) {
            mbedtls_ssl_conf_ca_chain(&id->conf, &id->clients, NULL);
            mbedtls_ssl_conf_authmode(&id->conf, MBEDTLS_SSL_VERIFY_REQUIRED);
        }
    }
    if (ret != 0) {
        snprintf(text, sizeof text, "%s: %s", what, !pair ? "the key is not this certificate's" : ret > 0 ? "a part of it is not a certificate" : words(ret, why, sizeof why));
        mbedtls_ssl_config_free(&id->conf); mbedtls_x509_crt_free(&id->chain); mbedtls_pk_free(&id->key); mbedtls_x509_crt_free(&id->clients); free(id);
        return nv_net_fail(NV_NET_OTHER, text);
    }
    NvStr *h = nv_str_new("a TLS identity", 14);
    nv_handle_put(h, id);
    nv_net_fail(0, "");
    return h;
}

/* Encrypts a connection that a listener accepted, as the side that was asked: it shows the identity.
   False, with the reason said, if the other side does not follow; the connection is then of no more use. */
bool nv_tls_server(NvStr *h, NvStr *identity) {
    NvNetSock *s = plain(h);
    Identity *id = nv_handle_get(identity);
    if (!s) return false;
    if (!id) { nv_net_fail(NV_NET_OTHER, "not a TLS identity"); return false; }
    return greet(tls_new(s, false), s, &id->conf, NULL);
}

/* "TLSv1.3" or "TLSv1.2" for an encrypted connection, and "" for one that is not. */
NvStr *nv_tls_version(NvStr *h) {
    NvNetSock *s = nv_net_sock(h);
    const char *v = s && s->tls ? mbedtls_ssl_get_version(&((Tls *)s->tls)->ssl) : "";
    return nv_str_new(v, (int64_t)strlen(v));
}

/* Who the other side of an encrypted connection said it is: the subject of the certificate it showed,
   as "CN=alice, O=Example"; "" if it showed none (a client that was not asked) or nothing is encrypted. */
NvStr *nv_tls_peer_name(NvStr *h) {
    NvNetSock *s = nv_net_sock(h);
    char name[512] = "";
    const mbedtls_x509_crt *crt = s && s->tls ? mbedtls_ssl_get_peer_cert(&((Tls *)s->tls)->ssl) : NULL;
    if (crt && mbedtls_x509_dn_gets(name, sizeof name, &crt->subject) < 0) name[0] = 0;
    return nv_str_new(name, (int64_t)strlen(name));
}
/* The SHA-256 of that certificate, as 64 hex digits; "" if none was shown. */
NvStr *nv_tls_peer_fingerprint(NvStr *h) {
    NvNetSock *s = nv_net_sock(h);
    char hex[65] = "";
    if (s && s->tls) shown(s->tls, hex);
    return nv_str_new(hex, (int64_t)strlen(hex));
}

/* ── signatures that the library checks (std.crypto) ──────────────────────────
 * ES256 and PS256, as an identity provider signs a token with them. They are here, and not with RS256
 * and Ed25519 in nv_lib.c, because the library has them and writing them a second time would be writing
 * an elliptic curve; a program that checks one carries the library, as one that encrypts does. */

static bool verified(psa_key_type_t type, size_t bits, psa_algorithm_t alg, const unsigned char *key, size_t key_len,
                     NvStr *message, const unsigned char *sig, size_t sig_len) {
    lock();
    if (!g_ready) g_ready = psa_crypto_init() == PSA_SUCCESS;
    bool ok = g_ready;
    unlock();
    if (!ok) return false;
    psa_key_attributes_t attributes = PSA_KEY_ATTRIBUTES_INIT;
    psa_set_key_type(&attributes, type);
    if (bits) psa_set_key_bits(&attributes, bits);
    psa_set_key_usage_flags(&attributes, PSA_KEY_USAGE_VERIFY_MESSAGE);
    psa_set_key_algorithm(&attributes, alg);
    psa_key_id_t id = 0;
    if (psa_import_key(&attributes, key, key_len, &id) != PSA_SUCCESS) return false;
    ok = psa_verify_message(id, alg, (const unsigned char *)message->data, (size_t)message->len, sig, sig_len) == PSA_SUCCESS;
    psa_destroy_key(id);
    return ok;
}

/* ES256 (ECDSA on the curve P-256 with SHA-256): the key is the point's two numbers, 32 bytes each, and
   the signature its two, 64 bytes together, all in Base64 as a JWK and a token have them. */
bool nv_tls_verify_es256(NvStr *x, NvStr *y, NvStr *message, NvStr *signature) {
    int64_t xn, yn, sn; bool ok = false;
    unsigned char *xb = nv_base64_all(x, &xn), *yb = nv_base64_all(y, &yn), *sb = nv_base64_all(signature, &sn);
    if (xb && yb && sb && xn == 32 && yn == 32 && sn == 64) {
        unsigned char point[65];
        point[0] = 4; memcpy(point + 1, xb, 32); memcpy(point + 33, yb, 32);
        ok = verified(PSA_KEY_TYPE_ECC_PUBLIC_KEY(PSA_ECC_FAMILY_SECP_R1), 256, PSA_ALG_ECDSA(PSA_ALG_SHA_256), point, sizeof point, message, sb, 64);
    }
    free(xb); free(yb); free(sb);
    return ok;
}

/* The length of a DER length field, written at out when it is not NULL. */
static size_t der_len(unsigned char *out, size_t n) {
    if (n < 128) { if (out) out[0] = (unsigned char)n; return 1; }
    if (n < 256) { if (out) { out[0] = 0x81; out[1] = (unsigned char)n; } return 2; }
    if (out) { out[0] = 0x82; out[1] = (unsigned char)(n >> 8); out[2] = (unsigned char)n; }
    return 3;
}
/* A positive INTEGER of DER from the bytes of a number: the zeros in front taken off, and one put back if the top bit is set. */
static size_t der_int(unsigned char *out, const unsigned char *d, size_t n) {
    while (n > 1 && d[0] == 0) { d++; n--; }
    size_t pad = d[0] & 0x80 ? 1 : 0, at = 0;
    out[at++] = 0x02; at += der_len(out + at, n + pad);
    if (pad) out[at++] = 0;
    memcpy(out + at, d, n);
    return at + n;
}

/* PS256 (RSASSA-PSS with SHA-256 and a salt as long as the hash): the key is its modulus and exponent in
   Base64, as for RS256, and of 2048 to 8192 bits. */
bool nv_tls_verify_ps256(NvStr *modulus, NvStr *exponent, NvStr *message, NvStr *signature) {
    int64_t nn, en, sn; bool ok = false;
    unsigned char *nb = nv_base64_all(modulus, &nn), *eb = nv_base64_all(exponent, &en), *sb = nv_base64_all(signature, &sn);
    const unsigned char *np = nb;
    if (nb) while (nn > 1 && *np == 0) { np++; nn--; }
    if (nb && eb && sb && nn >= 256 && nn <= 1024 && en >= 1 && en <= 8 && sn == nn) {
        unsigned char *body = malloc((size_t)nn + (size_t)en + 16), *key = malloc((size_t)nn + (size_t)en + 24);
        size_t b = der_int(body, np, (size_t)nn);
        b += der_int(body + b, eb, (size_t)en);
        size_t k = 0;
        key[k++] = 0x30; k += der_len(key + k, b);
        memcpy(key + k, body, b); k += b;
        ok = verified(PSA_KEY_TYPE_RSA_PUBLIC_KEY, 0, PSA_ALG_RSA_PSS(PSA_ALG_SHA_256), key, k, message, sb, (size_t)sn);
        free(body); free(key);
    }
    free(nb); free(eb); free(sb);
    return ok;
}
