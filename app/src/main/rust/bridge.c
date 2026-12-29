#include <jni.h>
#include <stdint.h>
#include <stddef.h>

// Never hold a JVM array pin across I/O or calls into Kotlin. Rust owns its
// parser on the stack. No handles or native pointers escape to the app.
typedef struct {
    JNIEnv *env;
    jobject input;
    jmethodID read;
    jbyteArray block;
    jdoubleArray bounds;
    jintArray layers;
    jshortArray output;
} Source;

extern int32_t parse_path(void *source, int32_t limit);

int32_t read_block(void *source, uint8_t *dst) {
    Source *s = source;
    JNIEnv *env = s->env;
    jint n = (*env)->CallIntMethod(env, s->input, s->read, s->block);
    if ((*env)->ExceptionCheck(env) || n > 65536) return -1;
    if (n < 0) return 0;
    if (!n) return -1;
    (*env)->GetByteArrayRegion(env, s->block, 0, n, (jbyte *)dst);
    return (*env)->ExceptionCheck(env) ? -1 : n;
}

int32_t emit(void *source, const uint16_t *segments, int32_t n, const double *bounds,
             const int32_t *layers, int32_t count) {
    Source *s = source;
    JNIEnv *env = s->env;
    if (n < 1 || n > 1500000 || count < 0 || count > 10000) return -1;
    s->output = (*env)->NewShortArray(env, n * 11);
    if (!s->output) return -1;
    (*env)->SetShortArrayRegion(env, s->output, 0, n * 11, (const jshort *)segments);
    (*env)->SetDoubleArrayRegion(env, s->bounds, 0, 7, bounds);
    (*env)->SetIntArrayRegion(env, s->layers, 0, 1, &count);
    if (count) (*env)->SetIntArrayRegion(env, s->layers, 1, count, layers);
    return 0;
}

JNIEXPORT jshortArray JNICALL Java_com_daxiaamu_bambumonitor_NativePath_decode(
        JNIEnv *env, jobject self, jint limit, jdoubleArray bounds, jintArray layers) {
    if (!bounds || !layers || (*env)->GetArrayLength(env, bounds) != 7 ||
        (*env)->GetArrayLength(env, layers) != 10001) return NULL;
    jclass cls = (*env)->GetObjectClass(env, self);
    if (!cls) return NULL;
    jmethodID read = (*env)->GetMethodID(env, cls, "readBlock", "([B)I");
    if (!read) return NULL;
    jbyteArray block = (*env)->NewByteArray(env, 65536);
    if (!block) return NULL;
    Source s = {env, self, read, block, bounds, layers, NULL};
    return parse_path(&s, limit) == 0 ? s.output : NULL;
}

extern int32_t pack_batch(const uint16_t *data, size_t total, const int32_t *order,
        const uint16_t *low, const int32_t *colors, size_t palette_size, size_t count,
        void *out, int32_t cx, int32_t cy, float cz, float scale);

JNIEXPORT jboolean JNICALL Java_com_daxiaamu_bambumonitor_NativeMesh_pack(
        JNIEnv *env, jobject self, jshortArray data, jintArray order, jshortArray low,
        jintArray colors, jint start, jint count, jobject buffer,
        jint cx, jint cy, jfloat cz, jfloat scale) {
    if (count < 1 || count > 8192 || start < 0 ||
        (*env)->GetArrayLength(env, order) - count < start ||
        (*env)->GetDirectBufferCapacity(env, buffer) < count * 128) return JNI_FALSE;
    const jint total = (*env)->GetArrayLength(env, data) / 11;
    const jint ncolors = (*env)->GetArrayLength(env, colors);
    if (total < 1 || (*env)->GetArrayLength(env, low) < total || ncolors < 1) return JNI_FALSE;
    void *out = (*env)->GetDirectBufferAddress(env, buffer);
    if (!out) return JNI_FALSE;
    // Only the current batch is needed. Avoid copying the entire sorted index
    // array and limit GC-critical sections to a single, bounded buffer fill.
    jint indices[8192], palette[64];
    const int n = ncolors < 64 ? ncolors : 64;
    (*env)->GetIntArrayRegion(env, colors, 0, n, palette);
    (*env)->GetIntArrayRegion(env, order, start, count, indices);
    if ((*env)->ExceptionCheck(env)) return JNI_FALSE;
    jshort *segments = (*env)->GetPrimitiveArrayCritical(env, data, NULL);
    if (!segments) return JNI_FALSE;
    jshort *z = (*env)->GetPrimitiveArrayCritical(env, low, NULL);
    int ok = 0;
    if (z) {
        ok = pack_batch((const uint16_t *)segments, total, indices, (const uint16_t *)z,
                        palette, n, count, out, cx, cy, cz, scale);
        (*env)->ReleasePrimitiveArrayCritical(env, low, z, JNI_ABORT);
    }
    (*env)->ReleasePrimitiveArrayCritical(env, data, segments, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

extern int64_t motion_indices(const uint8_t *vertices, uint16_t *out, size_t n, size_t split, float tolerance);

JNIEXPORT jlong JNICALL Java_com_daxiaamu_bambumonitor_NativeMesh_motion(
        JNIEnv *env, jobject self, jobject vertices, jobject indices, jint n, jint split, jfloat tolerance) {
    if (n < 1 || n > 8192 || split < 0 || split > n ||
        (*env)->GetDirectBufferCapacity(env, vertices) < n * 128 ||
        (*env)->GetDirectBufferCapacity(env, indices) < n * 72) return 0;
    const void *v = (*env)->GetDirectBufferAddress(env, vertices);
    void *out = (*env)->GetDirectBufferAddress(env, indices);
    if (!v || !out || v == out) return 0;
    return motion_indices(v, out, n, split, tolerance);
}
