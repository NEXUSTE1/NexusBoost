/*
 * Nexus Android Optimizer — Native C11 / JNI Bridge
 * Connects Android (Kotlin) to:
 *   - Nexus NX2 compiled kernels (frame_analyzer, memory_pressure, thermal_governor)
 *   - Nexus NXI compiled kernels (cpu_telemetry_sum NEON, score_mixer Z3-proved)
 *   - Nexus OS Domain primitives (Lock-Free SPSC NexusRing + O(1) TZCNT PMM)
 */
#define _POSIX_C_SOURCE 200809L
#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdatomic.h>
#include <string.h>
#include <stdio.h>
#include <time.h>
#include <unistd.h>
#include <dlfcn.h>

#ifdef __ANDROID__
#include <jni.h>
#include <malloc.h>
#endif

/* Extern declarations of Nexus NX2 compiled C11 functions */
extern int64_t nx_analyze_frames(int64_t *frame_us, int64_t frame_us_len,
                                 int64_t budget_us,
                                 int64_t *out_stats, int64_t out_stats_len);

extern int64_t nx_classify_memory_pressure(int64_t total_kb, int64_t avail_kb,
                                           int64_t cached_kb, int64_t swap_total_kb,
                                           int64_t swap_free_kb, int64_t low_mem_thresh_kb,
                                           int64_t *out_metrics, int64_t out_metrics_len);

extern int64_t nx_evaluate_system_health(int64_t frame_score, int64_t mem_pressure,
                                         int64_t cpu_load_pct, int64_t temp_c_x10,
                                         int64_t prev_temp_c_x10, int64_t storage_free_pct,
                                         int64_t anim_scale_x100,
                                         int64_t *out_plan, int64_t out_plan_len);

extern int64_t nx_compute_game_overclock(int64_t oc_level, int64_t in_game,
                                         int64_t frame_score, int64_t mem_pressure,
                                         int64_t temp_c_x10, int64_t battery_pct,
                                         int64_t *out_ctrl, int64_t out_ctrl_len);

extern int64_t nx_step_continuous_daemon(int64_t oc_level, int64_t continuous_lock,
                                         int64_t detected_game, int64_t mem_pressure,
                                         int64_t avail_ram_mb, int64_t temp_c_x10,
                                         int64_t elapsed_since_sweep_ms,
                                         int64_t elapsed_since_clock_ms,
                                         int64_t *out_cmd, int64_t out_cmd_len);

extern int64_t nx_analyze_surfaceflinger_fps(int64_t *timestamps_ns, int64_t timestamps_ns_len,
                                             int64_t budget_us,
                                             int64_t *out_sf, int64_t out_sf_len);

/* Extern declarations of Nexus NXI compiled functions */
extern void nexus_cpu_sum_run(const uint64_t *in, uint64_t *out);
extern void nexus_score_mixer_run(const uint64_t *in, uint64_t *out);

/* Extern declarations of Nexus domain_os.py freestanding OS primitives */
typedef struct {
    _Alignas(64) _Atomic uint64_t head;
    _Alignas(64) _Atomic uint64_t tail;
    uint64_t mask;
    uint64_t *buf;
} NexusRing;

extern uint64_t nexus_pmm_alloc(uint64_t *bitmap, size_t n_words);
extern void nexus_pmm_free(uint64_t *bitmap, uint64_t page_idx);
extern void nexus_ring_init(NexusRing *r, uint64_t *buf, uint64_t cap_pow2);
extern int nexus_ring_push(NexusRing *r, uint64_t val);
extern int nexus_ring_pop(NexusRing *r, uint64_t *out);
extern uint64_t nexus_ring_bench_ops(NexusRing *r, uint64_t iters);

/* Static lock-free SPSC telemetry ring + shadow history window (zero heap alloc) */
#define FRAME_RING_CAP 256u
#define FRAME_HIST_CAP 120u

static uint64_t g_ring_storage[FRAME_RING_CAP];
static NexusRing g_frame_ring;
static _Atomic int g_ring_ready = 0;
static _Atomic int g_hist_reset_req = 0;

