# Build host DMR replay tool (no Android NDK / JNI).
# From repo root:
#   docker build -f tools/dmr_replay/Dockerfile -t dmr_replay .
#   docker run --rm -v "%CD%:/work" dmr_replay /work/capture.wav
FROM gcc:14

WORKDIR /src
COPY app/src/main/cpp/dmr_core.h /src/
COPY app/src/main/cpp/object_registry.h /src/
COPY app/src/main/cpp/dmr_decoder.cpp /src/
COPY app/src/main/cpp/third_party/mbelib /src/mbelib
COPY tools/dmr_replay/main.cpp /src/
COPY tools/dmr_replay/host_stub.h /src/
COPY tools/dmr_replay/host_build.cpp /src/

RUN gcc -O2 -c -I/src/mbelib \
      mbelib/mbelib.c mbelib/ambe3600x2450.c mbelib/ambe3600x2400.c \
      mbelib/ecc.c mbelib/imbe7100x4400.c mbelib/imbe7200x4400.c \
 && g++ -O2 -std=c++17 -DHOST_DMR_REPLAY -I/src -I/src/mbelib \
      -c host_build.cpp main.cpp \
 && g++ -O2 -o /usr/local/bin/dmr_replay \
      host_build.o main.o mbelib.o ambe3600x2450.o ambe3600x2400.o \
      ecc.o imbe7100x4400.o imbe7200x4400.o -lm

WORKDIR /work
ENTRYPOINT ["dmr_replay"]
