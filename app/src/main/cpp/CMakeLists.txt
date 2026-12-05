# The Android native library: the upstream engine (portable pipeline + Vulkan
# backend + LibRaw), built by upstream's own engine/CMakeLists.txt, plus a thin
# JNI layer. SPK_UPSTREAM is a SpektraLab checkout plus patches/*.patch at the commit
# scripts/fetch-upstream.sh pins, with its build/deps already fetched.
cmake_minimum_required(VERSION 3.22.1)
project(spektralab_android LANGUAGES C CXX)

set(SPK_UPSTREAM "" CACHE PATH "SpektraLab source tree (the Windows_Linux branch)")
if(NOT EXISTS "${SPK_UPSTREAM}/engine/CMakeLists.txt")
    message(FATAL_ERROR "SPK_UPSTREAM='${SPK_UPSTREAM}' is not a SpektraLab checkout; run scripts/fetch-upstream.sh")
endif()

set(SPEKTRALAB_BUILD_NATIVE_RAW ON CACHE BOOL "" FORCE)
set(SPEKTRALAB_BUILD_HOST OFF CACHE BOOL "" FORCE)
set(SPEKTRALAB_BUILD_DESKTOP OFF CACHE BOOL "" FORCE)
set(SPEKTRALAB_BUILD_TEST_DLL OFF CACHE BOOL "" FORCE)
set(SPEKTRALAB_REQUIRE_VULKAN ON CACHE BOOL "" FORCE)
# LibRaw's demosaic and decoders run on OpenMP. libomp is linked into this .so
# (-static-openmp below), so no libomp.so ships; thread count and spin policy
# are set per decode in openRaw.
set(SPEKTRALAB_LIBRAW_OPENMP ON CACHE BOOL "" FORCE)
# FindOpenMP (in upstream's LibRaw.cmake) would name the toolchain's libomp.so
# by full path; point it at libomp.a beside it so nothing links the shared one.
execute_process(COMMAND "${CMAKE_CXX_COMPILER}" --target=${CMAKE_CXX_COMPILER_TARGET} -print-file-name=libomp.a
    OUTPUT_VARIABLE spk_libomp OUTPUT_STRIP_TRAILING_WHITESPACE)
if(NOT IS_ABSOLUTE "${spk_libomp}" OR NOT EXISTS "${spk_libomp}")
    if(ANDROID_ABI STREQUAL "x86_64")
        file(GLOB spk_libomp_candidates "${ANDROID_TOOLCHAIN_ROOT}/lib/clang/*/lib/linux/x86_64/libomp.a")
    else()
        file(GLOB spk_libomp_candidates "${ANDROID_TOOLCHAIN_ROOT}/lib/clang/*/lib/linux/aarch64/libomp.a")
    endif()
    list(GET spk_libomp_candidates 0 spk_libomp)
endif()
if(NOT spk_libomp OR NOT EXISTS "${spk_libomp}")
    message(FATAL_ERROR "LibRaw OpenMP needs the NDK's static libomp.a")
endif()
set(OpenMP_omp_LIBRARY "${spk_libomp}" CACHE FILEPATH "Static libomp from the NDK" FORCE)
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)

# Bit-reproducible native builds with zero host filesystem path leaks.
# -g0 overrides RelWithDebInfo's -g so Clang OpenMP (-fopenmp) emits
# ";unknown;unknown;0;0;;" in ident_t instead of unmapped host paths.
get_filename_component(spk_repo_root "${CMAKE_CURRENT_LIST_DIR}/../../../.." ABSOLUTE)
get_filename_component(spk_upstream_abs "${SPK_UPSTREAM}" ABSOLUTE)
set(spk_repro_flags
    "-g0"
    "-Wno-builtin-macro-redefined"
    "-D__DATE__=\"2026-01-01\""
    "-D__TIME__=\"00:00:00\"")
