#include <jni.h>
#include "process_restriction.h"

// Codec-free entry for the still-image and animation workers: it links no FFmpeg, exports only JNI_OnLoad
// and installs the same filter as the FFmpeg engine.

/** Refuse library loading unless the process-creation restriction was successfully synchronized across threads. */
extern "C" JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM*, void*) {
    return installMediaProcessFilter() ? JNI_VERSION_1_6 : JNI_ERR;
}
