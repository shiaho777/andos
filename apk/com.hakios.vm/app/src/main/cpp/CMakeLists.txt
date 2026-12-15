cmake_minimum_required(VERSION 3.18)
project(hakioshost C)
add_library(hakioshost SHARED ring.c jni.c hook.c guest_run.c)
target_link_libraries(hakioshost log dl binder_ndk)
