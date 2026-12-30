cmake_minimum_required(VERSION 3.31.6)
# Standalone Android lab. Keep the app's JNI source and supply the pinned archive locally.
if(CMAKE_SOURCE_DIR STREQUAL CMAKE_BINARY_DIR)
    message(FATAL_ERROR "Choose a separate build directory for the offline lab")
endif()
set(LLAMA_ARCHIVE "" CACHE FILEPATH "Absolute path to the local llama.cpp source archive")
if(NOT IS_ABSOLUTE "${LLAMA_ARCHIVE}" OR LLAMA_ARCHIVE MATCHES "^//"
   OR NOT EXISTS "${LLAMA_ARCHIVE}" OR IS_DIRECTORY "${LLAMA_ARCHIVE}")
    message(FATAL_ERROR "Supply a local file with -DLLAMA_ARCHIVE=/absolute/path/to/archive.tar")
endif()
file(SHA256 "${LLAMA_ARCHIVE}" archive_hash)
if(NOT archive_hash STREQUAL "df90368465d96bc7c5403afca4bafc8055608ad4499406f3870e784705644c08")
    message(FATAL_ERROR "llama.cpp archive does not match the app's pinned source")
endif()

project(grove_offline_jni LANGUAGES C CXX)
if(NOT ANDROID OR NOT ANDROID_ABI MATCHES "^(x86_64|arm64-v8a)$" OR
   NOT ANDROID_PLATFORM_LEVEL MATCHES "^[0-9]+$" OR ANDROID_PLATFORM_LEVEL LESS 26)
    message(FATAL_ERROR "Use the Android NDK toolchain with x86_64 or arm64-v8a and API 26 or newer")
endif()
if(NOT ANDROID_STL STREQUAL "c++_static")
    message(FATAL_ERROR "Use -DANDROID_STL=c++_static for a self-contained JNI library")
endif()

get_filename_component(app_cpp "${CMAKE_CURRENT_SOURCE_DIR}/../../../../app/src/main/cpp" ABSOLUTE)
set(llama_src "${CMAKE_CURRENT_BINARY_DIR}/llama.cpp-50518b64c6f2191a116d2760042f106c4b3387d7")
file(ARCHIVE_EXTRACT INPUT "${LLAMA_ARCHIVE}" DESTINATION "${CMAKE_CURRENT_BINARY_DIR}")
set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_OBJECT_PATH_MAX 250)
add_compile_options("-ffile-prefix-map=${app_cpp}=signal-grove"
                    "-ffile-prefix-map=${CMAKE_CURRENT_BINARY_DIR}=signal-grove-build")

# Disable both Git discovery paths used by llama.cpp and ggml, including build metadata.
set(CMAKE_DISABLE_FIND_PACKAGE_Git ON)
set(FETCHCONTENT_FULLY_DISCONNECTED ON CACHE BOOL "" FORCE)
set(FETCHCONTENT_UPDATES_DISCONNECTED ON CACHE BOOL "" FORCE)
set(LLAMA_BUILD_COMMON ON CACHE BOOL "" FORCE)
set(GGML_CPU ON CACHE BOOL "" FORCE)
foreach(flag IN ITEMS
    GIT_EXE GIT_EXECUTABLE BUILD_SHARED_LIBS LLAMA_BUILD_TESTS LLAMA_BUILD_TOOLS
    LLAMA_BUILD_EXAMPLES LLAMA_BUILD_SERVER LLAMA_BUILD_APP LLAMA_BUILD_UI
    LLAMA_USE_PREBUILT_UI LLAMA_CONNECT LLAMA_BUILD_MTMD LLAMA_OPENSSL LLAMA_CURL
    LLAMA_SUBPROCESS LLAMA_LLGUIDANCE GGML_OPENMP GGML_OPENMP_FETCH GGML_CCACHE
    GGML_BACKEND_DL GGML_CUDA GGML_HIP GGML_METAL GGML_VULKAN GGML_SYCL GGML_OPENCL
    GGML_BLAS GGML_RPC GGML_NATIVE GGML_LLAMAFILE GGML_CPU_KLEIDIAI GGML_CPU_ALL_VARIANTS
    GGML_AVX GGML_AVX2 GGML_AVX_VNNI GGML_AVX512 GGML_AVX512_VBMI GGML_AVX512_VNNI
    GGML_AVX512_BF16 GGML_FMA GGML_F16C)
    set(${flag} OFF CACHE BOOL "" FORCE)
endforeach()
add_subdirectory("${llama_src}" llama.cpp)

add_library(signal_grove_llm SHARED "${app_cpp}/signal_grove_llm.cpp")

# Optional diagnostic only. Leave the normal JNI target, APK and helpers unchanged.
# Generate a separate translation unit, failing on drift at either experiment hook.
option(GROVE_FORMAT_TRIAL "Enable the standalone action format comparison" OFF)
if(GROVE_FORMAT_TRIAL)
    if(NOT ANDROID_ABI STREQUAL "x86_64" OR NOT ANDROID_PLATFORM_LEVEL EQUAL 26)
        message(FATAL_ERROR "Use the dedicated x86_64 API 26 emulator for the action format comparison")
    endif()
    set(engine "${app_cpp}/signal_grove_llm.cpp")
    set(schema "${CMAKE_CURRENT_SOURCE_DIR}/action.schema.json")
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS "${engine}" "${schema}")
    file(READ "${engine}" source)
    file(READ "${schema}" shape)
    set(inputs "auto input = signal_grove::local_chat_inputs(helper_ids);")
    set(budget "apply_local_chat_sampling(session, vocab, sampling, limit, env->GetArrayLength(helper_choices) != 0);")
    foreach(hook IN ITEMS inputs budget)
        string(FIND "${source}" "${${hook}}" first)
        string(FIND "${source}" "${${hook}}" last REVERSE)
        if(first LESS 0 OR NOT first EQUAL last)
            message(FATAL_ERROR "Check the structured trial hook ${hook}")
        endif()
    endforeach()
    string(REPLACE "${inputs}" "${inputs}
    if (!helper_ids.empty()) throw std::invalid_argument(\"unexpected choices\");
    input.json_schema = R\"shape(${shape})shape\";" source "${source}")
    string(REPLACE "${budget}" "apply_local_chat_sampling(session, vocab, sampling, limit, true);"
           source "${source}")
    set(variant "${CMAKE_CURRENT_BINARY_DIR}/structured.cpp")
    file(CONFIGURE OUTPUT "${variant}" CONTENT "${source}" @ONLY)
    add_library(signal_grove_structured SHARED EXCLUDE_FROM_ALL "${variant}")
    target_include_directories(signal_grove_structured PRIVATE "${app_cpp}")

    # Vocabularies and the grammar only. Never link example answers into the trial.
    add_executable(grove_format_check EXCLUDE_FROM_ALL format_check.cpp)
    target_include_directories(grove_format_check PRIVATE "${app_cpp}" "${llama_src}/common" "${llama_src}/src")
    target_link_libraries(grove_format_check PRIVATE llama-common llama android log)
endif()

foreach(engine_target IN ITEMS signal_grove_llm signal_grove_structured)
    if(TARGET "${engine_target}")
        target_include_directories(${engine_target} PRIVATE "${llama_src}/common")
        target_link_libraries(${engine_target} PRIVATE llama-common llama android log)
        target_compile_options(${engine_target} PRIVATE -Wall -Wextra -Werror=return-type)
        target_link_options(${engine_target} PRIVATE -Wl,-z,max-page-size=16384)
    endif()
endforeach()
