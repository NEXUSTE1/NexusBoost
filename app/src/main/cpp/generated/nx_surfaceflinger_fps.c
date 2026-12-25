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

int64_t nx_analyze_surfaceflinger_fps(int64_t *restrict timestamps_ns, int64_t timestamps_ns_len, int64_t budget_us, int64_t *restrict out_sf, int64_t out_sf_len);
int64_t nx_sf_clamp(int64_t v, int64_t lo, int64_t hi);
NX_EXPORT int64_t nx_analyze_surfaceflinger_fps(int64_t *restrict timestamps_ns, int64_t timestamps_ns_len, int64_t budget_us, int64_t *restrict out_sf, int64_t out_sf_len) {
    int64_t n = timestamps_ns_len;
    int64_t safe_budget = (((budget_us <= 1000)) ? (16667) : (budget_us));
    if (((n < 2) || (out_sf_len < 6))) {
    return 0;
    }
    int64_t max_valid_ts = 8000000000000000000;
    int64_t prev_ts = 0;
    int64_t has_prev = 0;
    int64_t total_dt_us = 0;
    int64_t intervals = 0;
    int64_t worst_us = 0;
    int64_t jank_cnt = 0;
    int64_t jank_thresh = (safe_budget + 4000);
    for (int64_t i = 0; i < timestamps_ns_len; ++i) {
    int64_t ts = timestamps_ns[i];
    if (((ts > 0) && (ts < max_valid_ts))) {
    if (((has_prev == 1) && (ts > prev_ts))) {
    int64_t dt_us = ((ts - prev_ts) / 1000);
    if (((dt_us >= 2000) && (dt_us <= 500000))) {
    total_dt_us = (total_dt_us + dt_us);
    intervals = (intervals + 1);
    if ((dt_us > worst_us)) {
    worst_us = dt_us;
    }
    if ((dt_us > jank_thresh)) {
    jank_cnt = (jank_cnt + 1);
    }
    }
    }
    prev_ts = ts;
    has_prev = 1;
    }
    }
    if ((intervals <= 0)) {
    out_sf[nx_chk(0, out_sf_len)] = 0;
    out_sf[nx_chk(1, out_sf_len)] = 0;
    out_sf[nx_chk(2, out_sf_len)] = 0;
    out_sf[nx_chk(3, out_sf_len)] = 0;
    out_sf[nx_chk(4, out_sf_len)] = 0;
    out_sf[nx_chk(5, out_sf_len)] = 0;
    return 0;
    }
    int64_t avg_us = (total_dt_us / intervals);
    int64_t safe_avg = (((avg_us <= 1000)) ? (1000) : (avg_us));
    int64_t fps_x10 = nx_sf_clamp((10000000 / safe_avg), 10, 2400);
    int64_t target_fps_x10 = nx_sf_clamp((10000000 / safe_budget), 240, 2400);
    int64_t fps_ratio_score = nx_sf_clamp(((fps_x10 * 100) / target_fps_x10), 0, 100);
    int64_t jank_pen = nx_sf_clamp(((jank_cnt * 40) / intervals), 0, 40);
    int64_t score = nx_sf_clamp((fps_ratio_score - jank_pen), 0, 100);
    out_sf[nx_chk(0, out_sf_len)] = intervals;
    out_sf[nx_chk(1, out_sf_len)] = fps_x10;
    out_sf[nx_chk(2, out_sf_len)] = avg_us;
    out_sf[nx_chk(3, out_sf_len)] = worst_us;
    out_sf[nx_chk(4, out_sf_len)] = jank_cnt;
    out_sf[nx_chk(5, out_sf_len)] = score;
    return fps_x10;
}
NX_EXPORT int64_t nx_sf_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
