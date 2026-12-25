#include <stdint.h>
#include <stddef.h>
#ifdef __ANDROID__
#include <jni.h>
#endif

typedef unsigned long long U;
void nexus_kernel(const U * restrict x, U * restrict y) {
 U v0 = x[0];
 U v1 = x[1];
 U v2 = x[2];
 U v3 = x[3];
 U v4 = 35ULL;
 U v5 = 25ULL;
 U v6 = 20ULL;
 U v7 = 20ULL;
 U v8 = v0 * v4;
 U v9 = v1 * v5;
 U v10 = v2 * v6;
 U v11 = v3 * v7;
 U v12 = v8 + v9;
 U v13 = v10 + v11;
 U v14 = v12 + v13;
 U v15 = 11400714819323198485ULL;
 U v16 = v14 ^ v15;
 U v17 = v16 * v15;
 y[0] = v14;
 y[1] = v17;
}

#define NEXUS_N_IN 4
#define NEXUS_N_OUT 2

void nexus_android_run(const uint64_t *in, uint64_t *out) {
    nexus_kernel((const U *)in, (U *)out);
}

#ifdef __ANDROID__
JNIEXPORT jlongArray JNICALL Java_com_nexus_androidoptimizer_nexus_NexusNative_nxiScoreMixerRaw(JNIEnv *env, jclass clazz, jlongArray inputs) {
    (void)clazz;
    if (!inputs || (*env)->GetArrayLength(env, inputs) < NEXUS_N_IN) return NULL;
    uint64_t in_buf[NEXUS_N_IN ? NEXUS_N_IN : 1];
    uint64_t out_buf[NEXUS_N_OUT ? NEXUS_N_OUT : 1];
    (*env)->GetLongArrayRegion(env, inputs, 0, NEXUS_N_IN, (jlong *)in_buf);
    nexus_kernel((const U *)in_buf, (U *)out_buf);
    jlongArray res = (*env)->NewLongArray(env, NEXUS_N_OUT);
    if (!res) return NULL;
    (*env)->SetLongArrayRegion(env, res, 0, NEXUS_N_OUT, (const jlong *)(U *)out_buf);
    return res;
}
#endif
