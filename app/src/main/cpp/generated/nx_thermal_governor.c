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

int64_t nx_therm_clamp(int64_t v, int64_t lo, int64_t hi);
int64_t nx_evaluate_system_health(int64_t frame_score, int64_t mem_pressure, int64_t cpu_load_pct, int64_t temp_c_x10, int64_t prev_temp_c_x10, int64_t storage_free_pct, int64_t anim_scale_x100, int64_t *restrict out_plan, int64_t out_plan_len);
NX_EXPORT int64_t nx_therm_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
NX_EXPORT int64_t nx_evaluate_system_health(int64_t frame_score, int64_t mem_pressure, int64_t cpu_load_pct, int64_t temp_c_x10, int64_t prev_temp_c_x10, int64_t storage_free_pct, int64_t anim_scale_x100, int64_t *restrict out_plan, int64_t out_plan_len) {
    if ((out_plan_len < 6)) {
    return 0;
    }
    int64_t fs = (((frame_score < 0)) ? (0) : ((((frame_score > 100)) ? (100) : (frame_score))));
    int64_t mp = (((mem_pressure < 0)) ? (0) : ((((mem_pressure > 100)) ? (100) : (mem_pressure))));
    int64_t cpu = (((cpu_load_pct < 0)) ? (0) : ((((cpu_load_pct > 100)) ? (100) : (cpu_load_pct))));
    int64_t sf = (((storage_free_pct < 0)) ? (0) : ((((storage_free_pct > 100)) ? (100) : (storage_free_pct))));
    int64_t delta_t = (temp_c_x10 - prev_temp_c_x10);
    int64_t rise_pen = (((delta_t > 5)) ? (nx_therm_clamp(((delta_t - 5) * 2), 0, 15)) : (0));
    int64_t over_cool = (((temp_c_x10 > 300)) ? ((temp_c_x10 - 300)) : (0));
    int64_t base_therm = (100 - ((over_cool * 100) / 180));
    int64_t therm_headroom = nx_therm_clamp((base_therm - rise_pen), 0, 100);
    int64_t therm_state = 0;
    if ((temp_c_x10 >= 430)) {
    therm_state = 3;
    }
    else {
    if ((temp_c_x10 >= 395)) {
    therm_state = 2;
    }
    else {
    if ((temp_c_x10 >= 360)) {
    therm_state = 1;
    }
    else {
    therm_state = 0;
    }
    }
    }
    int64_t storage_health = (((sf >= 25)) ? (100) : (nx_therm_clamp((sf * 4), 0, 100)));
    int64_t mem_health = (100 - mp);
    int64_t cpu_health = (100 - ((cpu * 85) / 100));
    int64_t weighted_sum = (((((fs * 35) + (mem_health * 25)) + (therm_headroom * 20)) + (cpu_health * 10)) + (storage_health * 10));
    int64_t overall = nx_therm_clamp((weighted_sum / 100), 0, 100);
    int64_t mask = 0;
    if ((mp >= 55)) {
    mask = (mask | 1);
    }
    if (((mp >= 40) || (sf < 20))) {
    mask = (mask | 2);
    }
    if ((anim_scale_x100 > 50)) {
    mask = (mask | 4);
    }
    if ((therm_state >= 2)) {
    mask = (mask | 8);
    }
    if ((sf < 15)) {
    mask = (mask | 16);
    }
    int64_t rec_anim = (((therm_state >= 2)) ? (50) : ((((fs < 85)) ? (50) : (50))));
    out_plan[nx_chk(0, out_plan_len)] = overall;
    out_plan[nx_chk(1, out_plan_len)] = therm_headroom;
    out_plan[nx_chk(2, out_plan_len)] = therm_state;
    out_plan[nx_chk(3, out_plan_len)] = storage_health;
    out_plan[nx_chk(4, out_plan_len)] = rec_anim;
    out_plan[nx_chk(5, out_plan_len)] = mask;
    return overall;
}
