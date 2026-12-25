cmake_minimum_required(VERSION 3.22.1)
project(nexus_opt C)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)

add_library(nexus_opt SHARED
    generated/nx_frame_analyzer.c
    generated/nx_memory_pressure.c
    generated/nx_thermal_governor.c
    generated/nx_game_overclock_governor.c
    generated/nx_continuous_oc_daemon.c
    generated/nx_surfaceflinger_fps.c
    generated/nx_os_primitives.c
    nx_nxi_wrappers.c
    nexus_android_bridge.c
)

target_compile_options(nexus_opt PRIVATE
    -O3
    -fno-fast-math
    -ffp-contract=off
    -fvisibility=default
    -Wall
    -Wextra
    -Wno-parentheses-equality
)

# Android 15/16 16KB ELF page-size alignment compliance
target_link_options(nexus_opt PRIVATE
    "-Wl,-z,max-page-size=16384"
)

target_link_libraries(nexus_opt
    m
    dl
    log
)
