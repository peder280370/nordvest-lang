/* What Nordvest changes in the cryptography under Mbed TLS (TF-PSA-Crypto). Named by
 * TF_PSA_CRYPTO_USER_CONFIG_FILE, so it is read after the library's own crypto_config.h. No keys are
 * kept on disk, no file is read by the library (the runtime reads them), and tasks are threads. */
#undef MBEDTLS_PSA_CRYPTO_STORAGE_C
#undef MBEDTLS_PSA_ITS_FILE_C
#undef MBEDTLS_FS_IO
#undef MBEDTLS_SELF_TEST
#undef MBEDTLS_LMS_C
#define MBEDTLS_THREADING_C
#if !defined(_WIN32)
#define MBEDTLS_THREADING_PTHREAD
#endif
