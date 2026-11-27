cmake_minimum_required(VERSION 3.22.1)
project(neto_archive C)

include(FetchContent)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_C_VISIBILITY_PRESET hidden)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
if(POLICY CMP0135)
    cmake_policy(SET CMP0135 NEW)
endif()

set(BUILD_TESTING OFF)
set(XZ_NLS OFF)
set(XZ_DOC OFF)
set(XZ_TOOL_XZ OFF)
set(XZ_TOOL_XZDEC OFF)
set(XZ_TOOL_LZMADEC OFF)
set(XZ_TOOL_LZMAINFO OFF)
set(XZ_TOOL_SCRIPTS OFF)
FetchContent_Declare(xz
    URL https://codeload.github.com/tukaani-project/xz/tar.gz/refs/tags/v5.8.4
)
FetchContent_MakeAvailable(xz)

foreach(feature IN ITEMS WERROR TEST TAR CPIO CAT UNZIP INSTALL XATTR ACL
        OPENSSL MD LIBB2 NETTLE MBEDTLS CNG LZ4 LZO LZMA ZSTD BZip2
        LIBXML2 BSDXML EXPAT WIN32_XMLLITE PCREPOSIX PCRE2POSIX)
    set(ENABLE_${feature} OFF)
endforeach()
FetchContent_Declare(libarchive
    URL https://codeload.github.com/libarchive/libarchive/tar.gz/refs/tags/v3.8.11
)
FetchContent_MakeAvailable(libarchive)

# libarchive ищет установленный liblzma. Используем цель из той же сборки.
target_compile_definitions(archive_static PRIVATE HAVE_LZMA_H=1 HAVE_LIBLZMA=1)
target_include_directories(archive_static PRIVATE "${xz_SOURCE_DIR}/src/liblzma/api")
target_link_libraries(archive_static liblzma)

add_library(neto_archive SHARED neto_archive.c)
target_include_directories(neto_archive PRIVATE "${xz_SOURCE_DIR}/src/liblzma/api")
target_link_libraries(neto_archive PRIVATE archive_static liblzma)
target_link_options(neto_archive PRIVATE "-Wl,--wrap=lzma_raw_decoder")

set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(BUILD_CLI OFF CACHE BOOL "" FORCE)
set(USE_HTTPS OFF CACHE STRING "" FORCE)
set(USE_SSH OFF CACHE STRING "" FORCE)
set(USE_NTLMCLIENT OFF)
FetchContent_Declare(git2
    URL https://codeload.github.com/libgit2/libgit2/tar.gz/refs/tags/v1.9.7
)
FetchContent_MakeAvailable(git2)
include(cmake/libgit2-shallow.cmake)

add_library(neto_git SHARED neto_git.c)
target_include_directories(neto_git PRIVATE "${git2_SOURCE_DIR}/include")
target_link_libraries(neto_git PRIVATE libgit2package)
target_link_options(neto_git PRIVATE "-Wl,--exclude-libs,ALL")

if(ANDROID)
    foreach(target IN ITEMS neto_archive neto_git)
        target_link_options(${target} PRIVATE
            "-Wl,-z,max-page-size=16384"
            "-Wl,-z,common-page-size=16384"
        )
    endforeach()
else()
    find_package(JNI REQUIRED)
    target_include_directories(neto_archive PRIVATE ${JNI_INCLUDE_DIRS})
    target_include_directories(neto_git PRIVATE ${JNI_INCLUDE_DIRS})
endif()
