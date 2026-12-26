find_package(Threads REQUIRED)

add_library(miswolf_audio_engine_core STATIC
    src/playback_mixer.cpp
    src/calibration_and_guards.cpp
    src/audio_engine_session.cpp
)

target_include_directories(miswolf_audio_engine_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
)

target_link_libraries(miswolf_audio_engine_core
    PUBLIC
        miswolf_dsp_core
        Threads::Threads
)

if(ANDROID)
    find_package(oboe REQUIRED CONFIG)

    add_library(miswolf_native SHARED
        src/oboe_audio_backend.cpp
        src/jni_bridge.cpp
    )

    target_link_libraries(miswolf_native
        PRIVATE
            miswolf_audio_engine_core
            oboe::oboe
            log
    )
endif()
