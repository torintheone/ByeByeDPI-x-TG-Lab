// Checks a command with the argument parser of the bundled engine without starting it.
#include <getopt.h>
#include <jni.h>
#include <pthread.h>
#include <stdlib.h>
#include <string.h>

#include "byedpi/params.h"
#include "main.h"

int parse_args(int argc, char **argv);

static pthread_mutex_t validate_mutex = PTHREAD_MUTEX_INITIALIZER;

JNIEXPORT jboolean JNICALL
Java_io_github_romanvht_byedpi_autotune_CommandValidator_nativeAccepts(JNIEnv *env, __attribute__((unused)) jclass type, jobjectArray args) {
    int count = (*env)->GetArrayLength(env, args);
    char **argv = calloc(count + 2, sizeof(char *));
    // parse_args may reorder argv, so the strings are released through a second array.
    char **owned = calloc(count + 1, sizeof(char *));
    jboolean accepted = JNI_FALSE;
    if (!argv || !owned) goto cleanup;

    static char name[] = "ciadpi";
    argv[0] = name;
    for (int i = 0; i < count; i++) {
        jstring arg = (jstring) (*env)->GetObjectArrayElement(env, args, i);
        const char *text = arg ? (*env)->GetStringUTFChars(env, arg, NULL) : NULL;
        if (!text) goto cleanup;
        owned[i] = argv[i + 1] = strdup(text);
        (*env)->ReleaseStringUTFChars(env, arg, text);
        (*env)->DeleteLocalRef(env, arg);
        if (!argv[i + 1]) goto cleanup;
    }

    pthread_mutex_lock(&validate_mutex);
    struct params saved = params;
    optind = 1;
#ifdef __ANDROID__
    optreset = 1;
#endif
    opterr = 0;
    accepted = parse_args(count + 1, argv) == 0 ? JNI_TRUE : JNI_FALSE;
    clear_params(NULL, NULL);
    free(params.need_free);
    params = saved;
    pthread_mutex_unlock(&validate_mutex);

cleanup:
    for (int i = 0; owned && i < count; i++) free(owned[i]);
    free(owned);
    free(argv);
    return accepted;
}
