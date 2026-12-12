cmake_minimum_required(VERSION 3.22)
project(lampcord_capture LANGUAGES C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
set(CMAKE_CXX_VISIBILITY_PRESET hidden)
set(CMAKE_VISIBILITY_INLINES_HIDDEN ON)

find_package(JNI REQUIRED)
find_package(PkgConfig REQUIRED)
pkg_check_modules(PIPEWIRE REQUIRED IMPORTED_TARGET libpipewire-0.3)
pkg_check_modules(GIO REQUIRED IMPORTED_TARGET gio-2.0 gio-unix-2.0)
pkg_check_modules(X264 REQUIRED IMPORTED_TARGET x264)

add_library(lampcord_capture SHARED capture.cpp)
target_include_directories(lampcord_capture PRIVATE ${JNI_INCLUDE_DIRS})
target_link_libraries(lampcord_capture PRIVATE
    ${JNI_LIBRARIES}
    PkgConfig::PIPEWIRE
    PkgConfig::GIO
    PkgConfig::X264
    pthread
)

target_compile_options(lampcord_capture PRIVATE -Wall -Wextra -Wpedantic)
set_target_properties(lampcord_capture PROPERTIES
    LIBRARY_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/out"
    RUNTIME_OUTPUT_DIRECTORY "${CMAKE_CURRENT_BINARY_DIR}/out")
foreach(config Release Debug RelWithDebInfo MinSizeRel)
    string(TOUPPER "${config}" upper)
    set_target_properties(lampcord_capture PROPERTIES
        LIBRARY_OUTPUT_DIRECTORY_${upper} "${CMAKE_CURRENT_BINARY_DIR}/out"
        RUNTIME_OUTPUT_DIRECTORY_${upper} "${CMAKE_CURRENT_BINARY_DIR}/out")
endforeach()
