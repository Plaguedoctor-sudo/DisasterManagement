#include <jni.h>
#include <sys/mman.h>
#include <string.h>
#include <stdlib.h>
#include <pthread.h>

/*
 * Native locked-memory regions are tracked so that read/write/free cannot be
 * pointed at arbitrary addresses or sizes by Java/Kotlin callers. The previous
 * implementation trusted caller-supplied addr/len for memcpy, SetByteArrayRegion
 * and munmap, which allowed out-of-bounds writes and disclosure of native memory.
 */
#define MAX_LOCKED_REGIONS 64

typedef struct {
    void *ptr;
    size_t size;
} locked_region;

static locked_region g_regions[MAX_LOCKED_REGIONS];
static pthread_mutex_t g_regions_lock = PTHREAD_MUTEX_INITIALIZER;

static size_t region_size_for(const void *ptr) {
    size_t size = 0;
    pthread_mutex_lock(&g_regions_lock);
    for (int i = 0; i < MAX_LOCKED_REGIONS; i++) {
        if (g_regions[i].ptr == ptr) {
            size = g_regions[i].size;
            break;
        }
    }
    pthread_mutex_unlock(&g_regions_lock);
    return size;
}

static int region_add(void *ptr, size_t size) {
    int added = 0;
    pthread_mutex_lock(&g_regions_lock);
    for (int i = 0; i < MAX_LOCKED_REGIONS; i++) {
        if (g_regions[i].ptr == NULL) {
            g_regions[i].ptr = ptr;
            g_regions[i].size = size;
            added = 1;
            break;
        }
    }
    pthread_mutex_unlock(&g_regions_lock);
    return added;
}

static void region_remove(const void *ptr) {
    pthread_mutex_lock(&g_regions_lock);
    for (int i = 0; i < MAX_LOCKED_REGIONS; i++) {
        if (g_regions[i].ptr == ptr) {
            g_regions[i].ptr = NULL;
            g_regions[i].size = 0;
            break;
        }
    }
    pthread_mutex_unlock(&g_regions_lock);
}

JNIEXPORT jlong JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_allocateLockedMemory(JNIEnv *env, jobject thiz, jint size) {
    (void)env; (void)thiz;
    if (size <= 0) return 0;
    size_t bytes = (size_t)size;
    void *ptr = mmap(NULL, bytes, PROT_READ | PROT_WRITE, MAP_PRIVATE | MAP_ANONYMOUS, -1, 0);
    if (ptr == MAP_FAILED) return 0;

    if (mlock(ptr, bytes) != 0) {
        munmap(ptr, bytes);
        return 0; // Do not claim the region is pinned when it is not.
    }
#ifdef MADV_DONTDUMP
    madvise(ptr, bytes, MADV_DONTDUMP);
#endif
    if (!region_add(ptr, bytes)) {
        munlock(ptr, bytes);
        munmap(ptr, bytes);
        return 0;
    }
    return (jlong)ptr;
}

static void dod5220_wipe(volatile unsigned char *vptr, size_t size) {
    if (!vptr || size == 0) return;
    for (size_t i = 0; i < size; i++) {
        vptr[i] = (unsigned char)(rand() & 0xFF);
    }
    __asm__ __volatile__("" : : "r"(vptr) : "memory");
    for (size_t i = 0; i < size; i++) {
        vptr[i] = (unsigned char)(~vptr[i]);
    }
    __asm__ __volatile__("" : : "r"(vptr) : "memory");
    for (size_t i = 0; i < size; i++) {
        vptr[i] = 0x00;
    }
    __asm__ __volatile__("" : : "r"(vptr) : "memory");
}

JNIEXPORT void JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_wipeAndFree(JNIEnv *env, jobject thiz, jlong addr, jint size) {
    (void)env; (void)thiz; (void)size;
    if (addr == 0) return;
    void *ptr = (void *)addr;
    size_t bytes = region_size_for(ptr);
    if (bytes == 0) return; // unknown pointer: never unmap arbitrary memory
    dod5220_wipe((volatile unsigned char *)ptr, bytes);
    munlock(ptr, bytes);
    munmap(ptr, bytes);
    region_remove(ptr);
}

JNIEXPORT void JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_nativeSecureWipeByteArray(JNIEnv *env, jobject thiz, jbyteArray array) {
    (void)thiz;
    if (!array) return;
    jsize len = (*env)->GetArrayLength(env, array);
    if (len <= 0) return;
    jbyte *bytes = (*env)->GetByteArrayElements(env, array, NULL);
    if (!bytes) return;
    dod5220_wipe((volatile unsigned char *)bytes, (size_t)len);
    (*env)->ReleaseByteArrayElements(env, array, bytes, 0);
}

JNIEXPORT void JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_writeLockedBytes(JNIEnv *env, jobject thiz, jlong addr, jbyteArray data, jint len) {
    (void)thiz;
    if (addr == 0 || len <= 0 || data == NULL) return;
    size_t regionBytes = region_size_for((void *)addr);
    if (regionBytes == 0) return;
    jsize arrayLen = (*env)->GetArrayLength(env, data);
    size_t count = (size_t)len;
    if (count > (size_t)arrayLen) count = (size_t)arrayLen;
    if (count > regionBytes) count = regionBytes;
    jbyte *bytes = (*env)->GetByteArrayElements(env, data, NULL);
    if (!bytes) return;
    memcpy((void *)addr, bytes, count);
    (*env)->ReleaseByteArrayElements(env, data, bytes, JNI_ABORT);
}

JNIEXPORT jbyteArray JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_readLockedBytes(JNIEnv *env, jobject thiz, jlong addr, jint len) {
    (void)thiz;
    if (addr == 0 || len <= 0) return NULL;
    size_t regionBytes = region_size_for((void *)addr);
    if (regionBytes == 0) return NULL;
    size_t count = (size_t)len;
    if (count > regionBytes) count = regionBytes;
    jbyteArray array = (*env)->NewByteArray(env, (jsize)count);
    if (!array) return NULL;
    (*env)->SetByteArrayRegion(env, array, 0, (jsize)count, (const jbyte *)addr);
    return array;
}

JNIEXPORT jlong JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_nativeAllocateLockedMemory(JNIEnv *env, jobject thiz, jint size) {
    return Java_network_disaster_management_crypto_NativeMemoryLock_allocateLockedMemory(env, thiz, size);
}

JNIEXPORT void JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_nativeWipeAndFree(JNIEnv *env, jobject thiz, jlong addr, jint size) {
    Java_network_disaster_management_crypto_NativeMemoryLock_wipeAndFree(env, thiz, addr, size);
}

JNIEXPORT void JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_nativeWriteLockedBytes(JNIEnv *env, jobject thiz, jlong addr, jbyteArray data, jint len) {
    Java_network_disaster_management_crypto_NativeMemoryLock_writeLockedBytes(env, thiz, addr, data, len);
}

JNIEXPORT jbyteArray JNICALL
Java_network_disaster_management_crypto_NativeMemoryLock_nativeReadLockedBytes(JNIEnv *env, jobject thiz, jlong addr, jint len) {
    return Java_network_disaster_management_crypto_NativeMemoryLock_readLockedBytes(env, thiz, addr, len);
}
