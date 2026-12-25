find_package(oboe REQUIRED CONFIG)

add_library(miswolf_native SHARED
    src/jni_bridge.cpp
)

target_link_libraries(miswolf_native
    PRIVATE
        miswolf_dsp_core
        oboe::oboe
        log
)
