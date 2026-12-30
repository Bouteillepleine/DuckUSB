cmake_minimum_required(VERSION 3.28)
project(duckusb C CXX)

set(CMAKE_CXX_STANDARD 23)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

get_filename_component(REPO_ROOT "${CMAKE_CURRENT_SOURCE_DIR}/../../../.." ABSOLUTE)

set(LSPLANT_BUILD_SHARED OFF CACHE BOOL "" FORCE)
set(LSPLANT_STANDALONE OFF CACHE BOOL "" FORCE)
add_subdirectory(${REPO_ROOT}/external/LSPlant/lsplant/src/main/jni lsplant)

set(DOBBY_GENERATE_SHARED OFF CACHE BOOL "" FORCE)
set(BUILD_EXAMPLE OFF CACHE BOOL "" FORCE)
set(BUILD_TEST OFF CACHE BOOL "" FORCE)
set(DOBBY_DEBUG OFF CACHE BOOL "" FORCE)
set(Plugin.SymbolResolver ON CACHE BOOL "" FORCE)

# Dobby with our patches on a copy, so the submodule stays clean.
set(DOBBY_SRC ${CMAKE_BINARY_DIR}/dobby-src)
file(GLOB DOBBY_PATCHES CONFIGURE_DEPENDS ${REPO_ROOT}/../patches/dobby-*.patch)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${DOBBY_PATCHES})
if (NOT DOBBY_PATCHES)
    message(FATAL_ERROR "no Dobby patches found")
endif ()
find_program(PATCH_TOOL patch REQUIRED)
file(REMOVE_RECURSE ${DOBBY_SRC})
file(COPY ${REPO_ROOT}/external/Dobby/ DESTINATION ${DOBBY_SRC} PATTERN .git EXCLUDE)
foreach (p ${DOBBY_PATCHES})
    execute_process(COMMAND ${PATCH_TOOL} -p1 --fuzz=0 --batch --forward -i ${p}
            WORKING_DIRECTORY ${DOBBY_SRC} COMMAND_ERROR_IS_FATAL ANY)
endforeach ()
add_subdirectory(${DOBBY_SRC} dobby)

set(XZ_DIR ${REPO_ROOT}/external/xz-embedded)
add_library(xz STATIC
        ${XZ_DIR}/linux/lib/xz/xz_crc32.c
        ${XZ_DIR}/linux/lib/xz/xz_crc64.c
        ${XZ_DIR}/linux/lib/xz/xz_dec_stream.c
        ${XZ_DIR}/linux/lib/xz/xz_dec_lzma2.c
        ${XZ_DIR}/linux/lib/xz/xz_dec_bcj.c)
target_compile_definitions(xz PUBLIC XZ_USE_CRC64 XZ_DEC_ANY_CHECK XZ_DEC_ARM64 XZ_DEC_X86)
target_include_directories(xz PUBLIC ${XZ_DIR}/userspace ${XZ_DIR}/linux/include/linux)
target_compile_options(xz PRIVATE -Wno-everything)

add_library(duckusb SHARED
        lsplant_glue.cpp
        prop_hook.cpp
        elf_img.cpp)

target_include_directories(duckusb PRIVATE
        ${REPO_ROOT}/external/Dobby/include
        ${REPO_ROOT}/external/LSPlant/lsplant/src/main/jni/include)

target_compile_options(duckusb PRIVATE -Wall -fvisibility=hidden)
target_link_options(duckusb PRIVATE -Wl,--exclude-libs,ALL)

target_link_libraries(duckusb log lsplant_static dobby xz)
