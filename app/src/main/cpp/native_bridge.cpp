#include <jni.h>
#include <string>

extern "C" JNIEXPORT jstring JNICALL
Java_us_copix_meshrelay_feeder_audio_NativeAudio_nativeVersion(JNIEnv *env, jobject) {
    return env->NewStringUTF("meshrelay-native-1.0");
}
