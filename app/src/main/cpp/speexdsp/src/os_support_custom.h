#ifndef OS_SUPPORT_CUSTOM_H
#define OS_SUPPORT_CUSTOM_H

#include <android/log.h>

#define OVERRIDE_SPEEX_FATAL
static inline void _speex_fatal(const char *str, const char *file, int line) {
    __android_log_print(ANDROID_LOG_ERROR, "SpeexDSP", "fatal in %s:%d: %s", file, line, str);
}

#endif
