#!/usr/bin/env python3
"""Build libnexus_opt.so for all 4 Android ABIs using NDK r27d Clang AND run host sanitizer tests."""
import os
import pathlib
import subprocess
import sys

NDK = pathlib.Path('/opt/android-sdk/ndk/27.3.13750724')
TOOLCHAIN = NDK / 'toolchains/llvm/prebuilt/linux-x86_64/bin'
ROOT = pathlib.Path('/home/antigravity/NexusAndroidOptimizer')
CPP_DIR = ROOT / 'app/src/main/cpp'
JNI_LIBS = ROOT / 'app/src/main/jniLibs'

SOURCES = [
    CPP_DIR / 'generated/nx_frame_analyzer.c',
    CPP_DIR / 'generated/nx_memory_pressure.c',
    CPP_DIR / 'generated/nx_thermal_governor.c',
    CPP_DIR / 'generated/nx_game_overclock_governor.c',
    CPP_DIR / 'generated/nx_continuous_oc_daemon.c',
    CPP_DIR / 'generated/nx_surfaceflinger_fps.c',
    CPP_DIR / 'generated/nx_os_primitives.c',
    CPP_DIR / 'nx_nxi_wrappers.c',
    CPP_DIR / 'nexus_android_bridge.c',
]

ABIS = {
    'arm64-v8a': ('aarch64-linux-android24-clang', []),
    'armeabi-v7a': ('armv7a-linux-androideabi24-clang', ['-latomic']),
    'x86_64': ('x86_64-linux-android24-clang', []),
    'x86': ('i686-linux-android24-clang', ['-latomic']),
}


def run_host_tests():
    test_c = ROOT / 'tests_native/test_nexus_bridge.c'
    test_c.parent.mkdir(parents=True, exist_ok=True)
    test_c.write_text(r'''
#include <assert.h>
#include <stdint.h>
#include <stdio.h>
#include <pthread.h>

extern void nexus_bridge_ring_reset(void);
extern int nexus_bridge_ring_push_frame(int64_t frame_us);
extern int64_t nexus_bridge_drain_and_analyze(int64_t budget_us, int64_t *out_stats, int out_len);
extern int nexus_bridge_snapshot_frames(int64_t *out_frames, int max_len);
extern int nexus_bridge_run_benchmark(int ring_iters, int pmm_iters, int64_t *out_bench, int out_len);
extern int64_t nx_classify_memory_pressure(int64_t, int64_t, int64_t, int64_t, int64_t, int64_t, int64_t*, int64_t);
extern int64_t nx_evaluate_system_health(int64_t, int64_t, int64_t, int64_t, int64_t, int64_t, int64_t, int64_t*, int64_t);

static void *producer_thread(void *arg) {
    (void)arg;
    for (int i = 0; i < 5000; ++i) {
        nexus_bridge_ring_push_frame((i % 25 == 0) ? 24000 : 16600);
    }
    return NULL;
}

int main(void) {
    nexus_bridge_ring_reset();
    int64_t stats[8] = {0};
    assert(nexus_bridge_drain_and_analyze(16667, stats, 8) == 100);
    assert(stats[0] == 0);

    for (int i = 0; i < 60; ++i) {
        assert(nexus_bridge_ring_push_frame(16600) == 1);
    }
    int64_t score = nexus_bridge_drain_and_analyze(16667, stats, 8);
    assert(score == 100);
    assert(stats[0] == 60);
    assert(stats[3] == 0);

    int64_t snap[120] = {0};
    int n = nexus_bridge_snapshot_frames(snap, 120);
    assert(n == 60);

    /* Concurrent SPSC stress test */
    pthread_t th;
    pthread_create(&th, NULL, producer_thread, NULL);
    for (int i = 0; i < 200; ++i) {
        int64_t s = nexus_bridge_drain_and_analyze(16667, stats, 8);
        assert(s >= 0 && s <= 100);
    }
    pthread_join(th, NULL);

    /* Self-test & benchmark */
    int64_t bench[8] = {0};
    int ok = nexus_bridge_run_benchmark(20000, 10000, bench, 8);
    assert(ok == 1);
    assert(bench[0] == 1);
    assert(bench[1] > 0);
    assert(bench[2] > 0);
    assert(bench[4] == 360);
    assert(bench[5] == 8935);
    assert(bench[6] == 1);

    /* Memory & Health checks */
    int64_t mem[5] = {0};
    int64_t p = nx_classify_memory_pressure(8000000, 1200000, 600000, 2000000, 400000, 300000, mem, 5);
    assert(p >= 60 && mem[4] >= 2);

    int64_t plan[6] = {0};
    int64_t health = nx_evaluate_system_health(92, p, 35, 345, 340, 45, 100, plan, 6);
    assert(health >= 0 && health <= 100);
    assert((plan[5] & 4) != 0); /* suggests 0.5x animation scale */

    printf("HOST NATIVE SANITIZER TESTS PASSED: ring=%lld kops/s pmm=%lld kops/s nx2=%lld ns/call\n",
           (long long)bench[1], (long long)bench[2], (long long)bench[3]);
    return 0;
}
''')
    test_bin = ROOT / 'tests_native/test_nexus_bridge'
    cmd = [
        'cc', '-std=c11', '-O2', '-g', '-fsanitize=address,undefined',
        '-Wall', '-Wextra', '-Werror',
        *[str(s) for s in SOURCES], str(test_c),
        '-o', str(test_bin), '-lm', '-lpthread', '-ldl',
    ]
    subprocess.run(cmd, check=True)
    subprocess.run([str(test_bin)], check=True)


