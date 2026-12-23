# SPDX-License-Identifier: AGPL-3.0-only
# libgiftranscode as the ROM builds it (work/messaging/jni/Android.bp with external/giflib's libgif), for the NDK.
LOCAL_PATH := $(call my-dir)
WORK := $(LOCAL_PATH)/../../work

include $(CLEAR_VARS)
LOCAL_MODULE := gif
LOCAL_SRC_FILES := $(addprefix ../../work/giflib/, \
    dgif_lib.c egif_lib.c gifalloc.c gif_err.c gif_hash.c quantize.c openbsd-reallocarray.c)
LOCAL_CFLAGS := -Wno-format -Wno-sign-compare -Wno-unused-parameter \
    -Dreallocarray=bionic_reallocarray -include malloc.h -Ureallocarray
LOCAL_EXPORT_C_INCLUDES := $(WORK)/giflib
include $(BUILD_STATIC_LIBRARY)

include $(CLEAR_VARS)
LOCAL_MODULE := giftranscode
LOCAL_SRC_FILES := ../../work/messaging/jni/GifTranscoder.cpp
LOCAL_STATIC_LIBRARIES := gif
LOCAL_LDLIBS := -llog -ldl
LOCAL_CFLAGS := -Wno-unused-parameter -Wno-switch
include $(BUILD_SHARED_LIBRARY)
