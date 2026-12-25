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
