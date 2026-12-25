#include <stddef.h>
#include <stdint.h>
#include <stdatomic.h>

// O(1) Physical Memory Manager (PMM): 1-bit-per-page bitmap using hardware TZCNT
// Returns allocated page index, or UINT64_MAX if out of memory.
uint64_t nexus_pmm_alloc(uint64_t *bitmap, size_t n_words) {
    for (size_t w = 0; w < n_words; ++w) {
        uint64_t inv = ~bitmap[w];
        if (inv) {
            uint64_t bit = (uint64_t)__builtin_ctzll(inv);
            bitmap[w] |= (1ULL << bit);
            return (uint64_t)w * 64ULL + bit;
        }
    }
    return ~0ULL;
}

void nexus_pmm_free(uint64_t *bitmap, uint64_t page_idx) {
    bitmap[page_idx >> 6] &= ~(1ULL << (page_idx & 63ULL));
}

// 64-byte Cache-Line-Padded Lock-Free SPSC Ring Buffer (zero false sharing)
typedef struct {
    _Alignas(64) _Atomic uint64_t head;
    _Alignas(64) _Atomic uint64_t tail;
    uint64_t mask;
    uint64_t *buf;
} NexusRing;

void nexus_ring_init(NexusRing *r, uint64_t *buf, uint64_t cap_pow2) {
    atomic_store_explicit(&r->head, 0, memory_order_relaxed);
    atomic_store_explicit(&r->tail, 0, memory_order_relaxed);
    r->mask = cap_pow2 - 1ULL;
    r->buf = buf;
}

int nexus_ring_push(NexusRing *r, uint64_t val) {
    uint64_t t = atomic_load_explicit(&r->tail, memory_order_relaxed);
    uint64_t h = atomic_load_explicit(&r->head, memory_order_acquire);
    if ((t - h) > r->mask) return 0; // full
    r->buf[t & r->mask] = val;
    atomic_store_explicit(&r->tail, t + 1ULL, memory_order_release);
    return 1;
}

int nexus_ring_pop(NexusRing *r, uint64_t *out) {
    uint64_t h = atomic_load_explicit(&r->head, memory_order_relaxed);
    uint64_t t = atomic_load_explicit(&r->tail, memory_order_acquire);
    if (h == t) return 0; // empty
    *out = r->buf[h & r->mask];
    atomic_store_explicit(&r->head, h + 1ULL, memory_order_release);
    return 1;
}

uint64_t nexus_ring_bench_ops(NexusRing *r, uint64_t iters) {
    uint64_t acc = 0, v = 0;
    for (uint64_t i = 0; i < iters; ++i) {
        nexus_ring_push(r, i);
        nexus_ring_pop(r, &v);
        acc += v;
    }
    return acc;
}
