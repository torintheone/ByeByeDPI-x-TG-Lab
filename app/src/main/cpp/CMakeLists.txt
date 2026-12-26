cmake_minimum_required(VERSION 3.22.1)

project(byedpi_native)

# The engine is compiled from a patched copy, the submodule is not changed.
set(BYE_DPI_DIR ${CMAKE_CURRENT_BINARY_DIR}/engine)
file(GLOB BYE_DPI_INPUTS ${CMAKE_CURRENT_LIST_DIR}/byedpi/*.c ${CMAKE_CURRENT_LIST_DIR}/byedpi/*.h ${CMAKE_CURRENT_LIST_DIR}/patches/*.patch)
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${BYE_DPI_INPUTS})
execute_process(
    COMMAND bash ${CMAKE_CURRENT_LIST_DIR}/../../../../scripts/patch-engine.sh ${BYE_DPI_DIR}
    RESULT_VARIABLE PATCH_RESULT)
if (NOT PATCH_RESULT EQUAL 0)
    message(FATAL_ERROR "The patches do not fit the bundled ByeDPI")
endif ()

set(BYE_DPI_SRC
    ${BYE_DPI_DIR}/conev.c
    ${BYE_DPI_DIR}/desync.c
    ${BYE_DPI_DIR}/extend.c
    ${BYE_DPI_DIR}/main.c
    ${BYE_DPI_DIR}/mpool.c
    ${BYE_DPI_DIR}/packets.c
    ${BYE_DPI_DIR}/proxy.c
)

add_library(byedpi SHARED ${BYE_DPI_SRC} byedpi-jni.c hev-jni.c autotune-jni.c)
target_include_directories(byedpi PRIVATE ${BYE_DPI_DIR})

target_compile_options(byedpi PRIVATE -std=c99 -O2 -Wall -Wno-unused -Wextra -Wno-unused-parameter -pedantic)
target_compile_definitions(byedpi PRIVATE ANDROID_APP)

target_link_libraries(byedpi PRIVATE android log dl)
target_link_options(byedpi PRIVATE "-Wl,--wrap=daemon")
set(CMAKE_SHARED_LINKER_FLAGS "${CMAKE_SHARED_LINKER_FLAGS} -Wl,-z,max-page-size=16384")
