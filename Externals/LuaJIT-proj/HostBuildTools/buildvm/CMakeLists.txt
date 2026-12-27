cmake_minimum_required(VERSION 3.22)
project(buildvm C)
separate_arguments(HOST_ACFLAGS)
separate_arguments(HOST_ALDFLAGS)

get_filename_component(arch_dir "${BUILDVM_ARCH}" DIRECTORY)
add_executable(buildvm
    "${LUAJIT_DIR}/host/buildvm.c"
    "${LUAJIT_DIR}/host/buildvm_asm.c"
    "${LUAJIT_DIR}/host/buildvm_fold.c"
    "${LUAJIT_DIR}/host/buildvm_lib.c"
    "${LUAJIT_DIR}/host/buildvm_peobj.c"
)
target_include_directories(buildvm PRIVATE "${arch_dir}" "${LUAJIT_DIR}")
target_compile_options(buildvm PRIVATE ${HOST_ACFLAGS})
target_link_options(buildvm PRIVATE ${HOST_ALDFLAGS})
if(UNIX)
    target_link_libraries(buildvm PRIVATE m)
endif()