foreach(pair
    "${CMAKE_SOURCE_DIR}=/src"
    "${CMAKE_BINARY_DIR}=/build"
    "${spk_repo_root}=/repo"
    "${spk_upstream_abs}=/upstream")
    list(APPEND spk_repro_flags "-ffile-prefix-map=${pair}")
    if(pair MATCHES "^([A-Za-z]):(.*)$")
        string(TOUPPER "${CMAKE_MATCH_1}" drv_hi)
        string(TOLOWER "${CMAKE_MATCH_1}" drv_lo)
        list(APPEND spk_repro_flags "-ffile-prefix-map=${drv_hi}:${CMAKE_MATCH_2}")
        list(APPEND spk_repro_flags "-ffile-prefix-map=${drv_lo}:${CMAKE_MATCH_2}")
    endif()
endforeach()
list(REMOVE_DUPLICATES spk_repro_flags)
add_compile_options(${spk_repro_flags})

set(spk_deps "${SPK_UPSTREAM}/build/deps")
set(SPEKTRALAB_DEPS_DIR "${spk_deps}" CACHE PATH "" FORCE)

# LibRaw is built from a copy of the pinned 0.22.2 tree with patches/libraw/*.patch
# applied, in name order. The stamp covers the patches, so editing one re-copies.
set(spk_libraw_pristine "${spk_deps}/LibRaw-0.22.2")
set(spk_libraw "${CMAKE_BINARY_DIR}/LibRaw-0.22.2-spk")
file(GLOB spk_libraw_patches "${CMAKE_CURRENT_LIST_DIR}/../../../../patches/libraw/*.patch")
list(SORT spk_libraw_patches)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${spk_libraw_patches})
set(spk_libraw_stamp "crx-source-lf-v1\n")
foreach(p IN LISTS spk_libraw_patches)
    file(SHA256 "${p}" h)
    string(APPEND spk_libraw_stamp "${h}\n")
endforeach()
if(EXISTS "${spk_libraw}/.spk-patches")
    file(READ "${spk_libraw}/.spk-patches" spk_libraw_have)
else()
    set(spk_libraw_have "-")
endif()
if(NOT spk_libraw_have STREQUAL spk_libraw_stamp)
    find_program(SPK_PATCH patch REQUIRED)
    file(REMOVE_RECURSE "${spk_libraw}")
    file(MAKE_DIRECTORY "${spk_libraw}")
    file(COPY "${spk_libraw_pristine}/src" "${spk_libraw_pristine}/libraw" "${spk_libraw_pristine}/internal"
         "${spk_libraw_pristine}/LICENSE.LGPL" "${spk_libraw_pristine}/COPYRIGHT" DESTINATION "${spk_libraw}")
    # The pinned archive stores crx.cpp as CRLF. Normalise this copy before
    # applying its LF maintenance patch; the pristine dependency stays intact.
    file(READ "${spk_libraw}/src/decoders/crx.cpp" spk_crx)
    string(REPLACE "\r\n" "\n" spk_crx "${spk_crx}")
    file(WRITE "${spk_libraw}/src/decoders/crx.cpp" "${spk_crx}")
    foreach(p IN LISTS spk_libraw_patches)
        execute_process(COMMAND "${SPK_PATCH}" -p1 --fuzz=0 --forward --batch -i "${p}"
            WORKING_DIRECTORY "${spk_libraw}" RESULT_VARIABLE rc OUTPUT_VARIABLE out ERROR_VARIABLE out)
        if(NOT rc EQUAL 0)
            message(FATAL_ERROR "LibRaw patch ${p} does not apply:\n${out}")
        endif()
    endforeach()
    file(WRITE "${spk_libraw}/.spk-patches" "${spk_libraw_stamp}")
endif()
set(SPEKTRALAB_LIBRAW_SOURCE "${spk_libraw}" CACHE PATH "" FORCE)
set(SPEKTRALAB_VULKAN_HEADERS "${spk_deps}/Vulkan-Headers/include" CACHE PATH "" FORCE)

add_subdirectory("${SPK_UPSTREAM}/engine" engine)

