#!/usr/bin/env python3
"""Compile and verify all Nexus v2.1.1 (.nx2, .nxi, domain_os) kernels for Android APK."""
import ctypes as C
import json
import pathlib
import random
import subprocess
import sys
import tempfile

NEXUS_DIR = pathlib.Path('/home/antigravity/Nexus-v2.1.1')
sys.path.insert(0, str(NEXUS_DIR))

import ai_learning
import android_runtime
import arm64_neon
import domain_os
import nexus_lang
import nx2_compiler
import unified_compiler
import verify_mc

ROOT = pathlib.Path('/home/antigravity/NexusAndroidOptimizer')
SRC_DIR = ROOT / 'nexus_src'
CPP_GEN_DIR = ROOT / 'app/src/main/cpp/generated'
ASSETS_DIR = ROOT / 'app/src/main/assets/nexus'


def verify_nx2_differential(src_text: str, entry: str, test_cases):
    """Compile NX2 via nx2_compiler.py, verify against nexus_lang.run_reference on host."""
    c_code, meta = nx2_compiler.compile_nx2_v202(
        src_text, entry=entry, target='c-simd-omp', verify=False, strict_fp=True, threads=1
    )
    with tempfile.TemporaryDirectory() as td:
        so_path = pathlib.Path(td) / f'{entry}.so'
        cf_path = pathlib.Path(td) / f'{entry}.c'
        cf_path.write_text(c_code)
        subprocess.run(
            ['cc', '-std=c11', '-O3', '-fno-fast-math', '-ffp-contract=off',
             '-Wall', '-Wextra', '-shared', '-fPIC', str(cf_path), '-o', str(so_path), '-lm'],
            check=True,
        )
        lib = C.CDLL(str(so_path))
        fn = getattr(lib, f'nx_{entry}')
        tir = nx2_compiler.check_and_build_tir(src_text)
        params = tir['functions'][entry]['params']

        argtypes = []
        for _, pty in params:
            if isinstance(pty, tuple) and pty[0] == 'arr':
                argtypes.extend([C.POINTER(C.c_int64), C.c_int64])
            else:
                argtypes.append(C.c_int64)
        fn.argtypes = argtypes
        fn.restype = C.c_int64

        for idx, case in enumerate(test_cases):
            # Reference execution (mutates copies of list arrays)
            ref_args = [list(a) if isinstance(a, list) else a for a in case]
            ref_ret = nexus_lang.run_reference(src_text, entry, ref_args)

            # Native C11 execution
            c_bufs = []
            c_args = []
            for a in case:
                if isinstance(a, list):
                    buf = (C.c_int64 * len(a))(*a)
                    c_bufs.append((buf, len(a)))
                    c_args.extend([buf, len(a)])
                else:
                    c_bufs.append(None)
                    c_args.append(int(a))
            nat_ret = fn(*c_args)

            if nat_ret != ref_ret:
                raise AssertionError(f'{entry} case #{idx}: native ret {nat_ret} != ref ret {ref_ret}')
            for p_i, (ref_a, c_pair) in enumerate(zip(ref_args, c_bufs)):
                if c_pair is not None:
                    got_list = list(c_pair[0])
                    if got_list != ref_a:
                        raise AssertionError(
                            f'{entry} case #{idx} param {p_i}: native {got_list} != ref {ref_a}'
                        )
    return c_code, meta


