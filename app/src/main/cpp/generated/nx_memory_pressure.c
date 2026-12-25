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

int64_t nx_mem_clamp(int64_t v, int64_t lo, int64_t hi);
int64_t nx_classify_memory_pressure(int64_t total_kb, int64_t avail_kb, int64_t cached_kb, int64_t swap_total_kb, int64_t swap_free_kb, int64_t low_mem_thresh_kb, int64_t *restrict out_metrics, int64_t out_metrics_len);
NX_EXPORT int64_t nx_mem_clamp(int64_t v, int64_t lo, int64_t hi) {
    return (((v < lo)) ? (lo) : ((((v > hi)) ? (hi) : (v))));
}
NX_EXPORT int64_t nx_classify_memory_pressure(int64_t total_kb, int64_t avail_kb, int64_t cached_kb, int64_t swap_total_kb, int64_t swap_free_kb, int64_t low_mem_thresh_kb, int64_t *restrict out_metrics, int64_t out_metrics_len) {
    if (((total_kb <= 0) || (out_metrics_len < 5))) {
    return 0;
    }
    int64_t safe_avail = (((avail_kb < 0)) ? (0) : ((((avail_kb > total_kb)) ? (total_kb) : (avail_kb))));
    int64_t safe_cached = (((cached_kb < 0)) ? (0) : ((((cached_kb > total_kb)) ? (total_kb) : (cached_kb))));
    int64_t used_kb = (total_kb - safe_avail);
    int64_t ram_used_pct = nx_mem_clamp(((used_kb * 100) / total_kb), 0, 100);
    int64_t eff_free_kb = nx_mem_clamp((safe_avail + ((safe_cached * 40) / 100)), 0, total_kb);
    int64_t headroom_pct = nx_mem_clamp(((eff_free_kb * 100) / total_kb), 0, 100);
    int64_t swap_pct = 0;
    if ((swap_total_kb > 0)) {
    int64_t safe_swap_free = (((swap_free_kb < 0)) ? (0) : ((((swap_free_kb > swap_total_kb)) ? (swap_total_kb) : (swap_free_kb))));
    int64_t swap_used = (swap_total_kb - safe_swap_free);
    swap_pct = nx_mem_clamp(((swap_used * 100) / swap_total_kb), 0, 100);
    }
    int64_t lmkd_pen = 0;
    if ((low_mem_thresh_kb > 0)) {
    int64_t warn_zone = (low_mem_thresh_kb * 2);
    if ((safe_avail < warn_zone)) {
    lmkd_pen = nx_mem_clamp((((warn_zone - safe_avail) * 25) / warn_zone), 0, 25);
    }
    }
    int64_t raw_p = ((((ram_used_pct * 65) / 100) + ((swap_pct * 20) / 100)) + lmkd_pen);
    int64_t pressure = (((raw_p < 0)) ? (0) : ((((raw_p > 100)) ? (100) : (raw_p))));
    int64_t action = 0;
    if ((pressure >= 78)) {
    action = 3;
    }
    else {
    if ((pressure >= 60)) {
    action = 2;
    }
    else {
    if ((pressure >= 42)) {
    action = 1;
    }
    else {
    action = 0;
    }
    }
    }
    out_metrics[nx_chk(0, out_metrics_len)] = ram_used_pct;
    out_metrics[nx_chk(1, out_metrics_len)] = headroom_pct;
    out_metrics[nx_chk(2, out_metrics_len)] = swap_pct;
    out_metrics[nx_chk(3, out_metrics_len)] = pressure;
    out_metrics[nx_chk(4, out_metrics_len)] = action;
    return pressure;
}
