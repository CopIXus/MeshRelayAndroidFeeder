#include <jni.h>

extern "C" JNIEXPORT jstring JNICALL
Java_us_copix_meshrelay_feeder_audio_NativeAudio_nativeVersion(JNIEnv *env, jobject) {
    return env->NewStringUTF("meshrelay-native-1.15-channelizer-opus-mbelib");
}
