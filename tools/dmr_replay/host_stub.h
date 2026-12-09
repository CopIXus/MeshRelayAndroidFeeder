#pragma once
/* Stubs so dmr_decoder.cpp compiles without Android NDK / JNI. */
#include <cstdio>
#define ALOGI(...) ((void)0)
typedef struct _JNIEnv JNIEnv;
typedef struct _jobject* jobject;
typedef struct _jfloatArray* jfloatArray;
typedef struct _jintArray* jintArray;
typedef struct _jobjectArray* jobjectArray;
typedef long jlong;
typedef int jint;
typedef float jfloat;
typedef double jdouble;
typedef int jsize;
#define JNIEXPORT
#define JNICALL
#define JNI_ABORT 1
