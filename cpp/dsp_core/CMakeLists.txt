add_library(miswolf_dsp_core STATIC
    src/contracts_v2.cpp
    src/radix2_fft.cpp
    src/polyphase_resampler.cpp
    src/frame_frontend.cpp
    src/feature_extractor.cpp
)

target_include_directories(miswolf_dsp_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
)
