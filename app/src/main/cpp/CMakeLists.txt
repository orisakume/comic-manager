cmake_minimum_required(VERSION 3.22)
project(panelshelf LANGUAGES C CXX)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
include(FetchContent)
get_filename_component(DEPS "${CMAKE_CURRENT_LIST_DIR}/../../../../third_party" ABSOLUTE)

foreach(tool XZDEC LZMADEC LZMAINFO XZ SCRIPTS)
    set(XZ_TOOL_${tool} OFF CACHE BOOL "" FORCE)
endforeach()
set(BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(XZ_NLS OFF CACHE BOOL "" FORCE)
FetchContent_Declare(xz URL "${DEPS}/xz-5.8.4.tar.gz"
    URL_HASH SHA256=b6b34c52e672e810d339db14e0c10b5b6f5f67a30d8d05cdac5d8cb4d82f78d5)
FetchContent_MakeAvailable(xz)

foreach(feature OPENSSL LIBB2 LZ4 LZMA ZSTD BZip2 LIBXML2 EXPAT PCREPOSIX PCRE2POSIX LIBGCC TAR CPIO CAT UNZIP XATTR ACL ICONV TEST INSTALL WERROR)
    set(ENABLE_${feature} OFF CACHE BOOL "" FORCE)
endforeach()
FetchContent_Declare(libarchive URL "${DEPS}/libarchive-3.8.11.tar.gz"
    URL_HASH SHA256=6e9560b2e0659ff688c5efb7717a68bb06b28ef65a69addcd6c424eaf9c319b1)
FetchContent_MakeAvailable(libarchive)
target_compile_definitions(archive_static PRIVATE HAVE_LIBLZMA=1 HAVE_LZMA_H=1)
target_include_directories(archive_static PRIVATE "${xz_SOURCE_DIR}/src/liblzma/api")
target_link_libraries(archive_static liblzma)

foreach(feature tools tests contrib docs install)
    set(tiff-${feature} OFF CACHE BOOL "" FORCE)
endforeach()
set(cxx OFF CACHE BOOL "" FORCE)
FetchContent_Declare(tiff URL "${DEPS}/tiff-4.7.2.tar.gz"
    URL_HASH SHA256=672bd7d10aee4606171afb864f3570b83340f6a33e2c186dc0512f7145ffdf6a)
FetchContent_MakeAvailable(tiff)

add_library(panelshelf SHARED comic.cpp)
target_compile_features(panelshelf PRIVATE cxx_std_17)
target_link_libraries(panelshelf PRIVATE archive_static tiff jnigraphics)