/* Ring-drained history maintained strictly by the consumer side */
static int64_t g_hist_frames[FRAME_HIST_CAP];
static uint32_t g_hist_write = 0;
static uint32_t g_hist_count = 0;
static _Atomic int g_hist_lock = 0;

static inline void hist_acquire(void) {
    while (atomic_exchange_explicit(&g_hist_lock, 1, memory_order_acquire) != 0) {
        /* brief spin */
    }
}

static inline void hist_release(void) {
    atomic_store_explicit(&g_hist_lock, 0, memory_order_release);
}

static inline uint64_t now_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_MONOTONIC, &ts);
    return (uint64_t)ts.tv_sec * 1000000000ULL + (uint64_t)ts.tv_nsec;
}

static void ensure_ring_initialized(void) {
    int expected = 0;
    if (atomic_compare_exchange_strong_explicit(
            &g_ring_ready, &expected, 1, memory_order_acq_rel, memory_order_acquire)) {
        memset(g_ring_storage, 0, sizeof(g_ring_storage));
        nexus_ring_init(&g_frame_ring, g_ring_storage, FRAME_RING_CAP);
        atomic_store_explicit(&g_ring_ready, 2, memory_order_release);
    } else {
        while (atomic_load_explicit(&g_ring_ready, memory_order_acquire) < 2) {
            /* wait for one-time init to finish */
        }
    }
}

void nexus_bridge_ring_reset(void) {
    ensure_ring_initialized();
    atomic_store_explicit(&g_hist_reset_req, 1, memory_order_release);
}

/* Strictly SPSC producer: ONLY calls nexus_ring_push (never touches consumer head) */
int nexus_bridge_ring_push_frame(int64_t frame_us) {
    if (frame_us <= 0 || frame_us > 5000000LL) return 0;
    ensure_ring_initialized();
    return nexus_ring_push(&g_frame_ring, (uint64_t)frame_us);
}

/* Strictly SPSC consumer: drains ring and handles deferred history reset safely */
static int drain_ring_into_history_locked(int64_t *snapshot_out, int max_out) {
    ensure_ring_initialized();
    if (atomic_exchange_explicit(&g_hist_reset_req, 0, memory_order_acq_rel) != 0) {
        uint64_t discard = 0;
        while (nexus_ring_pop(&g_frame_ring, &discard)) {
            /* drain stale samples */
        }
        memset(g_hist_frames, 0, sizeof(g_hist_frames));
        g_hist_write = 0;
        g_hist_count = 0;
    }
    uint64_t v = 0;
    while (nexus_ring_pop(&g_frame_ring, &v)) {
        g_hist_frames[g_hist_write] = (int64_t)v;
        g_hist_write = (g_hist_write + 1u) % FRAME_HIST_CAP;
        if (g_hist_count < FRAME_HIST_CAP) {
            g_hist_count++;
        }
    }
    int count = (int)g_hist_count;
    if (count > max_out) count = max_out;
    uint32_t start = (g_hist_count < FRAME_HIST_CAP)
        ? 0u
        : g_hist_write;
    if ((int)g_hist_count > count) {
        start = (start + (g_hist_count - (uint32_t)count)) % FRAME_HIST_CAP;
    }
    for (int i = 0; i < count; ++i) {
        snapshot_out[i] = g_hist_frames[(start + (uint32_t)i) % FRAME_HIST_CAP];
    }
    return count;
}

int64_t nexus_bridge_drain_and_analyze(int64_t budget_us, int64_t *out_stats, int out_len) {
    if (!out_stats || out_len < 8) return 100;
    int64_t snap[FRAME_HIST_CAP];
    hist_acquire();
    int n = drain_ring_into_history_locked(snap, (int)FRAME_HIST_CAP);
    hist_release();
    if (n <= 0) {
        int64_t safe_b = (budget_us <= 1000) ? 16667 : budget_us;
        out_stats[0] = 0;
        out_stats[1] = safe_b;
        out_stats[2] = safe_b;
        out_stats[3] = 0;
        out_stats[4] = 0;
        out_stats[5] = 100;
        out_stats[6] = 10000000LL / safe_b;
        out_stats[7] = 0;
        return 100;
    }
    return nx_analyze_frames(snap, (int64_t)n, budget_us, out_stats, (int64_t)out_len);
}

