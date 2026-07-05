cmake_minimum_required(VERSION 3.22.1)
project("ocr_native")

set(CMAKE_CXX_STANDARD 17)

include_directories(${CMAKE_SOURCE_DIR}/paddle/include)
include_directories(${CMAKE_SOURCE_DIR}/ocr)

set(OpenCV_DIR "${CMAKE_SOURCE_DIR}/../../../../OpenCV/sdk/native/jni")
find_package(OpenCV REQUIRED)

find_library(log-lib log)
find_library(jnigraphics-lib jnigraphics)

# ── 本地 LLM (llama.cpp) — 必须在 OCR 优化 flags 之前构建 ──
set(LLAMA_CPP_DIR "${CMAKE_SOURCE_DIR}/llama.cpp")
if(EXISTS "${LLAMA_CPP_DIR}/CMakeLists.txt")
    message(STATUS "Building LlmNative with llama.cpp")

    set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_CURL OFF CACHE BOOL "" FORCE)
    set(GGML_OPENMP ON CACHE BOOL "" FORCE)

    add_subdirectory(${LLAMA_CPP_DIR} llama.cpp_build EXCLUDE_FROM_ALL)

    add_library(LlmNative SHARED llm/llm_native.cpp)
    target_include_directories(LlmNative PRIVATE ${LLAMA_CPP_DIR}/include)
    target_compile_options(LlmNative PRIVATE
        -O3
        -march=armv8-a+fp+simd
    )
    target_link_libraries(LlmNative llama ${log-lib})
else()
    message(WARNING "llama.cpp not found at ${LLAMA_CPP_DIR}. Run: bash scripts/setup_llama.sh")
endif()

# ── OCR Native (PaddleLite) ──
aux_source_directory(ocr OCR_SOURCES)
add_library(Native SHARED ${OCR_SOURCES})

add_library(paddle_api_light STATIC IMPORTED)
set_target_properties(paddle_api_light PROPERTIES
    IMPORTED_LOCATION "${CMAKE_SOURCE_DIR}/paddle/lib/libpaddle_api_light_bundled.a")

target_compile_options(Native PRIVATE
    -ffast-math -Ofast -Os -fopenmp
    -fvisibility=hidden -fvisibility-inlines-hidden
    -fdata-sections -ffunction-sections
)
target_link_options(Native PRIVATE
    -Wl,--gc-sections -Wl,-z,nocopyreloc -fopenmp -static-openmp
)

target_link_libraries(Native
    ${OpenCV_LIBS}
    -Wl,--whole-archive
    paddle_api_light
    -Wl,--no-whole-archive
    ${jnigraphics-lib}
    ${log-lib}
    atomic
)
