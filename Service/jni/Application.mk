APP_STL := c++_static
APP_PLATFORM := android-26
# Boost 1.65 headers still depend on standard-library adapters removed in C++17.
APP_CPPFLAGS := -std=c++14
