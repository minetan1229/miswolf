find_package(Threads REQUIRED)

add_executable(test_contracts_v2
    test_contracts_v2.cpp
)

target_link_libraries(test_contracts_v2
    PRIVATE
        miswolf_dsp_core
)

target_compile_definitions(test_contracts_v2
    PRIVATE
        MISWOLF_REPO_ROOT="${CMAKE_SOURCE_DIR}/.."
)

add_test(NAME test_contracts_v2 COMMAND test_contracts_v2)

add_executable(test_dsp_core_suite
    test_dsp_core_suite.cpp
)

target_link_libraries(test_dsp_core_suite
    PRIVATE
        miswolf_dsp_core
        Threads::Threads
)

set(MISWOLF_DSP_TESTS
    test_yin_pitch_accuracy
    test_hnr_boersma_window_correction
    test_tuning_and_voiced_mask
    test_guide_note_boundaries
    test_scoop_boundaries
    test_vibrato_boundaries
    test_polyphase_fir_resampler
    test_umxhq_fractional_delay_subtraction
    test_non_finite_cancel_and_corrupt
    test_tsan_spsc_and_parallel_extractor
    test_ref_features_v2_golden_roundtrip
    test_correlation_mono_downmix
    test_vocal_subtractor_streaming_parity_and_leading_silence
)

foreach(test_name IN LISTS MISWOLF_DSP_TESTS)
    add_test(NAME ${test_name} COMMAND test_dsp_core_suite ${test_name})
endforeach()

if(NOT MISWOLF_ENABLE_ASAN_UBSAN AND NOT MISWOLF_ENABLE_TSAN)
    add_executable(test_rt_zero_alloc
        test_rt_zero_alloc.cpp
    )
    target_link_libraries(test_rt_zero_alloc
        PRIVATE
            miswolf_dsp_core
    )
    target_link_options(test_rt_zero_alloc
        PRIVATE
            -Wl,--wrap=malloc
            -Wl,--wrap=calloc
            -Wl,--wrap=realloc
    )
    add_test(NAME test_rt_zero_alloc COMMAND test_rt_zero_alloc)
endif()
