/* VM Engine Vulkan probe (v1.2.1, GPU-PATH-PLAN.md Step 1).
 *
 * Answers one question on the phone itself: can this process reach the host
 * Vulkan driver? gfxstream's backend dlopen("libvulkan.so")s and resolves the
 * three global commands; on the DN2101 (Mali-G77) all three came back
 * "not found" inside the exec'd kumquat process, so GPU acceleration died
 * before an instance existed. This probe repeats exactly those steps and
 * logs the result, in two contexts built from this one file:
 *
 *   libvine_vkprobe.so  PIE executable, spawned by the helper exactly like
 *                       libvine_kumquat.so (same cwd, same environ), once
 *                       plain and once with LD_LIBRARY_PATH set.
 *   libvkprobe_jni.so   shared library loaded by the app process (JNI), the
 *                       context every Vulkan game runs in.
 *
 * Comparing the lines decides the fix: exec FAIL + app ok = linker namespace
 * (kumquat must move in-process); both ok = backend-internal; both FAIL =
 * driver unreachable from this app at all.
 *
 * Output: one summary line, then detail lines, all "[vmengine] vkprobe".
 *   [vmengine] vkprobe exec: dlopen=ok gipa_null=ok devices=1 Mali-G77
 */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* Minimal Vulkan ABI, declared here so the probe needs no Vulkan headers. */
typedef void* VkHandle;
typedef int32_t VkResult;
typedef VkHandle (*PFN_vkGetInstanceProcAddr)(VkHandle instance, const char* name);
typedef VkResult (*PFN_vkCreateInstance)(const void* create_info, const void* allocator,
                                         VkHandle* instance);
typedef VkResult (*PFN_vkEnumeratePhysicalDevices)(VkHandle instance, uint32_t* count,
                                                   VkHandle* devices);
typedef void (*PFN_vkGetPhysicalDeviceProperties)(VkHandle device, void* properties);
typedef void (*PFN_vkDestroyInstance)(VkHandle instance, const void* allocator);

struct VkApplicationInfo {
    uint32_t sType; /* VK_STRUCTURE_TYPE_APPLICATION_INFO = 0 */
    const void* pNext;
    const char* pApplicationName;
    uint32_t applicationVersion;
    const char* pEngineName;
    uint32_t engineVersion;
    uint32_t apiVersion;
};
struct VkInstanceCreateInfo {
    uint32_t sType; /* VK_STRUCTURE_TYPE_INSTANCE_CREATE_INFO = 1 */
    const void* pNext;
    uint32_t flags;
    const struct VkApplicationInfo* pApplicationInfo;
    uint32_t enabledLayerCount;
    const char* const* ppEnabledLayerNames;
    uint32_t enabledExtensionCount;
    const char* const* ppEnabledExtensionNames;
};
/* VkPhysicalDeviceProperties prefix: name sits at offset 20, 256 bytes. */
struct VkPhysicalDeviceProperties {
    uint32_t apiVersion;
    uint32_t driverVersion;
    uint32_t vendorID;
    uint32_t deviceID;
    uint32_t deviceType;
    char deviceName[256];
    uint8_t pipelineCacheUUID[16];
    uint8_t limits[504];
    uint8_t sparseProperties[20];
};

static void sanitize(char* s) {
    for (; *s; ++s)
        if (*s == '\n' || *s == '\r') *s = ' ';
}

