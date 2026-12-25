add_library(miswolf_dsp_core STATIC
    src/contracts_v2.cpp
)

target_include_directories(miswolf_dsp_core
    PUBLIC
        ${CMAKE_CURRENT_SOURCE_DIR}/include
)
