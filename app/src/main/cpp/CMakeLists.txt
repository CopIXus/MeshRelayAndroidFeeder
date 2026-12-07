cmake_minimum_required(VERSION 3.22.1)
project(meshrelay_feeder_native)

add_library(meshrelay_native SHARED
    native_bridge.cpp
    opus_stub.cpp
    dmr_stub.cpp
)

find_library(log-lib log)

target_link_libraries(meshrelay_native ${log-lib})
