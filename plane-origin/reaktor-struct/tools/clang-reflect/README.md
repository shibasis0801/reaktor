# Clang AST Reflection Fallback (Temporary Pre-P2996 Bridge)

This directory contains the zero-macro Clang AST reflection fallback for toolchains that do not yet
ship C++26 P2996 static reflection (`<meta>`), specifically **Apple Clang** (Xcode / iOS / macOS) and
**Android NDK Clang**.

## How it works
1. Users write **plain C++20/23 structs and templates with ZERO macros**.
2. `reaktor_clang_reflect.py` invokes the toolchain's own Clang frontend (`clang++ -Xclang -ast-dump=json -fsyntax-only`)
   and emits `reaktor::struct_v4::fallback::reflect_traits<T>` specializations guarded by `#if !REAKTOR_HAS_P2996_REFLECTION`.
3. `reaktor_struct/reflect.hpp` automatically activates `reflect_fallback.hpp` when `!REAKTOR_HAS_P2996_REFLECTION`,
   providing the identical `rs::encode<T>`, `rs::decode<T>`, and `rs::fingerprint_of<T>` API with bit-identical
   64-bit SHA-256 fingerprints to GCC 16 P2996, Kotlin K2, TypeScript, Python, Go, and C#.

## Removal Plan
Once Apple Clang and Android NDK ship P2996 (`__cpp_impl_reflection >= 202506L`), delete:
- `tools/clang-reflect/`
- `include/reaktor_struct/reflect_fallback.hpp`
- The 3-line `#if !REAKTOR_HAS_P2996_REFLECTION` include at the bottom of `include/reaktor_struct/reflect.hpp`.
