cmake_minimum_required(VERSION 3.22.1)
project("nodehost")

set(LIBNODE_DIR ${CMAKE_CURRENT_SOURCE_DIR}/../../../libnode)

add_library(node SHARED IMPORTED)
set_target_properties(node PROPERTIES
    IMPORTED_LOCATION ${LIBNODE_DIR}/bin/${ANDROID_ABI}/libnode.so)

add_library(nodehost SHARED native-lib.cpp)
target_include_directories(nodehost PRIVATE ${LIBNODE_DIR}/include/node)
target_link_libraries(nodehost node log)
