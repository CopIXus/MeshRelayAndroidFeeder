cmake_minimum_required(VERSION 3.22.1)
project(meshrelay_feeder_native C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_C_STANDARD 11)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

set(TP ${CMAKE_CURRENT_SOURCE_DIR}/third_party)
set(OPUS_ROOT ${TP}/opus)

# --- kissfft (float, generic C) ---
add_library(kissfft STATIC ${TP}/kissfft/kiss_fft.c)
target_include_directories(kissfft PUBLIC ${TP}/kissfft)
target_compile_options(kissfft PRIVATE -O3 -ffast-math -w)

# --- libopus (float, alloca, no intrinsics / DNN) ---
# The vendored checkout lacks opus/cmake and opus/dnn, so add_subdirectory(third_party/opus)
# cannot work. opus_sources.txt mirrors celt_sources.mk + silk_sources.mk (common + float)
# + opus_sources.mk; build macros come from opus_config.h, force-included into each file.
file(STRINGS ${CMAKE_CURRENT_SOURCE_DIR}/opus_sources.txt OPUS_REL_SOURCES)
set(OPUS_ABS_SOURCES "")
foreach(f ${OPUS_REL_SOURCES})
    list(APPEND OPUS_ABS_SOURCES ${OPUS_ROOT}/${f})
endforeach()
add_library(opus STATIC ${OPUS_ABS_SOURCES})
target_include_directories(opus
    PUBLIC  ${OPUS_ROOT}/include
    PRIVATE ${OPUS_ROOT} ${OPUS_ROOT}/celt ${OPUS_ROOT}/silk ${OPUS_ROOT}/silk/float
)
target_compile_options(opus PRIVATE
    -O2 -w
    "SHELL:-include ${CMAKE_CURRENT_SOURCE_DIR}/opus_config.h"
)

# --- mbelib (ISC, AMBE+2 for DMR). Its own CMakeLists builds tests, so list sources. ---
add_library(mbe STATIC
    ${TP}/mbelib/mbelib.c
    ${TP}/mbelib/ambe3600x2450.c
    ${TP}/mbelib/ambe3600x2400.c
    ${TP}/mbelib/ecc.c
    ${TP}/mbelib/imbe7100x4400.c
    ${TP}/mbelib/imbe7200x4400.c
)
target_include_directories(mbe PUBLIC ${TP}/mbelib)
target_compile_options(mbe PRIVATE -O2 -w)

# --- feeder JNI library ---
add_library(meshrelay_native SHARED
    native_bridge.cpp
    airspy_iq.cpp
    channelizer.cpp
    opus_encoder.cpp
    dmr_decoder.cpp
)
target_compile_options(meshrelay_native PRIVATE -O3 -Wall -Wextra -Wno-unused-parameter)
# Lets the 20 Msps half-band FIR vectorize; channelizer.cpp relies on NaN checks, so not global.
set_source_files_properties(airspy_iq.cpp PROPERTIES COMPILE_OPTIONS "-ffast-math")

find_library(log-lib log)

target_link_libraries(meshrelay_native
    kissfft
    opus
    mbe
    ${log-lib}
    m
)