int nexus_bridge_snapshot_frames(int64_t *out_frames, int max_len) {
    if (!out_frames || max_len <= 0) return 0;
    int limit = max_len > (int)FRAME_HIST_CAP ? (int)FRAME_HIST_CAP : max_len;
    hist_acquire();
    int n = drain_ring_into_history_locked(out_frames, limit);
    hist_release();
    return n;
}

/*
 * Self-test & native benchmark suite executed directly on the Android SoC:
 * out_bench (len >= 8):
 *   [0] self_test_passed (1 = all bit-exact & Z3-verified vectors passed, 0 = fail)
 *   [1] ring_kops_per_sec (Lock-Free SPSC NexusRing throughput in K ops/sec)
 *   [2] pmm_kops_per_sec  (O(1) TZCNT Bitmap PMM alloc+free throughput in K ops/sec)
 *   [3] nx2_latency_ns    (Average latency of nx_analyze_frames over 120 frames in ns)
 *   [4] nxi_cpu_sum_val   (Live result of cpu_telemetry_sum.nxi on [10..80] -> 360)
 *   [5] nxi_mixer_score   (Live result of Z3-proved score_mixer.nxi weighted sum)
 *   [6] nxi_mixer_hash_ok (1 if Z3-proved bijective digest matches exact reference)
 *   [7] total_bench_us    (Total benchmark wall time in microseconds)
 */
int nexus_bridge_run_benchmark(int ring_iters, int pmm_iters, int64_t *out_bench, int out_len) {
    if (!out_bench || out_len < 8) return 0;
    if (ring_iters < 1000) ring_iters = 1000;
    if (ring_iters > 2000000) ring_iters = 2000000;
    if (pmm_iters < 1000) pmm_iters = 1000;
    if (pmm_iters > 500000) pmm_iters = 500000;

    uint64_t t_start = now_ns();

    /* 1. Verify NXI cpu_telemetry_sum ([10,20,30,40,50,60,70,80] -> 360) */
    const uint64_t cpu_in[8] = {10ULL, 20ULL, 30ULL, 40ULL, 50ULL, 60ULL, 70ULL, 80ULL};
    uint64_t cpu_out[1] = {0ULL};
    nexus_cpu_sum_run(cpu_in, cpu_out);
    int cpu_ok = (cpu_out[0] == 360ULL);

    /* 2. Verify Z3-proved NXI score_mixer ([95,82,90,88] -> 8935 & exact hash) */
    const uint64_t mix_in[4] = {95ULL, 82ULL, 90ULL, 88ULL};
    uint64_t mix_out[2] = {0ULL, 0ULL};
    nexus_score_mixer_run(mix_in, mix_out);
    const uint64_t expected_sum = 95ULL * 35ULL + 82ULL * 25ULL + 90ULL * 20ULL + 88ULL * 20ULL;
    const uint64_t mix_k = 11400714819323198485ULL;
    const uint64_t expected_hash = (expected_sum ^ mix_k) * mix_k;
    int mix_ok = (mix_out[0] == expected_sum) && (mix_out[1] == expected_hash);

    /* 3. Benchmark Lock-Free SPSC NexusRing */
    uint64_t bench_buf[256];
    NexusRing bench_ring;
    nexus_ring_init(&bench_ring, bench_buf, 256ULL);
    uint64_t t0 = now_ns();
    uint64_t ring_acc = nexus_ring_bench_ops(&bench_ring, (uint64_t)ring_iters);
    uint64_t t1 = now_ns();
    uint64_t ring_ns = (t1 > t0) ? (t1 - t0) : 1ULL;
    uint64_t expected_acc = ((uint64_t)ring_iters * ((uint64_t)ring_iters - 1ULL)) / 2ULL;
    int ring_ok = (ring_acc == expected_acc);
    int64_t ring_kops_sec = (int64_t)(((double)ring_iters * 1e6) / (double)ring_ns);

    /* 4. Benchmark O(1) TZCNT Bitmap Physical Page Allocator */
    uint64_t bitmap[16];
    memset(bitmap, 0, sizeof(bitmap));
    uint64_t p0 = now_ns();
    int pmm_ok = 1;
    for (int i = 0; i < pmm_iters; ++i) {
        uint64_t pg0 = nexus_pmm_alloc(bitmap, 16);
        uint64_t pg1 = nexus_pmm_alloc(bitmap, 16);
        if (pg0 == ~0ULL || pg1 == ~0ULL || pg0 == pg1) {
            pmm_ok = 0;
            break;
        }
        nexus_pmm_free(bitmap, pg0);
        nexus_pmm_free(bitmap, pg1);
    }
    uint64_t p1 = now_ns();
    for (size_t w = 0; w < 16; ++w) {
        if (bitmap[w] != 0ULL) pmm_ok = 0;
    }
    uint64_t pmm_ns = (p1 > p0) ? (p1 - p0) : 1ULL;
    int64_t pmm_kops_sec = (int64_t)(((double)(pmm_iters * 2) * 1e6) / (double)pmm_ns);

    /* 5. Benchmark NX2 frame_analyzer over 120 frames */
    int64_t sample_frames[120];
    int64_t stats[8];
    for (int i = 0; i < 120; ++i) {
        sample_frames[i] = (i % 19 == 0) ? 21500LL : 16600LL;
    }
    const int nx2_runs = 500;
    int64_t last_score = 0;
    uint64_t f0 = now_ns();
    for (int r = 0; r < nx2_runs; ++r) {
        last_score = nx_analyze_frames(sample_frames, 120, 16667, stats, 8);
    }
    uint64_t f1 = now_ns();
    uint64_t f_ns = (f1 > f0) ? (f1 - f0) : 1ULL;
    int64_t nx2_lat_ns = (int64_t)(f_ns / (uint64_t)nx2_runs);
    int nx2_ok = (last_score >= 0 && last_score <= 100 && stats[0] == 120);

    uint64_t t_end = now_ns();
    int all_ok = (cpu_ok && mix_ok && ring_ok && pmm_ok && nx2_ok) ? 1 : 0;

    out_bench[0] = (int64_t)all_ok;
    out_bench[1] = ring_kops_sec;
    out_bench[2] = pmm_kops_sec;
    out_bench[3] = nx2_lat_ns;
    out_bench[4] = (int64_t)cpu_out[0];
    out_bench[5] = (int64_t)mix_out[0];
    out_bench[6] = (int64_t)mix_ok;
    out_bench[7] = (int64_t)((t_end - t_start) / 1000ULL);
    return all_ok;
}

