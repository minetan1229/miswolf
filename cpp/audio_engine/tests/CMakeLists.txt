add_executable(test_audio_engine_suite
    test_audio_engine_suite.cpp
)
target_link_libraries(test_audio_engine_suite PRIVATE miswolf_audio_engine_core)

add_test(NAME test_ae_state_lifecycle COMMAND test_audio_engine_suite state_lifecycle)
add_test(NAME test_ae_spsc_and_guards COMMAND test_audio_engine_suite spsc_and_guards)
add_test(NAME test_ae_playback_mixer COMMAND test_audio_engine_suite playback_mixer)
add_test(NAME test_ae_calibration_and_metronome COMMAND test_audio_engine_suite calibration_and_metronome)
add_test(NAME test_ae_offline_jobs_and_take COMMAND test_audio_engine_suite offline_jobs_and_take)

if(NOT MISWOLF_ENABLE_ASAN_UBSAN AND NOT MISWOLF_ENABLE_TSAN)
    add_executable(test_ae_rt_zero_alloc
        test_ae_rt_zero_alloc.cpp
    )
    target_link_libraries(test_ae_rt_zero_alloc PRIVATE miswolf_audio_engine_core)
    target_link_options(test_ae_rt_zero_alloc PRIVATE
        -Wl,--wrap=malloc
        -Wl,--wrap=calloc
        -Wl,--wrap=realloc
    )
    add_test(NAME test_ae_rt_zero_alloc COMMAND test_ae_rt_zero_alloc)
endif()