# Ceilings for the hardening patches (patches/libraw/001x), the values
# thetechgeekko/Spektrafilm-android ships on Android: an embedded ICC profile,
# everything identify() allocates for metadata, and DNG tile streams.
target_compile_definitions(spk_libraw PUBLIC
    USE_ZLIB
    LIBRAW_MAX_PROFILE_SIZE_MB=16
    LIBRAW_MAX_METADATA_ALLOC_SIZE_MB=16
    LIBRAW_MAX_TILE_STREAM_COUNT=131072)
# Linking z into JNI alone does not compile LibRaw's Deflate DNG decoder.
# Keep the dependency on the archive so every consumer gets the required link.
target_link_libraries(spk_libraw PUBLIC z)

# white_balance.cpp is upstream's desktop-host Temperature/Tint (Robertson
# isotherms, LibRaw's camera matrix), with the RAW adaptation patches applied.
# Upstream's output transform arithmetic (engine/host/output.cpp: the transfer
# functions and the CAM16-UCS gamut compression), taken verbatim from the pinned
# tree at configure time so the phone converts exactly as the desktop does.
# Markers, not line numbers: a reshuffled upstream file fails here, loudly.
file(READ "${SPK_UPSTREAM}/engine/host/output.cpp" spk_output_src)
function(spk_slice out src from to)
    string(FIND "${${src}}" "${from}" a)
    string(FIND "${${src}}" "${to}" b)
    if(a EQUAL -1 OR b EQUAL -1 OR NOT b GREATER a)
        message(FATAL_ERROR "upstream ${src} changed: cannot find '${from}' .. '${to}'")
    endif()
    math(EXPR n "${b} - ${a}")
    string(SUBSTRING "${${src}}" ${a} ${n} s)
    set(${out} "${s}" PARENT_SCOPE)
endfunction()
spk_slice(spk_cctf spk_output_src "static inline float spow" "bool OutputTransform::fetch")
spk_slice(spk_cam16 spk_output_src "static inline void cam16ucs_into" "template <typename F>")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/generated/upstream_output_math.inc"
    "// Generated from upstream/engine/host/output.cpp. Do not edit.
