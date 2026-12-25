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

int64_t nx_frame_clamp(int64_t v, int64_t lo, int64_t hi);
int64_t nx_analyze_frames(int64_t *restrict frame_us, int64_t frame_us_len, int64_t budget_us, int64_t *restrict out_stats, int64_t out_stats_len);
NX_EXPORT int64_t nx_frame_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
NX_EXPORT int64_t nx_analyze_frames(int64_t *restrict frame_us, int64_t frame_us_len, int64_t budget_us, int64_t *restrict out_stats, int64_t out_stats_len) {
    int64_t n = frame_us_len;
    int64_t out_n = out_stats_len;
    int64_t safe_budget = (((budget_us <= 1000)) ? (16667) : (budget_us));
    if (((n <= 0) || (out_n < 8))) {
    return 100;
    }
    int64_t total_us = 0;
    int64_t valid_cnt = 0;
    int64_t max_us = 0;
    int64_t jank_cnt = 0;
    int64_t freeze_cnt = 0;
    int64_t jitter_sum = 0;
    int64_t prev_us = 0;
    int64_t has_prev = 0;
    int64_t jank_thresh = (safe_budget + 2500);
    int64_t freeze_thresh = (safe_budget * 2);
    for (int64_t i = 0; i < frame_us_len; ++i) {
    int64_t dt = frame_us[i];
    if ((dt > 0)) {
    int64_t clamped_dt = (((dt < 1000)) ? (1000) : ((((dt > 500000)) ? (500000) : (dt))));
    total_us = (total_us + clamped_dt);
    valid_cnt = (valid_cnt + 1);
    if ((clamped_dt > max_us)) {
    max_us = clamped_dt;
    }
    if ((clamped_dt > jank_thresh)) {
    jank_cnt = (jank_cnt + 1);
    }
    if ((clamped_dt > freeze_thresh)) {
    freeze_cnt = (freeze_cnt + 1);
    }
    if ((has_prev == 1)) {
    jitter_sum = (jitter_sum + (((clamped_dt >= prev_us)) ? ((clamped_dt - prev_us)) : ((prev_us - clamped_dt))));
    }
    prev_us = clamped_dt;
    has_prev = 1;
    }
    }
    if ((valid_cnt <= 0)) {
    out_stats[nx_chk(0, out_stats_len)] = 0;
    out_stats[nx_chk(1, out_stats_len)] = safe_budget;
    out_stats[nx_chk(2, out_stats_len)] = safe_budget;
    out_stats[nx_chk(3, out_stats_len)] = 0;
    out_stats[nx_chk(4, out_stats_len)] = 0;
    out_stats[nx_chk(5, out_stats_len)] = 100;
    out_stats[nx_chk(6, out_stats_len)] = (10000000 / safe_budget);
    out_stats[nx_chk(7, out_stats_len)] = 0;
    return 100;
    }
    int64_t avg_us = (total_us / valid_cnt);
    int64_t jitter_denom = (((valid_cnt > 1)) ? ((valid_cnt - 1)) : (1));
    int64_t avg_jitter = (jitter_sum / jitter_denom);
    int64_t safe_avg = (((avg_us <= 1000)) ? (1000) : (avg_us));
    int64_t max_fps_x10 = ((10000000 / safe_budget) + 5);
    int64_t eff_fps_x10 = nx_frame_clamp((10000000 / safe_avg), 10, max_fps_x10);
    int64_t jank_pen = nx_frame_clamp(((jank_cnt * 90) / valid_cnt), 0, 45);
    int64_t freeze_pen = nx_frame_clamp(((freeze_cnt * 150) / valid_cnt), 0, 30);
    int64_t jitter_pen = nx_frame_clamp(((avg_jitter * 25) / safe_budget), 0, 25);
    int64_t score = nx_frame_clamp((100 - ((jank_pen + freeze_pen) + jitter_pen)), 0, 100);
    out_stats[nx_chk(0, out_stats_len)] = valid_cnt;
    out_stats[nx_chk(1, out_stats_len)] = avg_us;
    out_stats[nx_chk(2, out_stats_len)] = max_us;
    out_stats[nx_chk(3, out_stats_len)] = jank_cnt;
    out_stats[nx_chk(4, out_stats_len)] = freeze_cnt;
    out_stats[nx_chk(5, out_stats_len)] = score;
    out_stats[nx_chk(6, out_stats_len)] = eff_fps_x10;
    out_stats[nx_chk(7, out_stats_len)] = avg_jitter;
    return score;
}
