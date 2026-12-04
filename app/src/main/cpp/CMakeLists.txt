cmake_minimum_required(VERSION 3.22)
project(fridge_voice LANGUAGES C CXX)

include(FetchContent)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
# The distributed APK uses the debug variant with a stable signer.
set(CMAKE_C_FLAGS_DEBUG "${CMAKE_C_FLAGS_DEBUG} -O2")
set(CMAKE_CXX_FLAGS_DEBUG "${CMAKE_CXX_FLAGS_DEBUG} -O2")
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(GGML_NATIVE OFF)
set(GGML_OPENMP OFF)
set(GGML_CPU_REPACK OFF)
# Use the Android ABI baseline so older phones can load the same APK.
foreach(feature AVX AVX2 FMA F16C BMI2 SSE42)
    set(GGML_${feature} OFF)
endforeach()
set(WHISPER_BUILD_TESTS OFF)
set(WHISPER_BUILD_EXAMPLES OFF)
set(WHISPER_BUILD_SERVER OFF)
FetchContent_Declare(whisper_src
    URL https://codeload.github.com/ggml-org/whisper.cpp/tar.gz/4979e04f5dcaccb36057e059bbaed8a2f5288315
    URL_HASH SHA256=ec8e33f4c838ed459ad0a23da255c0262f150a6f54839a17e504ddf1495305d5)
FetchContent_MakeAvailable(whisper_src)

add_library(fridge_voice SHARED fridge_voice.cpp)
target_compile_features(fridge_voice PRIVATE cxx_std_17)
target_link_libraries(fridge_voice PRIVATE whisper android log)