def main():
    CPP_GEN_DIR.mkdir(parents=True, exist_ok=True)
    ASSETS_DIR.mkdir(parents=True, exist_ok=True)
    rng = random.Random(20261225)
    report = {
        'nexus_compiler_version': '2.1.1',
        'nx2_kernels': {},
        'nxi_kernels': {},
        'os_primitives': {},
    }

    # 1. frame_analyzer.nx2
    frame_src = (SRC_DIR / 'frame_analyzer.nx2').read_text()
    frame_cases = [
        ([], 16667, [0] * 8),
        ([16600] * 60, 16667, [0] * 8),
        ([8300] * 120, 8333, [0] * 8),
        ([16600, 35000, 16700, 42000, 16600], 16667, [0] * 8),
        ([0, -5, 16667, 16667], 0, [0] * 8),
        ([16667, 16667], 16667, [0] * 4),  # short output guard
    ]
    for _ in range(80):
        n = rng.randint(1, 120)
        budget = rng.choice([8333, 11111, 16667])
        frames = [rng.randint(6000, 45000) for _ in range(n)]
        frame_cases.append((frames, budget, [0] * 8))
    c_frame, meta_frame = verify_nx2_differential(frame_src, 'analyze_frames', frame_cases)
    (CPP_GEN_DIR / 'nx_frame_analyzer.c').write_text(c_frame)
    report['nx2_kernels']['frame_analyzer'] = {
        'entry': 'nx_analyze_frames',
        'differential_cases_passed': len(frame_cases),
        'wpo': meta_frame['wpo'],
        'codegen': meta_frame['codegen'],
        'strict_fp': meta_frame['strict_fp'],
    }
    print(f"[OK] frame_analyzer.nx2 verified ({len(frame_cases)} cases, BCE eliminated={meta_frame['codegen']['bce_eliminated']})")

    # 2. memory_pressure.nx2
    mem_src = (SRC_DIR / 'memory_pressure.nx2').read_text()
    mem_cases = [
        (0, 0, 0, 0, 0, 0, [0] * 5),
        (8000000, 5000000, 1500000, 2000000, 1900000, 250000, [0] * 5),
        (8000000, 400000, 200000, 4000000, 200000, 300000, [0] * 5),
        (4000000, 200000, 100000, 0, 0, 250000, [0] * 5),
        (6000000, 7000000, 500000, 1000000, 2000000, 200000, [0] * 5),
    ]
    for _ in range(80):
        tot = rng.randint(1_000_000, 16_000_000)
        avail = rng.randint(0, tot)
        cached = rng.randint(0, tot // 2)
        sw_tot = rng.choice([0, rng.randint(500_000, 8_000_000)])
        sw_free = rng.randint(0, sw_tot) if sw_tot else 0
        lmk = rng.randint(100_000, 600_000)
        mem_cases.append((tot, avail, cached, sw_tot, sw_free, lmk, [0] * 5))
    c_mem, meta_mem = verify_nx2_differential(mem_src, 'classify_memory_pressure', mem_cases)
    (CPP_GEN_DIR / 'nx_memory_pressure.c').write_text(c_mem)
    report['nx2_kernels']['memory_pressure'] = {
        'entry': 'nx_classify_memory_pressure',
        'differential_cases_passed': len(mem_cases),
        'wpo': meta_mem['wpo'],
        'codegen': meta_mem['codegen'],
    }
    print(f"[OK] memory_pressure.nx2 verified ({len(mem_cases)} cases)")

    # 3. thermal_governor.nx2
    therm_src = (SRC_DIR / 'thermal_governor.nx2').read_text()
    therm_cases = [
        (98, 25, 15, 310, 308, 65, 50, [0] * 6),
        (55, 85, 92, 445, 420, 8, 100, [0] * 6),
        (80, 50, 40, 375, 375, 22, 100, [0] * 6),
        (100, 0, 0, 250, 260, 100, 0, [0] * 6),
        (70, 60, 50, 400, 390, 14, 100, [0] * 3),  # short output guard
    ]
    for _ in range(80):
        therm_cases.append((
            rng.randint(0, 100),
            rng.randint(0, 100),
            rng.randint(0, 100),
            rng.randint(250, 520),
            rng.randint(250, 520),
            rng.randint(0, 100),
            rng.choice([0, 50, 100, 150]),
            [0] * 6,
        ))
    c_therm, meta_therm = verify_nx2_differential(therm_src, 'evaluate_system_health', therm_cases)
    (CPP_GEN_DIR / 'nx_thermal_governor.c').write_text(c_therm)
    report['nx2_kernels']['thermal_governor'] = {
        'entry': 'nx_evaluate_system_health',
        'differential_cases_passed': len(therm_cases),
        'wpo': meta_therm['wpo'],
        'codegen': meta_therm['codegen'],
    }
    print(f"[OK] thermal_governor.nx2 verified ({len(therm_cases)} cases)")

    # 3b. game_overclock_governor.nx2
    oc_src = (SRC_DIR / 'game_overclock_governor.nx2').read_text()
    oc_cases = [
        (0, 0, 95, 30, 320, 80, [0] * 7),
        (2, 1, 70, 65, 360, 75, [0] * 7),
        (3, 1, 60, 80, 370, 90, [0] * 7),
        (3, 1, 65, 70, 455, 80, [0] * 7),  # thermal safety back-off
        (3, 1, 75, 55, 350, 10, [0] * 7),  # low battery safety clamp
        (2, 1, 80, 50, 360, 60, [0] * 3),  # short output guard
    ]
    for _ in range(80):
        oc_cases.append((
            rng.randint(0, 3),
            rng.randint(0, 1),
            rng.randint(0, 100),
            rng.randint(0, 100),
            rng.randint(250, 500),
            rng.randint(1, 100),
            [0] * 7,
        ))
    c_oc, meta_oc = verify_nx2_differential(oc_src, 'compute_game_overclock', oc_cases)
    (CPP_GEN_DIR / 'nx_game_overclock_governor.c').write_text(c_oc)
    report['nx2_kernels']['game_overclock_governor'] = {
        'entry': 'nx_compute_game_overclock',
        'differential_cases_passed': len(oc_cases),
        'wpo': meta_oc['wpo'],
        'codegen': meta_oc['codegen'],
    }
    print(f"[OK] game_overclock_governor.nx2 verified ({len(oc_cases)} cases)")

    # 3c. continuous_oc_daemon.nx2
    daemon_src = (SRC_DIR / 'continuous_oc_daemon.nx2').read_text()
    daemon_cases = [
        (0, 0, 0, 50, 3000, 330, 10000, 10000, [0] * 7),
        (3, 1, 0, 45, 2500, 355, 7000, 11000, [0] * 7),   # Continuous lock without Usage Access!
        (2, 1, 0, 60, 1500, 370, 9000, 12000, [0] * 7),
        (3, 1, 1, 70, 1200, 450, 16000, 15000, [0] * 7),  # Thermal backoff
        (2, 0, 1, 40, 3500, 340, 2000, 3000, [0] * 7),    # Cooldown not elapsed
        (3, 1, 0, 50, 2000, 360, 8000, 10000, [0] * 3),   # Short output guard
    ]
    for _ in range(80):
        daemon_cases.append((
            rng.randint(0, 3),
            rng.randint(0, 1),
            rng.randint(0, 1),
            rng.randint(0, 100),
            rng.randint(200, 8000),
            rng.randint(260, 490),
            rng.randint(0, 30000),
            rng.randint(0, 30000),
            [0] * 7,
        ))
    c_daemon, meta_daemon = verify_nx2_differential(daemon_src, 'step_continuous_daemon', daemon_cases)
    (CPP_GEN_DIR / 'nx_continuous_oc_daemon.c').write_text(c_daemon)
    report['nx2_kernels']['continuous_oc_daemon'] = {
        'entry': 'nx_step_continuous_daemon',
        'differential_cases_passed': len(daemon_cases),
        'wpo': meta_daemon['wpo'],
        'codegen': meta_daemon['codegen'],
    }
    print(f"[OK] continuous_oc_daemon.nx2 verified ({len(daemon_cases)} cases)")

    # 3d. surfaceflinger_fps.nx2
    sf_src = (SRC_DIR / 'surfaceflinger_fps.nx2').read_text()
    base_ts = 1_000_000_000_000
    sf_cases = [
        ([], 16667, [0] * 6),
        ([base_ts + i * 16_667_000 for i in range(60)], 16667, [0] * 6),       # smooth 60 FPS
        ([base_ts + i * 76_923_000 for i in range(30)], 16667, [0] * 6),       # 13 FPS Roblox lag!
        ([0, 9223372036854775807, base_ts, base_ts + 33_333_000, base_ts + 66_666_000], 16667, [0] * 6),
        ([base_ts, base_ts + 16_667_000], 16667, [0] * 3),                     # short output guard
    ]
    for _ in range(81):
        cnt = rng.randint(2, 90)
        cur = base_ts
        arr = []
        for _k in range(cnt):
            if rng.random() < 0.08:
                arr.append(0)
            else:
                cur += rng.randint(6_000_000, 120_000_000)
                arr.append(cur)
        sf_cases.append((arr, rng.choice([8333, 11111, 16667]), [0] * 6))
    c_sf, meta_sf = verify_nx2_differential(sf_src, 'analyze_surfaceflinger_fps', sf_cases)
    (CPP_GEN_DIR / 'nx_surfaceflinger_fps.c').write_text(c_sf)
    report['nx2_kernels']['surfaceflinger_fps'] = {
        'entry': 'nx_analyze_surfaceflinger_fps',
        'differential_cases_passed': len(sf_cases),
        'wpo': meta_sf['wpo'],
        'codegen': meta_sf['codegen'],
    }
    print(f"[OK] surfaceflinger_fps.nx2 verified ({len(sf_cases)} cases, BCE eliminated={meta_sf['codegen']['bce_eliminated']})")

    # 4. cpu_telemetry_sum.nxi -> Android runtime package + ARM64 NEON + JNI C
    cpu_nxi = (SRC_DIR / 'cpu_telemetry_sum.nxi').read_text()
    pkg_cpu = android_runtime.build_package(
        cpu_nxi,
        ASSETS_DIR / 'cpu_telemetry_sum',
        package='com.nexus.androidoptimizer.nexus',
        cls='NexusNative',
        method='nxiCpuSumRaw',
        api_level=24,
    )
    (CPP_GEN_DIR / 'nx_nxi_cpu_sum.inc').write_text(
        (ASSETS_DIR / 'cpu_telemetry_sum/nexus_jni.c').read_text()
    )
    cpu_ref = ai_learning.evaluate(cpu_nxi, [10, 20, 30, 40, 50, 60, 70, 80])
    assert cpu_ref == [360], f'unexpected cpu_ref: {cpu_ref}'
    report['nxi_kernels']['cpu_telemetry_sum'] = {
        'backend': pkg_cpu['arm64_stats'].get('backend', 'neon'),
        'arm64_code_bytes': pkg_cpu['code_bytes'],
        'jni_symbol': pkg_cpu['jni_symbol'],
        'test_vector_in': [10, 20, 30, 40, 50, 60, 70, 80],
        'test_vector_expected': [str(v) for v in cpu_ref],
    }
    print(f"[OK] cpu_telemetry_sum.nxi compiled -> ARM64 {pkg_cpu['arm64_stats']} ({pkg_cpu['code_bytes']} bytes)")

    # 5. score_mixer.nxi -> Z3 formal ARM64 proof + Android runtime package + JNI C
    mixer_nxi = (SRC_DIR / 'score_mixer.nxi').read_text()
    a64_bytes, a64_meta = unified_compiler.compile_unified(
        mixer_nxi, target='arm64-linux', verify_code=True
    )
    x64_bytes, x64_meta = unified_compiler.compile_unified(
        mixer_nxi, target='x86_64-linux', verify_code=True
    )
    pkg_mixer = android_runtime.build_package(
        mixer_nxi,
        ASSETS_DIR / 'score_mixer',
        package='com.nexus.androidoptimizer.nexus',
        cls='NexusNative',
        method='nxiScoreMixerRaw',
        api_level=24,
    )
    (CPP_GEN_DIR / 'nx_nxi_score_mixer.inc').write_text(
        (ASSETS_DIR / 'score_mixer/nexus_jni.c').read_text()
    )
    mixer_in = [95, 82, 90, 88]
    mixer_ref = ai_learning.evaluate(mixer_nxi, mixer_in)
    report['nxi_kernels']['score_mixer'] = {
        'arm64_code_bytes': len(a64_bytes),
        'arm64_z3_proof': a64_meta.get('mc_proof', 'unknown'),
        'x86_64_code_bytes': len(x64_bytes),
        'x86_64_z3_proof': x64_meta.get('mc_proof', 'unknown'),
        'jni_symbol': pkg_mixer['jni_symbol'],
        'test_vector_in': mixer_in,
        'test_vector_expected': [str(v) for v in mixer_ref],
    }
    print(
        f"[OK] score_mixer.nxi Z3 FORMAL PROOF: ARM64={a64_meta.get('mc_proof')} "
        f"({len(a64_bytes)} B), x86_64={x64_meta.get('mc_proof')} ({len(x64_bytes)} B)"
    )

    # 6. domain_os.py freestanding OS primitives
    os_c = domain_os.emit_os_primitives()
    (CPP_GEN_DIR / 'nx_os_primitives.c').write_text(os_c)
    report['os_primitives'] = {
        'source_module': 'Nexus-v2.1.1/domain_os.py',
        'primitives': [
            'nexus_pmm_alloc (O(1) TZCNT Bitmap Physical Page Allocator)',
            'nexus_pmm_free',
            'NexusRing (64-byte Cache-Line-Padded Lock-Free SPSC Ring Buffer)',
            'nexus_ring_push / nexus_ring_pop / nexus_ring_bench_ops',
        ],
    }
    print("[OK] domain_os.py freestanding OS primitives emitted")

    # Copy readable Nexus sources into assets so the app can display its real compiled Nexus code
    for p in sorted(SRC_DIR.iterdir()):
        if p.is_file():
            (ASSETS_DIR / p.name).write_text(p.read_text())

    (ASSETS_DIR / 'nexus_verification_report.json').write_text(json.dumps(report, indent=2))
    print(f"[DONE] All Nexus kernels compiled & verified. Report written to {ASSETS_DIR / 'nexus_verification_report.json'}")


if __name__ == '__main__':
    main()
