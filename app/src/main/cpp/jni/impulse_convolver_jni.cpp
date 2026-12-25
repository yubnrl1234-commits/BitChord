// JNI bridge for the native partitioned-FFT impulse-response convolver
// (native/convolver/). Loading/parsing/resampling happens on the control
// thread; process() runs on the playback thread, takes the Java array with
// critical access and never allocates or calls back into Java.
//
// Copyright (C) 2026 Kushagra Singh / BitChord contributors.
// GPL-3.0-or-later, with the rest of BitChord.
#include <jni.h>

#include <algorithm>
#include <cstdint>
#include <new>
#include <vector>

#include "convolver/impulse_convolver.h"

using bitchord::convolver::PartitionedConvolver;

namespace {

PartitionedConvolver* From(jlong handle) {
  return reinterpret_cast<PartitionedConvolver*>(handle);
}

}  // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeCreate(
    JNIEnv*, jclass, jint sampleRate) {
  if (sampleRate <= 0) return 0;
  return reinterpret_cast<jlong>(new (std::nothrow) PartitionedConvolver(sampleRate));
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeDestroy(
    JNIEnv*, jclass, jlong handle) {
  delete From(handle);
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeLoadWav(
    JNIEnv* env, jclass, jlong handle, jbyteArray wav, jint sampleRate) {
  if (handle == 0 || wav == nullptr || sampleRate <= 0) return 0;
  const jsize length = env->GetArrayLength(wav);
  if (length <= 0) return 0;
  std::vector<uint8_t> bytes(static_cast<size_t>(length));
  env->GetByteArrayRegion(wav, 0, length, reinterpret_cast<jbyte*>(bytes.data()));
  // The renderer's sample rate is fixed at creation; a different rate means
  // the caller should rebuild the renderer (configure does).
  (void)sampleRate;
  return static_cast<jint>(From(handle)->LoadWavBytes(bytes.data(), bytes.size()));
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeLatencyFrames(
    JNIEnv*, jclass, jlong handle) {
  return handle == 0 ? 0 : static_cast<jint>(From(handle)->latencyFrames());
}

JNIEXPORT jint JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeIrFrames(
    JNIEnv*, jclass, jlong handle) {
  return handle == 0 ? 0 : static_cast<jint>(From(handle)->irFrames());
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeSetYaw(
    JNIEnv*, jclass, jlong handle, jfloat degrees) {
  if (handle != 0) From(handle)->SetYaw(degrees);
}

JNIEXPORT jfloat JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeYaw(
    JNIEnv*, jclass, jlong handle) {
  return handle == 0 ? 0.0f : From(handle)->yawDegrees();
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeSetMaxIrSeconds(
    JNIEnv*, jclass, jlong handle, jfloat seconds) {
  if (handle != 0) From(handle)->SetMaxIrSeconds(seconds);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeSetQualityReduced(
    JNIEnv*, jclass, jlong handle, jboolean reduced) {
  if (handle != 0) From(handle)->SetQualityReduced(reduced == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeClear(
    JNIEnv*, jclass, jlong handle) {
  if (handle != 0) From(handle)->Clear();
}

JNIEXPORT void JNICALL
Java_com_music_bitchord_playback_audio_convolver_ImpulseConvolverRenderer_nativeProcess(
    JNIEnv* env, jclass, jlong handle, jfloatArray interleaved, jint offsetFrames, jint frames,
    jfloat mix) {
  if (handle == 0 || interleaved == nullptr || frames <= 0 || offsetFrames < 0) return;
  const jsize samples = env->GetArrayLength(interleaved);
  // Interleaved stereo: two floats per frame; the whole range must fit.
  if (offsetFrames > samples / 2 || frames > samples / 2 - offsetFrames) return;
  auto* data = static_cast<jfloat*>(env->GetPrimitiveArrayCritical(interleaved, nullptr));
  if (data == nullptr) return;
  From(handle)->Process(data + 2 * offsetFrames, frames, mix);
  env->ReleasePrimitiveArrayCritical(interleaved, data, 0);
}

}  // extern "C"
