#include <git2.h>
#include <git2/sys/transport.h>
#include <jni.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>

#define TRANSFER_BUFFER 8192
#define MAX_UPLOAD_REQUEST 65536
#define MAX_TREE_PATH 4096
#define MAX_PACK_OBJECTS 4096
#define MAX_OBJECT_BYTES (16 * 1024 * 1024)
#define MAX_METADATA_BYTES (1024 * 1024)
#define HEADS_PREFIX "refs/heads/"

struct snapshot {
    JNIEnv *env;
    jobject bridge;
    jbyteArray buffer;
    jmethodID open;
    jmethodID read;
    jmethodID close;
    jmethodID progress;
    jmethodID prepare;
    jmethodID write_blob;
    jmethodID failure;
    git_repository *repo;
    git_odb *odb;
};

struct https_transport {
    git_smart_subtransport base;
    struct snapshot *snapshot;
};

struct https_stream {
    git_smart_subtransport_stream base;
    struct snapshot *snapshot;
    int upload;
    int opened;
    size_t request_size;
    char *request;
};

static void report_failure(struct snapshot *state, int code) {
    (*state->env)->CallVoidMethod(state->env, state->bridge, state->failure, (jint)code);
}

static int stream_read(git_smart_subtransport_stream *base, char *out, size_t capacity, size_t *written) {
    struct https_stream *stream = (struct https_stream *)base;
    struct snapshot *state = stream->snapshot;
    JNIEnv *env = state->env;
    *written = 0;
    if (!stream->opened) {
        jbyteArray request = NULL;
        if (stream->upload) {
            if (stream->request_size == 0) return GIT_EUSER;
            request = (*env)->NewByteArray(env, (jsize)stream->request_size);
            if (!request) return GIT_EUSER;
            (*env)->SetByteArrayRegion(env, request, 0, (jsize)stream->request_size, (const jbyte *)stream->request);
        }
        jboolean ok = (*env)->CallBooleanMethod(env, state->bridge, state->open, request);
        if (request) (*env)->DeleteLocalRef(env, request);
        if (!ok || (*env)->ExceptionCheck(env)) return GIT_EUSER;
        stream->opened = 1;
    }
    jint limit = capacity < TRANSFER_BUFFER ? (jint)capacity : TRANSFER_BUFFER;
    jint count = (*env)->CallIntMethod(env, state->bridge, state->read, state->buffer, limit);
    if (count < -1 || count > limit || (*env)->ExceptionCheck(env)) return GIT_EUSER;
    if (count > 0) {
        (*env)->GetByteArrayRegion(env, state->buffer, 0, count, (jbyte *)out);
        *written = (size_t)count;
    }
    return 0;
}

static int stream_write(git_smart_subtransport_stream *base, const char *bytes, size_t length) {
    struct https_stream *stream = (struct https_stream *)base;
    if (!stream->upload || stream->opened || length > MAX_UPLOAD_REQUEST - stream->request_size) return GIT_EUSER;
    if (!length) return 0;
    size_t size = stream->request_size + length;
    char *request = realloc(stream->request, size);
    if (!request) return GIT_EUSER;
    memcpy(request + stream->request_size, bytes, length);
    stream->request = request;
    stream->request_size = size;
    return 0;
}

static void stream_free(git_smart_subtransport_stream *base) {
    struct https_stream *stream = (struct https_stream *)base;
    JNIEnv *env = stream->snapshot->env;
    if (stream->opened && !(*env)->ExceptionCheck(env)) {
        (*env)->CallVoidMethod(env, stream->snapshot->bridge, stream->snapshot->close);
    }
    free(stream->request);
    free(stream);
}

static int transport_action(git_smart_subtransport_stream **out, git_smart_subtransport *base,
                            const char *url, git_smart_service_t service) {
    (void)url;
    if (service != GIT_SERVICE_UPLOADPACK_LS && service != GIT_SERVICE_UPLOADPACK) return GIT_EUSER;
    struct https_stream *stream = calloc(1, sizeof(*stream));
    if (!stream) return GIT_EUSER;
    stream->base.subtransport = base;
    stream->base.read = stream_read;
    stream->base.write = stream_write;
    stream->base.free = stream_free;
    stream->snapshot = ((struct https_transport *)base)->snapshot;
    stream->upload = service == GIT_SERVICE_UPLOADPACK;
    *out = &stream->base;
    return 0;
}

static int transport_close(git_smart_subtransport *base) {
    (void)base;
    return 0;
}

static void transport_free(git_smart_subtransport *base) {
    free(base);
}

