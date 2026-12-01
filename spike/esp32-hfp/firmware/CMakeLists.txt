# Robby ESP32 HFP spike (throwaway). Build: . $IDF_PATH/export.sh && idf.py build
cmake_minimum_required(VERSION 3.16)
include($ENV{IDF_PATH}/tools/cmake/project.cmake)
idf_build_set_property(MINIMAL_BUILD ON)
project(robby-esp32-hfp-spike)
