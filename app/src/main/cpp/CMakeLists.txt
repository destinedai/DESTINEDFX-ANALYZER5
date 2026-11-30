cmake_minimum_required(VERSION 3.22.1)
project(destinedfx_native_core LANGUAGES CXX)

add_library(destinedfx_native_core SHARED market_core.cpp)
target_compile_features(destinedfx_native_core PRIVATE cxx_std_17)
target_compile_options(destinedfx_native_core PRIVATE -O3 -fno-exceptions -fno-rtti)
find_library(log-lib log)
target_link_libraries(destinedfx_native_core PRIVATE ${log-lib})
