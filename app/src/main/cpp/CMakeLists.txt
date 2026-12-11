cmake_minimum_required(VERSION 3.22.1)
project("meshcrypto" C)

add_library(meshcrypto SHARED native-crypto.c)
# pthread symbols come from libc on Android; no log dependency is needed.
