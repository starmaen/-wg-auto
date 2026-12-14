LOCAL_PATH := $(call my-dir)

include $(CLEAR_VARS)
LOCAL_MODULE := lionnative
LOCAL_SRC_FILES := origdst.c
include $(BUILD_SHARED_LIBRARY)
