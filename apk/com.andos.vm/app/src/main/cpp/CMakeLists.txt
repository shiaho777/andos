cmake_minimum_required(VERSION 3.18)
project(andoshost C)
add_library(andoshost SHARED ring.c jni.c hook.c guest_run.c)
target_link_libraries(andoshost log dl binder_ndk)
