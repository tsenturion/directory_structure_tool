#define _GNU_SOURCE
#include <archive.h>
#include <archive_entry.h>
#include <jni.h>
#include <locale.h>
#include <lzma.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

enum archive_failure {
    INVALID_ARCHIVE,
    PASSWORD_REQUIRED,
    UNSUPPORTED_FORMAT,
    UNSAFE_PATH,
    EXPANDED_SIZE,
};

/* Словарь LZMA выделяется до чтения распакованных данных и ограничивается отдельно. */
lzma_ret __real_lzma_raw_decoder(lzma_stream *stream, const lzma_filter *filters);

lzma_ret __wrap_lzma_raw_decoder(lzma_stream *stream, const lzma_filter *filters) {
    uint64_t memory = lzma_raw_decoder_memusage(filters);
    if (memory != UINT64_MAX && memory > 96 * UINT64_C(1024) * 1024) {
        return LZMA_MEMLIMIT_ERROR;
    }
    return __real_lzma_raw_decoder(stream, filters);
}

#ifndef _WIN32
struct utf8_locale {
    locale_t current;
    locale_t previous;
};

static struct utf8_locale enter_utf8_locale(void) {
    locale_t current = newlocale(LC_CTYPE_MASK, "C.UTF-8", (locale_t)0);
    return (struct utf8_locale){current, current ? uselocale(current) : (locale_t)0};
}

static void leave_utf8_locale(struct utf8_locale locale) {
    if (locale.previous) uselocale(locale.previous);
    if (locale.current) freelocale(locale.current);
}
#endif

static void fail(JNIEnv *env, enum archive_failure code) {
    jclass type = (*env)->FindClass(env, "dev/tsenturion/workreport/NativeArchiveError");
    if (!type) return;
    jmethodID ctor = (*env)->GetMethodID(env, type, "<init>", "(I)V");
    if (!ctor) return;
    jthrowable error = (jthrowable)(*env)->NewObject(env, type, ctor, (jint)code);
    if (error) (*env)->Throw(env, error);
}

static enum archive_failure failure_of(struct archive *reader) {
    if (archive_read_has_encrypted_entries(reader) == 1) return PASSWORD_REQUIRED;
    const char *message = archive_error_string(reader);
    if (!message) return INVALID_ARCHIVE;
    if (strstr(message, "encrypted") || strstr(message, "ncryption") || strstr(message, "Crypto codec")) {
        return PASSWORD_REQUIRED;
    }
    if (strstr(message, "Lzma library error: Out of memory")) return EXPANDED_SIZE;
    if (strstr(message, "nsupported") || strstr(message, "not supported") ||
        strstr(message, "Unknown codec") || strstr(message, "subsequent volume") ||
        strstr(message, "support unavailable")) {
        return UNSUPPORTED_FORMAT;
    }
    return INVALID_ARCHIVE;
}

JNIEXPORT jlong JNICALL Java_dev_tsenturion_workreport_NativeArchive_open(
    JNIEnv *env, jobject instance, jbyteArray path, jboolean rar
) {
    (void)instance;
    jsize size = (*env)->GetArrayLength(env, path);
    char *filename = malloc((size_t)size + 1);
    struct archive *reader = archive_read_new();
    if (!filename || !reader) {
        free(filename);
        if (reader) archive_read_free(reader);
        fail(env, INVALID_ARCHIVE);
        return 0;
    }
    (*env)->GetByteArrayRegion(env, path, 0, size, (jbyte *)filename);
    filename[size] = '\0';

#ifndef _WIN32
    struct utf8_locale locale = enter_utf8_locale();
#endif
    int status = archive_read_support_filter_none(reader);
    if (status == ARCHIVE_OK) {
        status = rar ? archive_read_support_format_rar(reader) : archive_read_support_format_7zip(reader);
    }
    if (status == ARCHIVE_OK && rar) status = archive_read_support_format_rar5(reader);
    if (status == ARCHIVE_OK) status = archive_read_open_filename(reader, filename, 16384);
#ifndef _WIN32
    leave_utf8_locale(locale);
#endif
    free(filename);
    if (status != ARCHIVE_OK) {
        enum archive_failure failure = failure_of(reader);
        archive_read_free(reader);
        fail(env, failure);
        return 0;
    }
    return (jlong)(intptr_t)reader;
}

static jobject make_entry(JNIEnv *env, struct archive_entry *entry) {
    int type = archive_entry_filetype(entry);
    if ((type != AE_IFREG && type != AE_IFDIR) || archive_entry_hardlink(entry) || archive_entry_symlink(entry)) {
        fail(env, UNSAFE_PATH);
        return NULL;
    }
    const char *path = archive_entry_pathname_utf8(entry);
    if (!path) path = archive_entry_pathname(entry);
    if (!path) {
        fail(env, UNSAFE_PATH);
        return NULL;
    }
    size_t length = strlen(path);
    if (length > 4 * 4096) {
        fail(env, UNSAFE_PATH);
        return NULL;
    }
    jbyteArray name = (*env)->NewByteArray(env, (jsize)length);
    if (!name) return NULL;
    (*env)->SetByteArrayRegion(env, name, 0, (jsize)length, (const jbyte *)path);
    jclass member = (*env)->FindClass(env, "dev/tsenturion/workreport/NativeArchiveEntry");
    if (!member) return NULL;
    jmethodID ctor = (*env)->GetMethodID(env, member, "<init>", "([BJZ)V");
    if (!ctor) return NULL;
    jlong size = archive_entry_size_is_set(entry) ? archive_entry_size(entry) : -1;
    return (*env)->NewObject(env, member, ctor, name, size, (jboolean)(type == AE_IFDIR));
}

JNIEXPORT jobject JNICALL Java_dev_tsenturion_workreport_NativeArchive_next(
    JNIEnv *env, jobject instance, jlong handle
) {
    (void)instance;
    struct archive *reader = (struct archive *)(intptr_t)handle;
    struct archive_entry *entry = NULL;
#ifndef _WIN32
    struct utf8_locale locale = enter_utf8_locale();
#endif
    int status = archive_read_next_header(reader, &entry);
    jobject result = NULL;
    if (status == ARCHIVE_OK) {
        if (archive_entry_is_encrypted(entry)) fail(env, PASSWORD_REQUIRED);
        else result = make_entry(env, entry);
    } else if (status != ARCHIVE_EOF) {
        fail(env, failure_of(reader));
    }
#ifndef _WIN32
    leave_utf8_locale(locale);
#endif
    return result;
}

JNIEXPORT jint JNICALL Java_dev_tsenturion_workreport_NativeArchive_read(
    JNIEnv *env, jobject instance, jlong handle, jbyteArray buffer, jint offset, jint length
) {
    (void)instance;
    if (length == 0) return 0;
    struct archive *reader = (struct archive *)(intptr_t)handle;
    unsigned char bytes[8192];
    size_t capacity = (size_t)length < sizeof(bytes) ? (size_t)length : sizeof(bytes);
    la_ssize_t count = archive_read_data(reader, bytes, capacity);
    if (count < 0) {
        fail(env, failure_of(reader));
        return -1;
    }
    if (count == 0) return -1;
    (*env)->SetByteArrayRegion(env, buffer, offset, (jsize)count, (const jbyte *)bytes);
    return (jint)count;
}

JNIEXPORT void JNICALL Java_dev_tsenturion_workreport_NativeArchive_close(
    JNIEnv *env, jobject instance, jlong handle
) {
    (void)env;
    (void)instance;
    archive_read_free((struct archive *)(intptr_t)handle);
}
