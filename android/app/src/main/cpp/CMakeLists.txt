cmake_minimum_required(VERSION 3.4.1)

project(ysptv-node CXX)

# JNI 桥：Java(com.janeasystems.rn_nodejs_mobile.*) <-> libnode
add_library(nodejs-bridge SHARED
    native-lib.cpp
    rn-bridge.cpp
)

include_directories(${CMAKE_CURRENT_SOURCE_DIR}/../libnode/include/node/)

add_library(libnode SHARED IMPORTED)
set_target_properties(libnode PROPERTIES
    IMPORTED_LOCATION ${CMAKE_CURRENT_SOURCE_DIR}/../libnode/bin/${ANDROID_ABI}/libnode.so)

find_library(log-lib log)

target_link_libraries(nodejs-bridge libnode ${log-lib})
