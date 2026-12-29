cmake_minimum_required(VERSION 3.23)
cmake_policy(SET CMP0091 NEW)
project(NexusGpuBridge LANGUAGES NONE)
enable_testing()

set(SOURCES src/bridge.cpp src/ext_backend.cpp src/wgl_backend.cpp src/window.cpp src/sync.cpp src/jni.cpp)
set(HEADERS include/nexus_gpu_bridge.h src/win_abi.h)
set(SYSTEM_LIBS "${NEXUS_IMPORT_LIBS}/advapi32.lib" "${NEXUS_IMPORT_LIBS}/kernel32.lib" "${NEXUS_IMPORT_LIBS}/msvcrt.lib" "${NEXUS_IMPORT_LIBS}/user32.lib" "${NEXUS_IMPORT_LIBS}/opengl32.lib")
set(JNI_INCLUDE "${NEXUS_JAVA17_HOME}/include")
if(NOT EXISTS "${JNI_INCLUDE}/jni.h" OR NOT EXISTS "${JNI_INCLUDE}/win32/jni_md.h")
    message(FATAL_ERROR "Set NEXUS_JAVA17_HOME to the Windows Java 17 JDK")
endif()

if(NEXUS_CLANG)
    set(OUT "${CMAKE_CURRENT_BINARY_DIR}")
    set(DLL "${OUT}/nexus_gpu_bridge.dll")
    set(LIB "${OUT}/nexus_gpu_bridge.lib")
    set(EXE "${OUT}/abi_test.exe")
    set(OBJECTS)
    foreach(SOURCE IN LISTS SOURCES)
        get_filename_component(NAME "${SOURCE}" NAME_WE)
        list(APPEND OBJECTS "${OUT}/${NAME}.obj")
    endforeach()
    foreach(SOURCE IN LISTS SOURCES ITEMS tests/abi_test.cpp)
        get_filename_component(NAME "${SOURCE}" NAME_WE)
        add_custom_command(OUTPUT "${OUT}/${NAME}.obj"
            COMMAND "${NEXUS_CLANG}" --target=x86_64-pc-windows-msvc -std=c++17 -O2 -ffreestanding
                -fno-exceptions -fno-rtti -fno-stack-protector -fno-threadsafe-statics
                -Wall -Wextra -Wno-missing-field-initializers
                "-I${CMAKE_CURRENT_SOURCE_DIR}/include" "-I${CMAKE_CURRENT_SOURCE_DIR}/include/freestanding"
                "-I${JNI_INCLUDE}" "-I${JNI_INCLUDE}/win32"
                -c "${CMAKE_CURRENT_SOURCE_DIR}/${SOURCE}" -o "${OUT}/${NAME}.obj"
            DEPENDS "${SOURCE}" ${HEADERS} include/freestanding/stdio.h include/freestanding/stdint.h
                include/freestanding/stddef.h include/freestanding/stdarg.h
                "${JNI_INCLUDE}/jni.h" "${JNI_INCLUDE}/win32/jni_md.h"
            VERBATIM)
    endforeach()
    add_custom_command(OUTPUT "${DLL}" "${LIB}"
        COMMAND "${NEXUS_LLD}" -flavor link /dll /noentry /machine:x64 /nodefaultlib /opt:ref /opt:icf /Brepro
            "/def:${CMAKE_CURRENT_SOURCE_DIR}/src/exports.def" "/out:${DLL}" "/implib:${LIB}" ${OBJECTS} ${SYSTEM_LIBS}
        DEPENDS ${OBJECTS} ${SYSTEM_LIBS} src/exports.def VERBATIM)
    add_custom_command(OUTPUT "${EXE}"
        COMMAND "${NEXUS_LLD}" -flavor link /entry:abi_entry /subsystem:console /machine:x64 /nodefaultlib /Brepro
            "/out:${EXE}" "${OUT}/abi_test.obj" "${LIB}" ${SYSTEM_LIBS}
        DEPENDS "${OUT}/abi_test.obj" "${LIB}" ${SYSTEM_LIBS} VERBATIM)
    add_custom_target(gpu_bridge ALL DEPENDS "${EXE}" "${DLL}")
    add_test(NAME gpu_bridge_abi COMMAND "${EXE}")
else()
    enable_language(CXX)
    if(NOT MSVC OR NOT CMAKE_SIZEOF_VOID_P EQUAL 8)
        message(FATAL_ERROR "Use an x64 MSVC developer environment or configure the freestanding Clang path")
    endif()
    set(CMAKE_MSVC_RUNTIME_LIBRARY "MultiThreaded")
    add_library(nexus_gpu_bridge SHARED ${SOURCES} src/exports.def)
    target_include_directories(nexus_gpu_bridge PRIVATE "${JNI_INCLUDE}" "${JNI_INCLUDE}/win32")
    target_link_options(nexus_gpu_bridge PRIVATE /NOENTRY /NODEFAULTLIB /INCREMENTAL:NO /Brepro)
    add_executable(abi_test tests/abi_test.cpp)
    target_link_libraries(abi_test PRIVATE nexus_gpu_bridge)
    target_link_options(abi_test PRIVATE /ENTRY:abi_entry /NODEFAULTLIB /INCREMENTAL:NO /Brepro)
    foreach(TARGET IN ITEMS nexus_gpu_bridge abi_test)
        target_include_directories(${TARGET} PRIVATE include)
        target_compile_features(${TARGET} PRIVATE cxx_std_17)
        target_compile_options(${TARGET} PRIVATE /EHs-c- /GR- /GS- /Zl /utf-8 /W4)
        target_link_libraries(${TARGET} PRIVATE ${SYSTEM_LIBS})
    endforeach()
    add_test(NAME gpu_bridge_abi COMMAND abi_test)
endif()
set_tests_properties(gpu_bridge_abi PROPERTIES TIMEOUT 15)
