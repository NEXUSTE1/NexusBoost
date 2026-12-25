#include <stdint.h>
#include <stdbool.h>
#include <stddef.h>
#include <stdlib.h>
#include <math.h>
#ifdef _WIN32
#define NX_EXPORT __declspec(dllexport)
#else
#define NX_EXPORT
#endif
#ifdef _OPENMP
#include <omp.h>
#endif
static inline int64_t nx_chk(int64_t i, int64_t n) { if ((uint64_t)i >= (uint64_t)n) abort(); return i; }

int64_t nx_step_continuous_daemon(int64_t oc_level, int64_t continuous_lock, int64_t detected_game, int64_t mem_pressure, int64_t avail_ram_mb, int64_t temp_c_x10, int64_t elapsed_since_sweep_ms, int64_t elapsed_since_clock_ms, int64_t *restrict out_cmd, int64_t out_cmd_len);
int64_t nx_daemon_clamp(int64_t v, int64_t lo, int64_t hi);
NX_EXPORT int64_t nx_step_continuous_daemon(int64_t oc_level, int64_t continuous_lock, int64_t detected_game, int64_t mem_pressure, int64_t avail_ram_mb, int64_t temp_c_x10, int64_t elapsed_since_sweep_ms, int64_t elapsed_since_clock_ms, int64_t *restrict out_cmd, int64_t out_cmd_len) {
    if ((out_cmd_len < 7)) {
    return 0;
    }
    int64_t lvl = (((oc_level < 0)) ? (0) : ((((oc_level > 3)) ? (3) : (oc_level))));
    int64_t mp = (((mem_pressure < 0)) ? (0) : ((((mem_pressure > 100)) ? (100) : (mem_pressure))));
    int64_t game_active = ((((continuous_lock == 1) || (detected_game == 1))) ? (1) : (0));
    int64_t sweep_interval_ms = 20000;
    int64_t mem_thresh = 65;
    int64_t cpu_floor = 35;
    int64_t gpu_tier = 0;
    int64_t next_tick = 7000;
    if (((game_active == 1) && (lvl > 0))) {
    if ((lvl == 3)) {
    sweep_interval_ms = 6000;
    mem_thresh = 30;
    cpu_floor = 92;
    gpu_tier = 2;
    next_tick = 3000;
    }
    else {
    if ((lvl == 2)) {
    sweep_interval_ms = 8000;
    mem_thresh = 38;
    cpu_floor = 80;
    gpu_tier = 2;
    next_tick = 3500;
    }
    else {
    sweep_interval_ms = 12000;
    mem_thresh = 48;
    cpu_floor = 60;
    gpu_tier = 1;
    next_tick = 4500;
    }
    }
    }
    else {
    if ((lvl > 0)) {
    sweep_interval_ms = 18000;
    mem_thresh = 58;
    cpu_floor = 50;
    gpu_tier = 1;
    next_tick = 6000;
    }
    }
    int64_t mode = (((lvl == 0)) ? (0) : ((((game_active == 1)) ? (2) : (1))));
    if ((temp_c_x10 >= 445)) {
    cpu_floor = 40;
    gpu_tier = 0;
    sweep_interval_ms = 15000;
    next_tick = 5000;
    mode = 3;
    }
    else {
    if ((temp_c_x10 >= 415)) {
    cpu_floor = nx_daemon_clamp((cpu_floor - 18), 45, 72);
    gpu_tier = (((gpu_tier > 1)) ? (1) : (gpu_tier));
    mode = 3;
    }
    }
    int64_t low_ram = ((((avail_ram_mb > 0) && (avail_ram_mb < 1800))) ? (1) : (0));
    int64_t force_extreme = ((((game_active == 1) && (lvl == 3))) ? (1) : (0));
    int64_t need_sweep = ((((mp >= mem_thresh) || ((low_ram == 1) || (force_extreme == 1)))) ? (1) : (0));
    int64_t do_sweep = ((((lvl > 0) && ((need_sweep == 1) && (elapsed_since_sweep_ms >= sweep_interval_ms)))) ? (1) : (0));
    int64_t do_clock = ((((lvl > 0) && ((game_active == 1) && (elapsed_since_clock_ms >= 10000)))) ? (1) : (0));
    int64_t aggr = (((lvl == 0)) ? (0) : (nx_daemon_clamp((((cpu_floor * 60) / 100) + ((gpu_tier * 18) + (((game_active == 1)) ? (14) : (0)))), 0, 100)));
    out_cmd[nx_chk(0, out_cmd_len)] = next_tick;
    out_cmd[nx_chk(1, out_cmd_len)] = do_sweep;
    out_cmd[nx_chk(2, out_cmd_len)] = do_clock;
    out_cmd[nx_chk(3, out_cmd_len)] = cpu_floor;
    out_cmd[nx_chk(4, out_cmd_len)] = gpu_tier;
    out_cmd[nx_chk(5, out_cmd_len)] = mode;
    out_cmd[nx_chk(6, out_cmd_len)] = aggr;
    return aggr;
}
NX_EXPORT int64_t nx_daemon_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
