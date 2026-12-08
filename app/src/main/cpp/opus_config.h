/*
 * Build configuration for the vendored libopus (float, generic C).
 * Force-included into every opus translation unit by CMakeLists.txt in place
 * of the autotools/cmake-generated config.h.
 */
#ifndef MESHRELAY_OPUS_CONFIG_H
#define MESHRELAY_OPUS_CONFIG_H

#define OPUS_BUILD 1
#define USE_ALLOCA 1
#define HAVE_LRINT 1
#define HAVE_LRINTF 1
#define ENABLE_HARDENING 1
#define DISABLE_DEBUG_FLOAT 1
#define PACKAGE_VERSION "vendored"

#endif