int nexus_bridge_trim_native_heap(void) {
#ifdef __ANDROID__
    typedef int (*mallopt_fn)(int, int);
    mallopt_fn fn = (mallopt_fn)dlsym(RTLD_DEFAULT, "mallopt");
    if (fn) {
        /* Android Bionic M_PURGE (-101): returns unused pages to OS */
        return fn(-101, 0) == 1 ? 1 : 0;
    }
    return 0;
#else
    return 1;
#endif
}

#ifdef __ANDROID__

static const char *current_abi(void) {
#if defined(__aarch64__)
    return "arm64-v8a";
#elif defined(__arm__)
    return "armeabi-v7a";
#elif defined(__x86_64__)
    return "x86_64";
#elif defined(__i386__)
    return "x86";
#else
    return "unknown";
#endif
}

JNIEXPORT jstring JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeGetEngineInfo(JNIEnv *env, jclass clazz) {
    (void)clazz;
    char buf[256];
    long page_sz = sysconf(_SC_PAGESIZE);
    snprintf(buf, sizeof(buf),
             "Nexus v2.4.0 Native Engine | ABI=%s | Page=%ldB | 6xNX2 + Shizuku-SF-FPS + NXI-NEON/Z3",
             current_abi(), page_sz);
    return (*env)->NewStringUTF(env, buf);
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeComputeGameOverclock(
    JNIEnv *env, jclass clazz,
    jlong ocLevel, jlong inGame, jlong frameScore,
    jlong memPressure, jlong tempCx10, jlong batteryPct,
    jlongArray outCtrl) {
    (void)clazz;
    if (!outCtrl || (*env)->GetArrayLength(env, outCtrl) < 7) return 0;
    int64_t out_buf[7] = {0};
    int64_t boost = nx_compute_game_overclock(
        (int64_t)ocLevel, (int64_t)inGame, (int64_t)frameScore,
        (int64_t)memPressure, (int64_t)tempCx10, (int64_t)batteryPct,
        out_buf, 7);
    (*env)->SetLongArrayRegion(env, outCtrl, 0, 7, (const jlong *)out_buf);
    return (jlong)boost;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeStepContinuousDaemon(
    JNIEnv *env, jclass clazz,
    jlong ocLevel, jlong continuousLock, jlong detectedGame,
    jlong memPressure, jlong availRamMb, jlong tempCx10,
    jlong elapsedSweepMs, jlong elapsedClockMs,
    jlongArray outCmd) {
    (void)clazz;
    if (!outCmd || (*env)->GetArrayLength(env, outCmd) < 7) return 0;
    int64_t out_buf[7] = {0};
    int64_t aggr = nx_step_continuous_daemon(
        (int64_t)ocLevel, (int64_t)continuousLock, (int64_t)detectedGame,
        (int64_t)memPressure, (int64_t)availRamMb, (int64_t)tempCx10,
        (int64_t)elapsedSweepMs, (int64_t)elapsedClockMs,
        out_buf, 7);
    (*env)->SetLongArrayRegion(env, outCmd, 0, 7, (const jlong *)out_buf);
    return (jlong)aggr;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeAnalyzeSurfaceFlingerFps(
    JNIEnv *env, jclass clazz,
    jlongArray timestampsNs, jlong budgetUs, jlongArray outSf) {
    (void)clazz;
    if (!outSf || (*env)->GetArrayLength(env, outSf) < 6) return 0;
    int64_t out_buf[6] = {0};
    if (!timestampsNs) {
        (*env)->SetLongArrayRegion(env, outSf, 0, 6, (const jlong *)out_buf);
        return 0;
    }
    jsize len = (*env)->GetArrayLength(env, timestampsNs);
    if (len < 2) {
        (*env)->SetLongArrayRegion(env, outSf, 0, 6, (const jlong *)out_buf);
        return 0;
    }
    if (len > 256) len = 256;
    int64_t in_buf[256];
    (*env)->GetLongArrayRegion(env, timestampsNs, 0, len, (jlong *)in_buf);
    int64_t fps_x10 = nx_analyze_surfaceflinger_fps(in_buf, (int64_t)len, (int64_t)budgetUs, out_buf, 6);
    (*env)->SetLongArrayRegion(env, outSf, 0, 6, (const jlong *)out_buf);
    return (jlong)fps_x10;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeAnalyzeFrames(
    JNIEnv *env, jclass clazz, jlongArray frameUs, jlong budgetUs, jlongArray outStats) {
    (void)clazz;
    if (!outStats || (*env)->GetArrayLength(env, outStats) < 8) return 100;
    int64_t out_buf[8] = {0};
    if (!frameUs) {
        int64_t score = nx_analyze_frames(out_buf, 0, (int64_t)budgetUs, out_buf, 8);
        (*env)->SetLongArrayRegion(env, outStats, 0, 8, (const jlong *)out_buf);
        return (jlong)score;
    }
    jsize len = (*env)->GetArrayLength(env, frameUs);
    if (len <= 0) {
        int64_t score = nx_analyze_frames(out_buf, 0, (int64_t)budgetUs, out_buf, 8);
        (*env)->SetLongArrayRegion(env, outStats, 0, 8, (const jlong *)out_buf);
        return (jlong)score;
    }
    if (len > 512) len = 512;
    int64_t in_buf[512];
    (*env)->GetLongArrayRegion(env, frameUs, 0, len, (jlong *)in_buf);
    int64_t score = nx_analyze_frames(in_buf, (int64_t)len, (int64_t)budgetUs, out_buf, 8);
    (*env)->SetLongArrayRegion(env, outStats, 0, 8, (const jlong *)out_buf);
    return (jlong)score;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeClassifyMemory(
    JNIEnv *env, jclass clazz,
    jlong totalKb, jlong availKb, jlong cachedKb,
    jlong swapTotalKb, jlong swapFreeKb, jlong lowMemThreshKb,
    jlongArray outMetrics) {
    (void)clazz;
    if (!outMetrics || (*env)->GetArrayLength(env, outMetrics) < 5) return 0;
    int64_t out_buf[5] = {0};
    int64_t p = nx_classify_memory_pressure(
        (int64_t)totalKb, (int64_t)availKb, (int64_t)cachedKb,
        (int64_t)swapTotalKb, (int64_t)swapFreeKb, (int64_t)lowMemThreshKb,
        out_buf, 5);
    (*env)->SetLongArrayRegion(env, outMetrics, 0, 5, (const jlong *)out_buf);
    return (jlong)p;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeEvaluateHealth(
    JNIEnv *env, jclass clazz,
    jlong frameScore, jlong memPressure, jlong cpuLoadPct,
    jlong tempCx10, jlong prevTempCx10, jlong storageFreePct, jlong animScaleX100,
    jlongArray outPlan) {
    (void)clazz;
    if (!outPlan || (*env)->GetArrayLength(env, outPlan) < 6) return 0;
    int64_t out_buf[6] = {0};
    int64_t score = nx_evaluate_system_health(
        (int64_t)frameScore, (int64_t)memPressure, (int64_t)cpuLoadPct,
        (int64_t)tempCx10, (int64_t)prevTempCx10, (int64_t)storageFreePct,
        (int64_t)animScaleX100, out_buf, 6);
    (*env)->SetLongArrayRegion(env, outPlan, 0, 6, (const jlong *)out_buf);
    return (jlong)score;
}

JNIEXPORT void JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRingReset(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    nexus_bridge_ring_reset();
}

JNIEXPORT jboolean JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRingPushFrame(JNIEnv *env, jclass clazz, jlong frameUs) {
    (void)env;
    (void)clazz;
    return nexus_bridge_ring_push_frame((int64_t)frameUs) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jlong JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRingDrainAnalyze(
    JNIEnv *env, jclass clazz, jlong budgetUs, jlongArray outStats) {
    (void)clazz;
    if (!outStats || (*env)->GetArrayLength(env, outStats) < 8) return 100;
    int64_t out_buf[8] = {0};
    int64_t score = nexus_bridge_drain_and_analyze((int64_t)budgetUs, out_buf, 8);
    (*env)->SetLongArrayRegion(env, outStats, 0, 8, (const jlong *)out_buf);
    return (jlong)score;
}

JNIEXPORT jint JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRingSnapshot(
    JNIEnv *env, jclass clazz, jlongArray outFrames) {
    (void)clazz;
    if (!outFrames) return 0;
    jsize cap = (*env)->GetArrayLength(env, outFrames);
    if (cap <= 0) return 0;
    if (cap > (jsize)FRAME_HIST_CAP) cap = (jsize)FRAME_HIST_CAP;
    int64_t snap[FRAME_HIST_CAP];
    int n = nexus_bridge_snapshot_frames(snap, (int)cap);
    if (n > 0) {
        (*env)->SetLongArrayRegion(env, outFrames, 0, (jsize)n, (const jlong *)snap);
    }
    return (jint)n;
}

JNIEXPORT jboolean JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRunBenchmark(
    JNIEnv *env, jclass clazz, jint ringIters, jint pmmIters, jlongArray outBench) {
    (void)clazz;
    if (!outBench || (*env)->GetArrayLength(env, outBench) < 8) return JNI_FALSE;
    int64_t buf[8] = {0};
    int ok = nexus_bridge_run_benchmark((int)ringIters, (int)pmmIters, buf, 8);
    (*env)->SetLongArrayRegion(env, outBench, 0, 8, (const jlong *)buf);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeTrimHeap(JNIEnv *env, jclass clazz) {
    (void)env;
    (void)clazz;
    return nexus_bridge_trim_native_heap() ? JNI_TRUE : JNI_FALSE;
}

#endif /* __ANDROID__ */
