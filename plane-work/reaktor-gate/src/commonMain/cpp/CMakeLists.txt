cmake_minimum_required(VERSION 3.20)
project(reaktor_gate LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)
set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(RGATE_SANITIZE "Enable address and undefined-behavior sanitizers" OFF)
if(RGATE_SANITIZE)
    add_compile_options(-fsanitize=address,undefined -fno-omit-frame-pointer)
    add_link_options(-fsanitize=address,undefined)
endif()

add_library(rgate SHARED src/rgate.cpp)
target_include_directories(rgate PUBLIC include)
target_compile_options(rgate PRIVATE -Wall -Wextra -Wpedantic)

include(CTest)
if(BUILD_TESTING)
    add_executable(rgate_c11_test ../../commonTest/cpp/GateCTest.c)
    target_link_libraries(rgate_c11_test PRIVATE rgate)
    add_test(NAME rgate_c11_abi COMMAND rgate_c11_test)

    add_executable(rgate_cpp_test ../../commonTest/cpp/GateTest.cpp)
    target_link_libraries(rgate_cpp_test PRIVATE rgate)
    add_test(NAME rgate_cpp_policy COMMAND rgate_cpp_test)

    add_executable(rgate_parity ../../commonTest/cpp/ParityCli.cpp)
    target_link_libraries(rgate_parity PRIVATE rgate)
endif()