def build_android_abis():
    readelf = TOOLCHAIN / 'llvm-readelf'
    for abi, (compiler, extra_libs) in ABIS.items():
        cc = TOOLCHAIN / compiler
        if not cc.exists():
            raise FileNotFoundError(f'NDK compiler missing: {cc}')
        out_dir = JNI_LIBS / abi
        out_dir.mkdir(parents=True, exist_ok=True)
        out_so = out_dir / 'libnexus_opt.so'
        cmd = [
            str(cc),
            '-std=c11', '-O3', '-fno-fast-math', '-ffp-contract=off',
            '-shared', '-fPIC', '-Wall', '-Wextra', '-Werror', '-Wno-parentheses-equality',
            '-Wl,-z,max-page-size=16384',
            '-Wl,--soname,libnexus_opt.so',
            *[str(s) for s in SOURCES],
            '-o', str(out_so),
            '-lm', '-ldl', '-llog', *extra_libs,
        ]
        subprocess.run(cmd, check=True)
        # Strip debug symbols cleanly while keeping JNI dynamic exports
        subprocess.run([str(TOOLCHAIN / 'llvm-strip'), '--strip-unneeded', str(out_so)], check=True)
        # Verify JNI symbols exported & 16KB LOAD alignment
        dynsym = subprocess.check_output([str(readelf), '--dyn-syms', str(out_so)], text=True)
        for sym in (
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeGetEngineInfo',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeAnalyzeFrames',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeClassifyMemory',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeEvaluateHealth',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeComputeGameOverclock',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeStepContinuousDaemon',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeAnalyzeSurfaceFlingerFps',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nxiCpuSumRaw',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nxiScoreMixerRaw',
            'Java_com_nexus_androidoptimizer_nexus_NexusNative_nativeRunBenchmark',
        ):
            if sym not in dynsym:
                raise RuntimeError(f'Missing exported JNI symbol {sym} in {out_so}')
        phdrs = subprocess.check_output([str(readelf), '-l', str(out_so)], text=True)
        size_kb = out_so.stat().st_size / 1024.0
        has_16k = '0x4000' in phdrs
        print(f'[OK] Built {abi}/libnexus_opt.so ({size_kb:.1f} KiB, 16KB-aligned={has_16k})')


if __name__ == '__main__':
    run_host_tests()
    build_android_abis()