static int make_subtransport(git_smart_subtransport **out, git_transport *owner, void *payload) {
    (void)owner;
    struct https_transport *transport = calloc(1, sizeof(*transport));
    if (!transport) return GIT_EUSER;
    transport->base.action = transport_action;
    transport->base.close = transport_close;
    transport->base.free = transport_free;
    transport->snapshot = payload;
    *out = &transport->base;
    return 0;
}

static int make_transport(git_transport **out, git_remote *owner, void *payload) {
    git_smart_subtransport_definition definition = {make_subtransport, 1, payload};
    return git_transport_smart(out, owner, &definition);
}

static int transfer_progress(const git_indexer_progress *stats, void *payload) {
    (void)stats;
    struct snapshot *state = payload;
    JNIEnv *env = state->env;
    return (*env)->CallBooleanMethod(env, state->bridge, state->progress) ? 0 : GIT_EUSER;
}

static int download_head(struct snapshot *state, const char *url, const char *requested, git_oid *head) {
    git_remote *remote = NULL;
    git_buf branch = GIT_BUF_INIT;
    const git_remote_head **refs;
    size_t count;
    git_fetch_options fetch = GIT_FETCH_OPTIONS_INIT;
    fetch.callbacks.transport = make_transport;
    fetch.callbacks.transfer_progress = transfer_progress;
    fetch.callbacks.payload = state;
    fetch.depth = 1;
    fetch.download_tags = GIT_REMOTE_DOWNLOAD_TAGS_NONE;
    fetch.follow_redirects = GIT_REMOTE_REDIRECT_NONE;

    int result = git_remote_create_anonymous(&remote, state->repo, url);
    if (result == 0) result = git_remote_connect(remote, GIT_DIRECTION_FETCH, &fetch.callbacks, NULL, NULL);
    if (result == 0 && !requested) result = git_remote_default_branch(&branch, remote);
    if (result == 0) result = git_remote_ls(&refs, &count, remote);
    if (result == 0) {
        result = GIT_ENOTFOUND;
        for (size_t i = 0; i < count; i++) {
            const char *name = refs[i]->name;
            if (requested) {
                if (strncmp(name, HEADS_PREFIX, sizeof(HEADS_PREFIX) - 1) != 0 ||
                    strcmp(name + sizeof(HEADS_PREFIX) - 1, requested) != 0) continue;
            } else if (strcmp(name, branch.ptr) != 0) continue;
            git_oid_cpy(head, &refs[i]->oid);
            char *names[] = {(char *)name};
            git_strarray refspecs = {names, 1};
            result = git_remote_download(remote, &refspecs, &fetch);
            break;
        }
    }
    if (result != 0 && !(*state->env)->ExceptionCheck(state->env)) {
        const git_error *error = git_error_last();
        const char *message = error ? error->message : NULL;
        int limit = message && (strstr(message, "too many objects") || strstr(message, "overly large object"));
        report_failure(state, limit ? 1 : (requested && result == GIT_ENOTFOUND ? 3 : 0));
    }
    git_buf_dispose(&branch);
    git_remote_free(remote);
    return result;
}

static jobjectArray remote_branches(struct snapshot *state, const char *url) {
    git_remote *remote = NULL;
    git_remote_callbacks callbacks = GIT_REMOTE_CALLBACKS_INIT;
    callbacks.transport = make_transport;
    callbacks.payload = state;
    const git_remote_head **refs;
    size_t count;
    jobjectArray branches = NULL;
    JNIEnv *env = state->env;
    if (git_remote_create_detached(&remote, url) != 0 ||
        git_remote_connect(remote, GIT_DIRECTION_FETCH, &callbacks, NULL, NULL) != 0 ||
        git_remote_ls(&refs, &count, remote) != 0) goto done;

    size_t heads = 0;
    size_t prefix = sizeof(HEADS_PREFIX) - 1;
    for (size_t i = 0; i < count; i++) {
        if (strncmp(refs[i]->name, HEADS_PREFIX, prefix) == 0 && ++heads > MAX_PACK_OBJECTS) {
            report_failure(state, 1);
            goto done;
        }
    }
    jclass array_class = (*env)->FindClass(env, "[B");
    if (!array_class) goto done;
    branches = (*env)->NewObjectArray(env, (jsize)heads, array_class, NULL);
    if (!branches) goto done;
    for (size_t i = 0, j = 0; i < count; i++) {
        if (strncmp(refs[i]->name, HEADS_PREFIX, prefix) != 0) continue;
        const char *name = refs[i]->name + prefix;
        jsize size = (jsize)strlen(name);
        jbyteArray bytes = (*env)->NewByteArray(env, size);
        if (!bytes) goto done;
        (*env)->SetByteArrayRegion(env, bytes, 0, size, (const jbyte *)name);
        (*env)->SetObjectArrayElement(env, branches, (jsize)j++, bytes);
        (*env)->DeleteLocalRef(env, bytes);
    }
done:
    git_remote_free(remote);
    return branches;
}

