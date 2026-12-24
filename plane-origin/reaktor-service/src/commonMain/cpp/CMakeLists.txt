cmake_minimum_required(VERSION 3.20)
project(reaktor_service LANGUAGES C CXX)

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
    set(target reaktor_service_${suffix})
    add_library(${target} ${kind} src/rservice.cpp)
    set_target_properties(${target} PROPERTIES
        OUTPUT_NAME reaktor_service
        CXX_VISIBILITY_PRESET hidden
        VISIBILITY_INLINES_HIDDEN ON
        POSITION_INDEPENDENT_CODE ON)
    target_include_directories(${target} PUBLIC include)
    target_compile_definitions(${target} PRIVATE RSERVICE_BUILD)
    if(NOT MSVC)
        target_compile_options(${target} PRIVATE -Wall -Wextra -Wpedantic -Wshadow)
    endif()
endforeach()
target_compile_definitions(reaktor_service_static PUBLIC RSERVICE_STATIC)
add_library(reaktor::service ALIAS reaktor_service_shared)

include(CTest)
if(BUILD_TESTING)
    set(tests ${CMAKE_CURRENT_SOURCE_DIR}/../../commonTest/cpp)

    add_executable(rservice_c11_test ${tests}/RserviceCTest.c)
    target_link_libraries(rservice_c11_test PRIVATE reaktor_service_shared)
    add_test(NAME rservice_c11_abi COMMAND rservice_c11_test)

    add_executable(rservice_cpp_test ${tests}/RserviceTest.cpp)
    target_link_libraries(rservice_cpp_test PRIVATE reaktor_service_shared)
    add_test(NAME rservice_cpp_kernel COMMAND rservice_cpp_test)

    add_executable(rservice_parity ${tests}/ParityCli.cpp)
    target_link_libraries(rservice_parity PRIVATE reaktor_service_static)
    add_test(NAME rservice_parity_vectors
             COMMAND rservice_parity --check ${CMAKE_CURRENT_SOURCE_DIR}/../../../parity/vectors.txt)
endif()
