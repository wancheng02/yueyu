
# For more information about using CMake with Android Studio, read the
# documentation: https://d.android.com/studio/projects/add-native-code.html

# Sets the minimum version of CMake required to build the native library.
cmake_minimum_required(VERSION 3.18.1)

project("kernelsu")

find_package(cxx REQUIRED CONFIG)
link_libraries(cxx::cxx)

add_library(kernelsu
        SHARED
        jni.cc
        ksu.cc
        )

# ksu.h includes "uapi/ksu.h" through a symlink to the repo's uapi/ directory. That
# symlink does not survive a Windows checkout (core.symlinks=false), so point the include
# path at the real directory instead: the repo root is the parent of uapi/.
target_include_directories(kernelsu PRIVATE . ${CMAKE_CURRENT_SOURCE_DIR}/../../../../../)

find_library(log-lib log)

target_link_libraries(kernelsu ${log-lib} dl)

add_library(adbroot SHARED adbroot.cc)
target_link_libraries(adbroot ${log-lib})
