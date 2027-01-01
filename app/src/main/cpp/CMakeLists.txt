cmake_minimum_required(VERSION 3.22.1)
project(zlprtl C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# --- libusb (LGPL-2.1), built from source with its bundled Android config ---
set(LIBUSB_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/libusb)
add_library(usb STATIC
    ${LIBUSB_DIR}/libusb/core.c
    ${LIBUSB_DIR}/libusb/descriptor.c
    ${LIBUSB_DIR}/libusb/hotplug.c
    ${LIBUSB_DIR}/libusb/io.c
    ${LIBUSB_DIR}/libusb/sync.c
    ${LIBUSB_DIR}/libusb/strerror.c
    ${LIBUSB_DIR}/libusb/os/linux_usbfs.c
    ${LIBUSB_DIR}/libusb/os/events_posix.c
    ${LIBUSB_DIR}/libusb/os/threads_posix.c
    ${LIBUSB_DIR}/libusb/os/linux_netlink.c)
target_include_directories(usb
    PRIVATE ${LIBUSB_DIR}/android ${LIBUSB_DIR}/libusb/os
    PUBLIC ${LIBUSB_DIR}/libusb)
target_compile_options(usb PRIVATE -w)

# --- librtlsdr, RTL-SDR Blog fork (GPL-2.0) — required for the V4 dongle ---
set(RTLSDR_DIR ${CMAKE_CURRENT_SOURCE_DIR}/third_party/rtl-sdr-blog)
add_library(rtlsdr STATIC
    ${RTLSDR_DIR}/src/librtlsdr.c
    ${RTLSDR_DIR}/src/tuner_e4k.c
    ${RTLSDR_DIR}/src/tuner_fc0012.c
    ${RTLSDR_DIR}/src/tuner_fc0013.c
    ${RTLSDR_DIR}/src/tuner_fc2580.c
    ${RTLSDR_DIR}/src/tuner_r82xx.c)
target_include_directories(rtlsdr PUBLIC ${RTLSDR_DIR}/include)
target_compile_definitions(rtlsdr PUBLIC rtlsdr_STATIC)
target_compile_options(rtlsdr PRIVATE -w)
target_link_libraries(rtlsdr PUBLIC usb)

# --- App: ADS-B, AIS and APRS decoders + JNI bridge ---
add_library(zlprtl SHARED
    adsb_decoder.cpp
    ais_decoder.cpp
        am_receiver.cpp
        sstv_decoder.cpp
        sstv_receiver.cpp
    aprs_decoder.cpp
    native_bridge.cpp)
target_link_libraries(zlprtl PRIVATE rtlsdr log)
target_link_options(zlprtl PRIVATE -Wl,-z,max-page-size=16384)
