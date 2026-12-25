/*
 * Nexus v2.1.1 — Android JNI Wrappers for NXI Kernels emitted by android_runtime.py
 * Keeps the verbatim android_runtime.emit_jni() C sources untouched while cleanly
 * namespacing the internal nexus_kernel / nexus_android_run symbols per kernel.
 */
#define nexus_kernel nexus_cpu_sum_kernel
#define nexus_android_run nexus_cpu_sum_run
#include "generated/nx_nxi_cpu_sum.inc"
#undef nexus_kernel
#undef nexus_android_run
#undef NEXUS_N_IN
#undef NEXUS_N_OUT

#define nexus_kernel nexus_score_mixer_kernel
#define nexus_android_run nexus_score_mixer_run
#include "generated/nx_nxi_score_mixer.inc"
#undef nexus_kernel
#undef nexus_android_run
#undef NEXUS_N_IN
#undef NEXUS_N_OUT
