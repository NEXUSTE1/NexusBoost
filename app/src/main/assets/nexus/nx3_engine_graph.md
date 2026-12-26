# NX3 Knowledge Graph Report: `nexus_boost_v3`

- **Content Hash**: `a88899ffd7a1549f`
- **Graph Size**: 17 nodes, 23 edges (`100% EXTRACTED`)
- **Static Proofs**: BCE safe=0, certified parallel loops=0

## Functions & Signatures
| Function | Signature | Export C | Effects |
| :--- | :--- | :---: | :--- |
| `nx3ProbeHardware` | `(out_hw:[i64])->i64` | yes | `ALLOC, READ_MEM, SYS_IO, WRITE_MEM` |
| `nx3AnalyzeFrames` | `(frames:[i64], budget_us:i64, out_stats:[i64])->i64` | yes | `pure` |
| `nx3ClassifyMemory` | `(total_kb:i64, avail_kb:i64, cached_kb:i64, swap_total_kb:i64, swap_free_kb:i64, psi_x100:i64, out_mem:[i64])->i64` | yes | `WRITE_MEM` |
| `nx3StepDaemon` | `(oc_level:i64, continuous_lock:i64, detected_game:i64, mem_pressure:i64, avail_mb:i64, psi_x100:i64, temp_cx10:i64, frame_smoothness:i64, elapsed_sweep_ms:i64, elapsed_clock_ms:i64, out_cmd:[i64])->i64` | yes | `WRITE_MEM` |
| `nx3SchedBoost` | `(nice_val:i64)->i64` | yes | `SYS_IO` |
| `nx3SelfBenchmark` | `(iters:i64, out_bench:[i64])->i64` | yes | `ALLOC, READ_MEM, SYS_IO, WRITE_MEM` |
| `nx3StepFrameGen` | `(real_fps_x10:i64, target_hz_x10:i64, p95_frame_us:i64, temp_c_x10:i64, psi_x100:i64, mult_req:i64, scene_diff_x1000:i64, prev_drop_streak:i64, out_fg:[i64])->i64` | yes | `WRITE_MEM` |
| `nx3FrameSlots` | `(fps10:i64, hz10:i64, requested:i64, submission_us:i64, thermal_status:i64)->i64` | yes | `pure` |
| `main` | `()->void` | no | `ALLOC, READ_MEM, SYS_IO` |

## Dependency Edges (`EXTRACTED`)
| Source | Relation | Target |
| :--- | :--- | :--- |
| `fn:nx3ProbeHardware` | `CALLS` | `kern:sys_meminfo_pack` |
| `fn:nx3ProbeHardware` | `CALLS` | `kern:sys_psi_mem_x100` |
| `fn:nx3ProbeHardware` | `CALLS` | `kern:sys_thermal_mc` |
| `fn:nx3ProbeHardware` | `CALLS` | `kern:sys_cpu_freq_pack` |
| `fn:nx3AnalyzeFrames` | `CALLS` | `kern:frame_stats_simd` |
| `fn:nx3SchedBoost` | `CALLS` | `kern:sys_sched_boost` |
| `fn:nx3SelfBenchmark` | `CALLS` | `kern:crc32c_hw` |
| `fn:nx3SelfBenchmark` | `CALLS` | `fn:nx3ProbeHardware` |
| `fn:nx3SelfBenchmark` | `CALLS` | `fn:nx3AnalyzeFrames` |
| `fn:nx3SelfBenchmark` | `CALLS` | `fn:nx3StepDaemon` |
| `fn:main` | `CALLS` | `fn:nx3ProbeHardware` |
| `fn:main` | `CALLS` | `fn:nx3ClassifyMemory` |
| `fn:main` | `CALLS` | `fn:nx3StepDaemon` |
| `fn:main` | `CALLS` | `fn:nx3SelfBenchmark` |
