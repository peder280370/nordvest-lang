/* nv_platform_keychain.c: the certificate authorities that a Mac keeps in its keychain.
 *
 * Part of the platform layer, as nv_platform_metal.m is: compiled on a Mac only, into the TLS library,
 * and so linked, with the Security framework, only into a program that encrypts. The authorities that
 * macOS ships are not read here: the program carries a set and the system keeps a file. What no file
 * holds is what this user (the login keychain) or this machine's administrator (the System keychain)
 * has added and marked as trusted: a company's own authority, or one made for development.
 *
 * A certificate that was marked as never to be trusted is not given; one that macOS ships and the user
 * has since marked so is still among those the program carries, which is a known limit.
 */
#include "nv_platform.h"
#include <CoreFoundation/CoreFoundation.h>
#include <Security/Security.h>

/* True if the settings of a certificate in one domain say: trust this as an authority for servers. */
static bool trusted(SecCertificateRef cert, SecTrustSettingsDomain domain) {
    CFArrayRef settings = NULL;
    if (SecTrustSettingsCopyTrustSettings(cert, domain, &settings) != errSecSuccess || !settings) return false;
    CFIndex n = CFArrayGetCount(settings);
    bool ok = n == 0;                                   /* no entries: trusted for everything */
    for (CFIndex i = 0; i < n; i++) {
        CFDictionaryRef d = CFArrayGetValueAtIndex(settings, i);
        /* An entry for one application or one host name says nothing about servers in general. */
        if (CFDictionaryContainsKey(d, kSecTrustSettingsApplication) || CFDictionaryContainsKey(d, kSecTrustSettingsPolicyString)) continue;
        SecPolicyRef policy = (SecPolicyRef)CFDictionaryGetValue(d, kSecTrustSettingsPolicy);
        if (policy) {
            CFDictionaryRef properties = SecPolicyCopyProperties(policy);
            CFTypeRef oid = properties ? CFDictionaryGetValue(properties, kSecPolicyOid) : NULL;
            bool servers = oid && (CFEqual(oid, kSecPolicyAppleSSL) || CFEqual(oid, kSecPolicyAppleX509Basic));
            if (properties) CFRelease(properties);
            if (!servers) continue;
        }
        int32_t result = kSecTrustSettingsResultTrustRoot;      /* what an entry means that does not say */
        CFNumberRef said = CFDictionaryGetValue(d, kSecTrustSettingsResult);
        if (said) CFNumberGetValue(said, kCFNumberSInt32Type, &result);
        if (result == kSecTrustSettingsResultDeny) { ok = false; break; }
        if (result == kSecTrustSettingsResultTrustRoot || result == kSecTrustSettingsResultTrustAsRoot) ok = true;
    }
    CFRelease(settings);
    return ok;
}

int64_t nv_plat_keychain_roots(void (*each)(const unsigned char *der, int64_t size, void *ctx), void *ctx) {
    static const SecTrustSettingsDomain DOMAINS[] = { kSecTrustSettingsDomainUser, kSecTrustSettingsDomainAdmin };
    int64_t count = 0;
    for (int k = 0; k < 2; k++) {
        CFArrayRef certs = NULL;
        if (SecTrustSettingsCopyCertificates(DOMAINS[k], &certs) != errSecSuccess || !certs) continue;
        for (CFIndex i = 0; i < CFArrayGetCount(certs); i++) {
            SecCertificateRef cert = (SecCertificateRef)CFArrayGetValueAtIndex(certs, i);
            if (!trusted(cert, DOMAINS[k])) continue;
            CFDataRef der = SecCertificateCopyData(cert);
            if (!der) continue;
            each(CFDataGetBytePtr(der), (int64_t)CFDataGetLength(der), ctx);
            CFRelease(der);
            count++;
        }
        CFRelease(certs);
    }
    return count;
}
