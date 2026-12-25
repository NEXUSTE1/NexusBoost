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

int64_t nx_oc_clamp(int64_t v, int64_t lo, int64_t hi);
int64_t nx_compute_game_overclock(int64_t oc_level, int64_t in_game, int64_t frame_score, int64_t mem_pressure, int64_t temp_c_x10, int64_t battery_pct, int64_t *restrict out_ctrl, int64_t out_ctrl_len);
NX_EXPORT int64_t nx_oc_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
NX_EXPORT int64_t nx_compute_game_overclock(int64_t oc_level, int64_t in_game, int64_t frame_score, int64_t mem_pressure, int64_t temp_c_x10, int64_t battery_pct, int64_t *restrict out_ctrl, int64_t out_ctrl_len) {
    if ((out_ctrl_len < 7)) {
    return 0;
    }
    int64_t lvl = (((oc_level < 0)) ? (0) : ((((oc_level > 3)) ? (3) : (oc_level))));
    int64_t fs = (((frame_score < 0)) ? (0) : ((((frame_score > 100)) ? (100) : (frame_score))));
    int64_t mp = (((mem_pressure < 0)) ? (0) : ((((mem_pressure > 100)) ? (100) : (mem_pressure))));
    int64_t bat = (((battery_pct < 0)) ? (0) : ((((battery_pct > 100)) ? (100) : (battery_pct))));
    int64_t cpu_floor = 30;
    int64_t gpu_tier = 0;
    int64_t fixed_perf = 0;
    if ((lvl == 1)) {
    cpu_floor = 55;
    gpu_tier = 1;
    fixed_perf = (((in_game == 1)) ? (1) : (0));
    }
    else {
    if ((lvl == 2)) {
    cpu_floor = (((in_game == 1)) ? (78) : (60));
    gpu_tier = (((in_game == 1)) ? (2) : (1));
    fixed_perf = (((in_game == 1)) ? (1) : (0));
    }
    else {
    if ((lvl == 3)) {
    cpu_floor = (((in_game == 1)) ? (92) : (70));
    gpu_tier = 2;
    fixed_perf = 1;
    }
    }
    }
    if (((in_game == 1) && ((lvl > 0) && (fs < 85)))) {
    cpu_floor = nx_oc_clamp((cpu_floor + 8), 30, 95);
    }
    int64_t therm_guard = 0;
    if ((temp_c_x10 >= 450)) {
    cpu_floor = 40;
    gpu_tier = 0;
    fixed_perf = 0;
    therm_guard = 1;
    }
    else {
    if ((temp_c_x10 >= 425)) {
    cpu_floor = nx_oc_clamp((cpu_floor - 22), 45, 70);
    gpu_tier = (((gpu_tier > 1)) ? (1) : (gpu_tier));
    fixed_perf = 0;
    therm_guard = 1;
    }
    else {
    if ((temp_c_x10 >= 405)) {
    cpu_floor = nx_oc_clamp((cpu_floor - 10), 50, 82);
    therm_guard = 1;
    }
    }
    }
    if ((bat < 15)) {
    cpu_floor = (((cpu_floor < 25)) ? (25) : ((((cpu_floor > 60)) ? (60) : (cpu_floor))));
    fixed_perf = 0;
    }
    int64_t downscale = 100;
    if ((lvl == 3)) {
    downscale = (((fs < 65)) ? (55) : ((((fs < 80)) ? (65) : (75))));
    }
    else {
    if ((lvl == 2)) {
    downscale = (((fs < 75)) ? (70) : (80));
    }
    else {
    if ((lvl == 1)) {
    downscale = (((fs < 70)) ? (80) : (90));
    }
    else {
    downscale = 100;
    }
    }
    }
    int64_t trim_thresh = (((in_game == 1)) ? (50) : ((((lvl >= 2)) ? (62) : (72))));
    int64_t should_trim = ((((lvl > 0) && (mp >= trim_thresh))) ? (1) : (0));
    int64_t boost_score = (((lvl == 0)) ? (0) : (nx_oc_clamp((((cpu_floor * 65) / 100) + ((gpu_tier * 15) + (fixed_perf * 10))), 0, 100)));
    out_ctrl[nx_chk(0, out_ctrl_len)] = cpu_floor;
    out_ctrl[nx_chk(1, out_ctrl_len)] = gpu_tier;
    out_ctrl[nx_chk(2, out_ctrl_len)] = downscale;
    out_ctrl[nx_chk(3, out_ctrl_len)] = should_trim;
    out_ctrl[nx_chk(4, out_ctrl_len)] = fixed_perf;
    out_ctrl[nx_chk(5, out_ctrl_len)] = therm_guard;
    out_ctrl[nx_chk(6, out_ctrl_len)] = boost_score;
    return boost_score;
}