static int object_size(struct snapshot *state, const git_oid *oid, git_object_t expected, size_t limit, size_t *size) {
    git_object_t type;
    if (git_odb_read_header(size, &type, state->odb, oid) != 0 || type != expected) return GIT_EUSER;
    if (*size <= limit) return 0;
    report_failure(state, 1);
    return GIT_EUSER;
}

static int visit_tree(const char *root, const git_tree_entry *entry, void *payload) {
    struct snapshot *state = payload;
    JNIEnv *env = state->env;
    const char *name = git_tree_entry_name(entry);
    size_t parent = strlen(root);
    size_t length = strlen(name);
    if (!length || parent + length > MAX_TREE_PATH || strchr(name, '/') || strchr(name, '\\') ||
        !strcmp(name, ".") || !strcmp(name, "..")) {
        report_failure(state, 2);
        return GIT_EUSER;
    }
    char path[MAX_TREE_PATH];
    memcpy(path, root, parent);
    memcpy(path + parent, name, length);
    git_filemode_t mode = git_tree_entry_filemode(entry);
    int kind = mode == GIT_FILEMODE_TREE ? 1 : (mode == GIT_FILEMODE_BLOB || mode == GIT_FILEMODE_BLOB_EXECUTABLE ? 2 : 0);
    const git_oid *oid = git_tree_entry_id(entry);
    size_t size = 0;
    if (kind == 2 && object_size(state, oid, GIT_OBJECT_BLOB, MAX_OBJECT_BYTES, &size) != 0) return GIT_EUSER;
    if (kind == 1 && object_size(state, oid, GIT_OBJECT_TREE, MAX_METADATA_BYTES, &size) != 0) return GIT_EUSER;
    jbyteArray bytes = (*env)->NewByteArray(env, (jsize)(parent + length));
    if (!bytes) return GIT_EUSER;
    (*env)->SetByteArrayRegion(env, bytes, 0, (jsize)(parent + length), (const jbyte *)path);
    jint action = (*env)->CallIntMethod(env, state->bridge, state->prepare, bytes, (jint)kind, (jlong)size);
    (*env)->DeleteLocalRef(env, bytes);
    if (action < 0 || (*env)->ExceptionCheck(env)) return GIT_EUSER;
    if (action == 0) return 1;
    if (kind != 2) return 0;
    git_blob *blob = NULL;
    if (git_blob_lookup(&blob, state->repo, oid) != 0) return GIT_EUSER;
    int ok = git_blob_rawsize(blob) == size &&
        (*env)->CallBooleanMethod(env, state->bridge, state->write_blob, (jlong)(intptr_t)blob, (jlong)size);
    git_blob_free(blob);
    return ok && !(*env)->ExceptionCheck(env) ? 0 : GIT_EUSER;
}

static int write_scope(struct snapshot *state, git_tree *root, const char *path, jboolean file) {
    if (!*path) return git_tree_walk(root, GIT_TREEWALK_PRE, visit_tree, state);
    git_tree_entry *entry = NULL;
    int result = git_tree_entry_bypath(&entry, root, path);
    git_filemode_t mode = result == 0 ? git_tree_entry_filemode(entry) : 0;
    if (file && (mode == GIT_FILEMODE_BLOB || mode == GIT_FILEMODE_BLOB_EXECUTABLE)) {
        result = visit_tree("", entry, state);
    } else if (!file && mode == GIT_FILEMODE_TREE) {
        const git_oid *oid = git_tree_entry_id(entry);
        git_tree *tree = NULL;
        size_t size;
        result = object_size(state, oid, GIT_OBJECT_TREE, MAX_METADATA_BYTES, &size);
        if (result == 0) result = git_tree_lookup(&tree, state->repo, oid);
        if (result == 0) result = git_tree_walk(tree, GIT_TREEWALK_PRE, visit_tree, state);
        git_tree_free(tree);
    } else {
        report_failure(state, 4);
        result = GIT_ENOTFOUND;
    }
    git_tree_entry_free(entry);
    return result;
}

JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *unused) {
    (void)vm;
    (void)unused;
    if (git_libgit2_init() < 0) return JNI_ERR;
    if (git_libgit2_opts(GIT_OPT_SET_PACK_MAX_OBJECTS, (size_t)MAX_PACK_OBJECTS) != 0 ||
        git_libgit2_opts(GIT_OPT_SET_PACK_MAX_OBJECT_SIZE, (size_t)MAX_OBJECT_BYTES) != 0) {
        git_libgit2_shutdown();
        return JNI_ERR;
    }
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL JNI_OnUnload(JavaVM *vm, void *unused) {
    (void)vm;
    (void)unused;
    git_libgit2_shutdown();
}

static int init_exchange(struct snapshot *state, JNIEnv *env, jobject bridge) {
    state->env = env;
    state->bridge = bridge;
    jclass cls = (*env)->GetObjectClass(env, bridge);
    state->open = (*env)->GetMethodID(env, cls, "open", "([B)Z");
    state->read = (*env)->GetMethodID(env, cls, "read", "([BI)I");
    state->close = (*env)->GetMethodID(env, cls, "close", "()V");
    state->progress = (*env)->GetMethodID(env, cls, "progress", "()Z");
    state->prepare = (*env)->GetMethodID(env, cls, "prepare", "([BIJ)I");
    state->write_blob = (*env)->GetMethodID(env, cls, "writeBlob", "(JJ)Z");
    state->failure = (*env)->GetMethodID(env, cls, "nativeFailure", "(I)V");
    if ((*env)->ExceptionCheck(env)) return 0;
    state->buffer = (*env)->NewByteArray(env, TRANSFER_BUFFER);
    return state->buffer != NULL;
}

JNIEXPORT jobjectArray JNICALL Java_dev_tsenturion_workreport_NativeGit_branches(
    JNIEnv *env, jobject instance, jstring url, jobject bridge
) {
    (void)instance;
    struct snapshot state = {0};
    if (!init_exchange(&state, env, bridge)) return NULL;
    const char *address = (*env)->GetStringUTFChars(env, url, NULL);
    if (!address) return NULL;
    jobjectArray result = remote_branches(&state, address);
    (*env)->ReleaseStringUTFChars(env, url, address);
    return result;
}

static char *copy_utf8(JNIEnv *env, jbyteArray value) {
    if (!value) return NULL;
    jsize size = (*env)->GetArrayLength(env, value);
    char *bytes = malloc((size_t)size + 1);
    if (bytes) {
        (*env)->GetByteArrayRegion(env, value, 0, size, (jbyte *)bytes);
        bytes[size] = '\0';
    }
    return bytes;
}

JNIEXPORT jstring JNICALL Java_dev_tsenturion_workreport_NativeGit_snapshot(
    JNIEnv *env, jobject instance, jstring directory, jstring url, jbyteArray ref, jbyteArray subpath, jboolean file, jobject bridge
) {
    (void)instance;
    struct snapshot state = {0};
    if (!init_exchange(&state, env, bridge)) return NULL;

    const char *path = (*env)->GetStringUTFChars(env, directory, NULL);
    if (!path) return NULL;
    const char *address = (*env)->GetStringUTFChars(env, url, NULL);
    git_oid revision;
    git_commit *commit = NULL;
    git_tree *tree = NULL;
    size_t size;
    jstring result = NULL;
    char *branch = copy_utf8(env, ref);
    char *scope = copy_utf8(env, subpath);
    if (address && scope && (!ref || branch) && git_repository_init(&state.repo, path, 1) == 0 &&
        download_head(&state, address, branch, &revision) == 0 &&
        git_repository_odb(&state.odb, state.repo) == 0 &&
        object_size(&state, &revision, GIT_OBJECT_COMMIT, MAX_METADATA_BYTES, &size) == 0 &&
        git_commit_lookup(&commit, state.repo, &revision) == 0 &&
        object_size(&state, git_commit_tree_id(commit), GIT_OBJECT_TREE, MAX_METADATA_BYTES, &size) == 0 &&
        git_commit_tree(&tree, commit) == 0 &&
        write_scope(&state, tree, scope, file) == 0) {
        char hex[GIT_OID_SHA1_HEXSIZE + 1];
        git_oid_tostr(hex, sizeof(hex), &revision);
        result = (*env)->NewStringUTF(env, hex);
    }
    git_tree_free(tree);
    git_commit_free(commit);
    git_odb_free(state.odb);
    git_repository_free(state.repo);
    free(branch);
    free(scope);
    if (address) (*env)->ReleaseStringUTFChars(env, url, address);
    (*env)->ReleaseStringUTFChars(env, directory, path);
    return result;
}

JNIEXPORT void JNICALL Java_dev_tsenturion_workreport_NativeGit_readBlob(
    JNIEnv *env, jobject instance, jlong handle, jlong position, jbyteArray buffer, jint offset, jint count
) {
    (void)instance;
    const git_blob *blob = (const git_blob *)(intptr_t)handle;
    const jbyte *bytes = git_blob_rawcontent(blob);
    (*env)->SetByteArrayRegion(env, buffer, offset, count, bytes + position);
}