/* Runs the probe for `label`, appending lines to `out` (NUL-terminated). */
static void vkprobe_run(const char* label, char* out, size_t out_size) {
    char dlopen_state[320] = "FAIL(no attempt)";
    char gipa_state[64] = "NULL";
    char devices_state[320] = "0";
    char detail[2048] = "";

    const char* ld = getenv("LD_LIBRARY_PATH");
    snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
             "[vmengine] vkprobe-detail %s: LD_LIBRARY_PATH=%s\n", label, ld ? ld : "(unset)");

    dlerror();
    void* h = dlopen("libvulkan.so", RTLD_NOW | RTLD_LOCAL);
    const char* err1 = h ? NULL : dlerror();
    snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
             "[vmengine] vkprobe-detail %s: dlopen(libvulkan.so)=%s%s%s\n", label,
             h ? "ok" : "FAIL", err1 ? " " : "", err1 ? err1 : "");
    if (!h) {
        dlerror();
        h = dlopen("/system/lib64/libvulkan.so", RTLD_NOW | RTLD_LOCAL);
        const char* err2 = h ? NULL : dlerror();
        snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
                 "[vmengine] vkprobe-detail %s: dlopen(/system/lib64/libvulkan.so)=%s%s%s\n",
                 label, h ? "ok" : "FAIL", err2 ? " " : "", err2 ? err2 : "");
        if (!h) snprintf(dlopen_state, sizeof(dlopen_state), "FAIL(%.280s)", err2 ? err2 : "?");
    }
    if (h) snprintf(dlopen_state, sizeof(dlopen_state), "ok");

    if (h) {
        PFN_vkGetInstanceProcAddr gipa =
            (PFN_vkGetInstanceProcAddr)dlsym(h, "vkGetInstanceProcAddr");
        void* sym_create = dlsym(h, "vkCreateInstance");
        void* sym_ext = dlsym(h, "vkEnumerateInstanceExtensionProperties");
        void* sym_layer = dlsym(h, "vkEnumerateInstanceLayerProperties");
        snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
                 "[vmengine] vkprobe-detail %s: dlsym gipa=%s vkCreateInstance=%s "
                 "vkEnumerateInstanceExtensionProperties=%s "
                 "vkEnumerateInstanceLayerProperties=%s\n",
                 label, gipa ? "ok" : "NULL", sym_create ? "ok" : "NULL",
                 sym_ext ? "ok" : "NULL", sym_layer ? "ok" : "NULL");
        /* The exact call gfxstream makes first: global commands via NULL instance. */
        VkHandle global_create = gipa ? gipa(NULL, "vkCreateInstance") : NULL;
        VkHandle global_ext =
            gipa ? gipa(NULL, "vkEnumerateInstanceExtensionProperties") : NULL;
        snprintf(gipa_state, sizeof(gipa_state), "%s", global_create ? "ok" : "NULL");
        snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
                 "[vmengine] vkprobe-detail %s: gipa(NULL,vkCreateInstance)=%s "
                 "gipa(NULL,vkEnumerateInstanceExtensionProperties)=%s\n",
                 label, global_create ? "ok" : "NULL", global_ext ? "ok" : "NULL");

        PFN_vkCreateInstance create =
            (PFN_vkCreateInstance)(global_create ? global_create : sym_create);
        if (create) {
            struct VkApplicationInfo app = {0};
            app.pApplicationName = "vmengine-vkprobe";
            app.apiVersion = (1u << 22); /* Vulkan 1.0 */
            struct VkInstanceCreateInfo ci = {0};
            ci.sType = 1;
            ci.pApplicationInfo = &app;
            VkHandle instance = NULL;
            VkResult r = create(&ci, NULL, &instance);
            snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
                     "[vmengine] vkprobe-detail %s: vkCreateInstance result=%d instance=%s\n",
                     label, (int)r, instance ? "ok" : "NULL");
            if (r == 0 && instance && gipa) {
                PFN_vkEnumeratePhysicalDevices enumerate =
                    (PFN_vkEnumeratePhysicalDevices)gipa(instance, "vkEnumeratePhysicalDevices");
                PFN_vkGetPhysicalDeviceProperties props =
                    (PFN_vkGetPhysicalDeviceProperties)gipa(instance,
                                                            "vkGetPhysicalDeviceProperties");
                uint32_t count = 0;
                if (enumerate) enumerate(instance, &count, NULL);
                if (count > 0 && enumerate && props) {
                    VkHandle* devs = calloc(count, sizeof(VkHandle));
                    if (devs && enumerate(instance, &count, devs) == 0 && count > 0) {
                        struct VkPhysicalDeviceProperties p;
                        memset(&p, 0, sizeof(p));
                        props(devs[0], &p);
                        p.deviceName[255] = '\0';
                        sanitize(p.deviceName);
                        snprintf(devices_state, sizeof(devices_state), "%u %s vendor=0x%x",
                                 count, p.deviceName, p.vendorID);
                    }
                    free(devs);
                } else {
                    snprintf(devices_state, sizeof(devices_state), "%u", count);
                }
                PFN_vkDestroyInstance destroy =
                    (PFN_vkDestroyInstance)gipa(instance, "vkDestroyInstance");
                if (destroy) destroy(instance, NULL);
            }
        }
    }

    /* Which Vulkan/Mali libraries actually got mapped into this process. */
    int maps_hits = 0;
    char maps_first[256] = "";
    FILE* maps = fopen("/proc/self/maps", "r");
    if (maps) {
        char line[1024];
        while (fgets(line, sizeof(line), maps)) {
            if (strstr(line, "vulkan") || strstr(line, "mali") || strstr(line, "Mali")) {
                ++maps_hits;
                if (!maps_first[0]) {
                    char* slash = strchr(line, '/');
                    if (slash) {
                        snprintf(maps_first, sizeof(maps_first), "%.240s", slash);
                        sanitize(maps_first);
                    }
                }
            }
        }
        fclose(maps);
    }
    snprintf(detail + strlen(detail), sizeof(detail) - strlen(detail),
             "[vmengine] vkprobe-detail %s: maps vulkan/mali lines=%d first=%s\n", label,
             maps_hits, maps_first[0] ? maps_first : "(none)");

    sanitize(dlopen_state);
    snprintf(out, out_size, "[vmengine] vkprobe %s: dlopen=%s gipa_null=%s devices=%s\n%s",
             label, dlopen_state, gipa_state, devices_state, detail);
}

#ifdef VKPROBE_JNI
#include <jni.h>
JNIEXPORT jstring JNICALL Java_app_nestbox_engine_modern_VkProbe_nativeProbe(JNIEnv* env,
                                                                             jobject thiz) {
    (void)thiz;
    char buf[4096];
    vkprobe_run("app", buf, sizeof(buf));
    return (*env)->NewStringUTF(env, buf);
}
#else
int main(int argc, char** argv) {
    char buf[4096];
    vkprobe_run(argc > 1 ? argv[1] : "exec", buf, sizeof(buf));
    fputs(buf, stdout);
    fflush(stdout);
    return 0;
}
#endif
