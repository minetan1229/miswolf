cmake_minimum_required(VERSION 3.22.1)
project(miswolf_native LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Ensure 64-bit off_t for pread/lseek on 32-bit ABIs.
add_compile_definitions(_FILE_OFFSET_BITS=64)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(MISWOLF_BUILD_TESTS "Build Linux host ctest suite" ON)
option(MISWOLF_ENABLE_ASAN_UBSAN "Enable AddressSanitizer and UndefinedBehaviorSanitizer" OFF)
option(MISWOLF_ENABLE_TSAN "Enable ThreadSanitizer" OFF)

if(MISWOLF_ENABLE_ASAN_UBSAN AND MISWOLF_ENABLE_TSAN)
    message(FATAL_ERROR "MISWOLF_ENABLE_ASAN_UBSAN and MISWOLF_ENABLE_TSAN cannot be enabled simultaneously.")
endif()

# Deterministic IEEE-754 floating-point math across host and Android targets.
add_compile_options(-Wall -Wextra -Wpedantic -ffp-contract=off -fno-fast-math)

if(MISWOLF_ENABLE_ASAN_UBSAN)
    add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer -O1 -g)
    add_link_options(-fsanitize=address,undefined)
elseif(MISWOLF_ENABLE_TSAN)
    add_compile_options(-fsanitize=thread -fno-omit-frame-pointer -O1 -g)
    add_link_options(-fsanitize=thread)
endif()

add_subdirectory(dsp_core)

if(ANDROID)
    # 16KB ELF page-size alignment for Android 15+ devices.
    add_link_options(-Wl,-z,max-page-size=16384)
endif()

add_subdirectory(audio_engine)

if(MISWOLF_BUILD_TESTS AND NOT ANDROID)
    enable_testing()
    add_subdirectory(dsp_core/tests)
    add_subdirectory(audio_engine/tests)
endif()
