cmake_minimum_required(VERSION 3.22.1)
project(meshrelay_feeder_native)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_C_STANDARD 11)

set(TP ${CMAKE_SOURCE_DIR}/third_party)
set(OPUS_ROOT ${TP}/opus)

# --- kissfft ---
add_library(kissfft STATIC ${TP}/kissfft/kiss_fft.c)
target_include_directories(kissfft PUBLIC ${TP}/kissfft)
target_compile_definitions(kissfft PRIVATE kiss_fft_scalar=float)

# --- libopus (float, alloca, no DNN) ---
file(STRINGS ${CMAKE_SOURCE_DIR}/opus_sources.txt OPUS_REL_SOURCES)
set(OPUS_ABS_SOURCES "")
foreach(f ${OPUS_REL_SOURCES})
    list(APPEND OPUS_ABS_SOURCES ${OPUS_ROOT}/${f})
endforeach()
add_library(opus_static STATIC ${OPUS_ABS_SOURCES})
target_include_directories(opus_static PUBLIC
    ${OPUS_ROOT}/include
    ${OPUS_ROOT}
    ${OPUS_ROOT}/celt
    ${OPUS_ROOT}/silk
    ${OPUS_ROOT}/silk/float
)
target_compile_definitions(opus_static PRIVATE
    OPUS_BUILD
    FLOATING_POINT
    USE_ALLOCA
    HAVE_LRINT
    HAVE_LRINTF
    PACKAGE_VERSION="1.5.2"
)
# Silence unused-parameter noise from vendored sources.
if (CMAKE_C_COMPILER_ID MATCHES "Clang|GNU")
    target_compile_options(opus_static PRIVATE -Wno-unused-parameter -Wno-shadow)
endif()

# --- mbelib (AMBE+2 for DMR) ---
add_library(mbe_static STATIC
    ${TP}/mbelib/mbelib.c
    ${TP}/mbelib/ambe3600x2450.c
    ${TP}/mbelib/ambe3600x2400.c
    ${TP}/mbelib/ecc.c
    ${TP}/mbelib/imbe7100x4400.c
    ${TP}/mbelib/imbe7200x4400.c
)
target_include_directories(mbe_static PUBLIC ${TP}/mbelib)
target_compile_definitions(mbe_static PRIVATE _USE_MATH_DEFINES)
if (CMAKE_C_COMPILER_ID MATCHES "Clang|GNU")
    target_compile_options(mbe_static PRIVATE -Wno-unused-parameter)
endif()
# Ensure C symbols are visible when linked into the C++ shared lib.
set_target_properties(mbe_static PROPERTIES LINKER_LANGUAGE C)

# --- feeder native shared lib ---
add_library(meshrelay_native SHARED
    native_bridge.cpp
    channelizer.cpp
    opus_encoder.cpp
    dmr_decoder.cpp
)

target_include_directories(meshrelay_native PRIVATE
    ${CMAKE_SOURCE_DIR}
    ${TP}/kissfft
    ${OPUS_ROOT}/include
    ${TP}/mbelib
)

find_library(log-lib log)

target_link_libraries(meshrelay_native
    kissfft
    opus_static
    mbe_static
    ${log-lib}
    m
)
