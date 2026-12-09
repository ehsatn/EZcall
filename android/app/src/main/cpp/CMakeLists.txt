cmake_minimum_required(VERSION 3.22)
project(EzcallOpus LANGUAGES C)

include(FetchContent)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
FetchContent_Declare(opus
    URL https://downloads.xiph.org/releases/opus/opus-1.5.2.tar.gz
    URL_HASH SHA256=65c1d2f78b9f2fb20082c38cbe47c951ad5839345876e46941612ee87f9a7ce1)
FetchContent_MakeAvailable(opus)

add_library(ezcall_opus SHARED codec-field.c)
target_link_libraries(ezcall_opus PRIVATE opus)
