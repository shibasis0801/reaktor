cmake_minimum_required(VERSION 3.20)
project(reaktor_state LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)
set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(REAKTOR_SANITIZE "Build with address and undefined-behaviour sanitizers" OFF)
if(REAKTOR_SANITIZE)
    add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer -fno-sanitize-recover=all)
    add_link_options(-fsanitize=address,undefined)
endif()

foreach(kind IN ITEMS SHARED STATIC)
    string(TOLOWER "${kind}" suffix)
    set(target reaktor_state_${suffix})
    add_library(${target} ${kind} src/rstate.cpp)
    set_target_properties(${target} PROPERTIES
        OUTPUT_NAME reaktor_state
        CXX_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN ON
        POSITION_INDEPENDENT_CODE ON)
    target_include_directories(${target} PUBLIC include)
    target_compile_definitions(${target} PRIVATE RSTATE_BUILD)
    if(NOT MSVC)
        target_compile_options(${target} PRIVATE -Wall -Wextra -Wpedantic -Wshadow)
    endif()
endforeach()
target_compile_definitions(reaktor_state_static PUBLIC RSTATE_STATIC)
add_library(reaktor::state ALIAS reaktor_state_shared)

include(CTest)
if(BUILD_TESTING)
    set(tests ${CMAKE_CURRENT_SOURCE_DIR}/../../commonTest/cpp)

    add_executable(rstate_c11_test ${tests}/RstateCTest.c)
    target_link_libraries(rstate_c11_test PRIVATE reaktor_state_shared)
    add_test(NAME rstate_c11_abi COMMAND rstate_c11_test)

    add_executable(rstate_cpp_test ${tests}/RstateTest.cpp)
    target_link_libraries(rstate_cpp_test PRIVATE reaktor_state_shared)
    add_test(NAME rstate_cpp_kernel COMMAND rstate_cpp_test)

    add_executable(rstate_parity ${tests}/ParityCli.cpp)
    target_link_libraries(rstate_parity PRIVATE reaktor_state_static)
    add_test(NAME rstate_parity_vectors
             COMMAND rstate_parity --check ${CMAKE_CURRENT_SOURCE_DIR}/../../../parity/vectors.txt)
endif()