${spk_cctf}
${spk_cam16}
")
# The host's input side (engine/host/image_io.*): the colour spaces and curves
# a display-encoded photo is decoded with before the engine sees it.
file(READ "${SPK_UPSTREAM}/engine/host/image_io.hpp" spk_io_hpp)
file(READ "${SPK_UPSTREAM}/engine/host/image_io.cpp" spk_io_cpp)
spk_slice(spk_rgb_space spk_io_hpp "struct Trc {" "bool parse_icc(")
spk_slice(spk_spaces spk_io_cpp "double Trc::decode" "static uint32_t be32")
file(WRITE "${CMAKE_CURRENT_BINARY_DIR}/generated/upstream_input_math.inc"
    "// Generated from upstream/engine/host/image_io.{hpp,cpp}. Do not edit.
${spk_rgb_space}
${spk_spaces}
")

# libjpeg-turbo for 极致渲染's 4:4:4 JPEG (jpeg444.cpp), fetched and checked by
# scripts/fetch-upstream.sh. Its CMake does not support add_subdirectory (as
# upstream's engine/cmake/Codecs.cmake notes), so it is built on its own with
# the same NDK toolchain and linked statically. arm64 SIMD is NEON intrinsics:
# no NASM.
include(ExternalProject)
set(spk_jpeg_src "${spk_deps}/libjpeg-turbo-3.2.0")
if(NOT EXISTS "${spk_jpeg_src}/CMakeLists.txt")
    message(FATAL_ERROR "libjpeg-turbo 3.2.0 missing from ${spk_deps}; run scripts/fetch-upstream.sh")
endif()
set(spk_jpeg_prefix "${CMAKE_CURRENT_BINARY_DIR}/jpeg-install")
set(spk_jpeg_lib "${spk_jpeg_prefix}/lib/libjpeg.a")
file(MAKE_DIRECTORY "${spk_jpeg_prefix}/include")
file(TO_CMAKE_PATH "${CMAKE_TOOLCHAIN_FILE}" spk_toolchain_cm)
file(TO_CMAKE_PATH "${CMAKE_MAKE_PROGRAM}" spk_make_cm)
file(TO_CMAKE_PATH "${spk_jpeg_src}" spk_jpeg_src_cm)
file(TO_CMAKE_PATH "${spk_jpeg_prefix}" spk_jpeg_prefix_cm)
ExternalProject_Add(spk_jpeg_build SOURCE_DIR "${spk_jpeg_src_cm}"
    DOWNLOAD_COMMAND "" UPDATE_COMMAND ""
    CMAKE_ARGS -DCMAKE_TOOLCHAIN_FILE=${spk_toolchain_cm} -DANDROID_ABI=${ANDROID_ABI}
        -DANDROID_PLATFORM=${ANDROID_PLATFORM} -DCMAKE_BUILD_TYPE=Release
        -DCMAKE_MAKE_PROGRAM=${spk_make_cm}
        -DCMAKE_INSTALL_PREFIX=${spk_jpeg_prefix_cm} -DCMAKE_INSTALL_LIBDIR=lib
        -DCMAKE_POSITION_INDEPENDENT_CODE=ON
        "-DCMAKE_C_FLAGS=-ffile-prefix-map=${spk_jpeg_src_cm}=/deps/libjpeg-turbo -ffile-prefix-map=${spk_jpeg_prefix_cm}=/build/jpeg"
        -DENABLE_SHARED=OFF -DENABLE_STATIC=ON -DWITH_TURBOJPEG=OFF
        -DWITH_TOOLS=OFF -DWITH_TESTS=OFF -DWITH_SIMD=ON
    BUILD_BYPRODUCTS "${spk_jpeg_lib}" LOG_CONFIGURE ON LOG_BUILD ON LOG_INSTALL ON)
add_library(spk_jpeg STATIC IMPORTED)
set_target_properties(spk_jpeg PROPERTIES IMPORTED_LOCATION "${spk_jpeg_lib}"
    INTERFACE_INCLUDE_DIRECTORIES "${spk_jpeg_prefix}/include")
add_dependencies(spk_jpeg spk_jpeg_build)

add_library(spektralab_jni SHARED spektralab_jni.cpp tiff16.cpp storage_probe.cpp jpeg444.cpp resize.cpp layer2.cpp output_transform.cpp raw_development.cpp input_transform.cpp tiled_render.cpp
    "${SPK_UPSTREAM}/engine/host/white_balance.cpp")
target_compile_features(spektralab_jni PRIVATE cxx_std_20)
target_include_directories(spektralab_jni PRIVATE
    "${SPK_UPSTREAM}/engine/include"
    "${SPK_UPSTREAM}/engine/src"
    "${SPK_UPSTREAM}/engine/host"
    "${CMAKE_CURRENT_BINARY_DIR}/generated")
target_link_libraries(spektralab_jni PRIVATE
    spektralab_engine spk_image_io spk_libraw spk_volk spk_jpeg android log jnigraphics z)
# 16 KB page alignment, required by newer Android releases for native code.
target_link_options(spektralab_jni PRIVATE "-Wl,-z,max-page-size=16384")
# The NDK links libomp.so by default; this links libomp.a into the library.
target_link_options(spektralab_jni PRIVATE -fopenmp -static-openmp)
# Export only the JNI entry points (jni_exports.map). With nothing else
# exported, --gc-sections (the NDK default) drops unreferenced libc++ and
# LibRaw code, and --icf=safe folds identical functions whose address is never taken. Neither changes any
# instruction a kept function runs, so output is byte-identical.
set_property(TARGET spektralab_jni APPEND PROPERTY LINK_DEPENDS "${CMAKE_CURRENT_LIST_DIR}/jni_exports.map")
target_link_options(spektralab_jni PRIVATE
    "-Wl,--version-script=${CMAKE_CURRENT_LIST_DIR}/jni_exports.map" "-Wl,--gc-sections" "-Wl,--icf=safe")
