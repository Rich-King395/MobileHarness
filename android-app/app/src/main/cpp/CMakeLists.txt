cmake_minimum_required(VERSION 3.22.1)
project(mobileharness_png LANGUAGES C CXX)

# Both Android build types use the same optimized candidate. The system PNG
# baseline remains the actual platform encoder, not a deliberately slower copy.
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
add_compile_options(-O2 -fvisibility=hidden)

set(ZLIB_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/zlib")
set(PNG_SOURCE "${CMAKE_CURRENT_SOURCE_DIR}/vendor/libpng")
if(NOT EXISTS "${ZLIB_SOURCE}/zlib.h" OR NOT EXISTS "${PNG_SOURCE}/png.h")
    message(FATAL_ERROR "Pinned PNG/zlib sources are missing")
endif()

# Explicit static source lists avoid accidentally finding an Android private
# libpng or a different host/system zlib. No gz/file-I/O helpers are needed.
add_library(mobileharness_zlib STATIC
    "${ZLIB_SOURCE}/adler32.c" "${ZLIB_SOURCE}/compress.c"
    "${ZLIB_SOURCE}/crc32.c" "${ZLIB_SOURCE}/deflate.c"
    "${ZLIB_SOURCE}/infback.c" "${ZLIB_SOURCE}/inffast.c"
    "${ZLIB_SOURCE}/inflate.c" "${ZLIB_SOURCE}/inftrees.c"
    "${ZLIB_SOURCE}/trees.c" "${ZLIB_SOURCE}/uncompr.c"
    "${ZLIB_SOURCE}/zutil.c")
target_include_directories(mobileharness_zlib PUBLIC "${ZLIB_SOURCE}")

configure_file("${PNG_SOURCE}/scripts/pnglibconf.h.prebuilt"
    "${CMAKE_CURRENT_BINARY_DIR}/pnglibconf.h" COPYONLY)
add_library(mobileharness_libpng STATIC
    "${PNG_SOURCE}/png.c" "${PNG_SOURCE}/pngerror.c"
    "${PNG_SOURCE}/pngget.c" "${PNG_SOURCE}/pngmem.c"
    "${PNG_SOURCE}/pngpread.c" "${PNG_SOURCE}/pngread.c"
    "${PNG_SOURCE}/pngrio.c" "${PNG_SOURCE}/pngrtran.c"
    "${PNG_SOURCE}/pngrutil.c" "${PNG_SOURCE}/pngset.c"
    "${PNG_SOURCE}/pngtrans.c" "${PNG_SOURCE}/pngwio.c"
    "${PNG_SOURCE}/pngwrite.c" "${PNG_SOURCE}/pngwtran.c"
    "${PNG_SOURCE}/pngwutil.c")
target_include_directories(mobileharness_libpng PUBLIC
    "${CMAKE_CURRENT_BINARY_DIR}" "${PNG_SOURCE}")
target_compile_definitions(mobileharness_libpng PRIVATE PNG_ARM_NEON_OPT=0
    PNG_INTEL_SSE_OPT=0 PNG_POWERPC_VSX_OPT=0 PNG_MIPS_MSA_OPT=0
    PNG_LOONGARCH_LSX_OPT=0)
target_link_libraries(mobileharness_libpng PUBLIC mobileharness_zlib)

add_library(mobileharness_png SHARED fast_png_encoder.cpp)
target_compile_features(mobileharness_png PRIVATE cxx_std_17)
target_compile_options(mobileharness_png PRIVATE -Wall -Wextra -Werror
    -fvisibility=hidden -fno-exceptions -fno-rtti)
target_link_libraries(mobileharness_png PRIVATE
    mobileharness_libpng jnigraphics)
# Compatible segment alignment for Android devices using either 4 or 16 KiB pages.
target_link_options(mobileharness_png PRIVATE "-Wl,-z,max-page-size=16384" "-Wl,--exclude-libs,ALL")
