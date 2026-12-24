cmake_minimum_required(VERSION 3.20)
project(reaktor_auth LANGUAGES C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_C_STANDARD_REQUIRED ON)
set(CMAKE_C_EXTENSIONS OFF)
set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(RAUTH_SANITIZE "Enable AddressSanitizer and UndefinedBehaviorSanitizer" OFF)
if(RAUTH_SANITIZE)
    add_compile_options(-fsanitize=address,undefined -fno-sanitize-recover=all -fno-omit-frame-pointer)
    add_link_options(-fsanitize=address,undefined)
endif()

add_library(reaktor_auth SHARED src/rauth.cpp src/sha256.cpp)
target_include_directories(reaktor_auth PUBLIC include)
target_compile_options(reaktor_auth PRIVATE -Wall -Wextra -Wpedantic)

include(CTest)
if(BUILD_TESTING)
    add_executable(rauth_cpp_test ../../commonTest/cpp/RauthTest.cpp)
    target_link_libraries(rauth_cpp_test PRIVATE reaktor_auth)
    target_compile_options(rauth_cpp_test PRIVATE -UNDEBUG)
    add_test(NAME rauth_cpp_traps COMMAND rauth_cpp_test)

    add_executable(rauth_c11_test ../../commonTest/cpp/RauthCTest.c)
    target_link_libraries(rauth_c11_test PRIVATE reaktor_auth)
    add_test(NAME rauth_c11_abi COMMAND rauth_c11_test)

    add_executable(rauth_parity ../../commonTest/cpp/ParityCli.cpp)
    target_link_libraries(rauth_parity PRIVATE reaktor_auth)
endif()
