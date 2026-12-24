cmake_minimum_required(VERSION 3.22)
project(ReaktorStructHostTests LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(REAKTOR_STRUCT_ASAN "Build with AddressSanitizer + UndefinedBehaviorSanitizer" OFF)

set(RS_MAIN_CPP "${CMAKE_CURRENT_SOURCE_DIR}/../../commonMain/cpp")

set(RS_LIB_SOURCES
    "${RS_MAIN_CPP}/crypto/Sha256.cpp"
    "${RS_MAIN_CPP}/crypto/Utf8.cpp"
    "${RS_MAIN_CPP}/schema/Layout.cpp"
    "${RS_MAIN_CPP}/schema/CanonicalDescription.cpp"
    "${RS_MAIN_CPP}/wire/BlockBuilder.cpp"
    "${RS_MAIN_CPP}/wire/Verifier.cpp"
    "${RS_MAIN_CPP}/wire/Compactor.cpp"
    "${RS_MAIN_CPP}/evolution/SchemaBinder.cpp"
    "${RS_MAIN_CPP}/delta/DeltaPatch.cpp"
    "${RS_MAIN_CPP}/simd/SimdKernels.cpp"
    "${RS_MAIN_CPP}/abi/SharedBlock.cpp"
    "${RS_MAIN_CPP}/abi/CApi.cpp"
)

add_library(reaktor_struct STATIC ${RS_LIB_SOURCES})
target_include_directories(reaktor_struct PUBLIC "${RS_MAIN_CPP}/include")
target_compile_options(reaktor_struct PRIVATE -Wall -Wextra -Wpedantic)

if(REAKTOR_STRUCT_ASAN)
    target_compile_options(reaktor_struct PUBLIC -fsanitize=address,undefined -fno-omit-frame-pointer -g)
    target_link_options(reaktor_struct PUBLIC -fsanitize=address,undefined)
endif()

add_executable(rs_parity_cli "${CMAKE_CURRENT_SOURCE_DIR}/ParityCli.cpp")
target_link_libraries(rs_parity_cli PRIVATE reaktor_struct)

add_executable(test_reaktor_struct "${CMAKE_CURRENT_SOURCE_DIR}/ReaktorStructTest.cpp")
target_link_libraries(test_reaktor_struct PRIVATE reaktor_struct)

include(CheckCXXCompilerFlag)
check_cxx_compiler_flag("-std=c++26 -freflection" REAKTOR_HAS_CXX26_REFLECTION)
if(REAKTOR_HAS_CXX26_REFLECTION)
    set(RF_MAIN_CPP "${CMAKE_CURRENT_SOURCE_DIR}/../../../../reaktor-ffi/src/commonMain/cpp")
    add_executable(test_reaktor_cpp26_reflect
        "${CMAKE_CURRENT_SOURCE_DIR}/ReflectAndDynamicTest.cpp"
        "${RF_MAIN_CPP}/rffi/RffiRegistry.cpp"
        "${RF_MAIN_CPP}/rffi/RffiShmRing.cpp"
        "${RF_MAIN_CPP}/rffi/RffiNetTransport.cpp"
    )
    target_link_libraries(test_reaktor_cpp26_reflect PRIVATE reaktor_struct)
    target_include_directories(test_reaktor_cpp26_reflect PRIVATE "${RF_MAIN_CPP}/include" "${RF_MAIN_CPP}")
    target_compile_options(test_reaktor_cpp26_reflect PRIVATE -std=c++26 -freflection)
endif()
