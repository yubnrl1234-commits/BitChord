/*
 * Native partitioned-FFT impulse-response convolver for BitChord.
 *
 * Copyright (C) 2026 Kushagra Singh / BitChord contributors.
 * GPL-3.0-or-later, with the rest of BitChord.
 *
 * Uses Signalsmith Linear's SimpleFFT (MIT, native/third_party/signalsmith-linear)
 * for the FFT; all WAV decoding, resampling, normalization, partitioning and
 * overlap-add code here is BitChord's own.
 *
 * Only user-supplied impulse responses are supported. No HRIR dataset is
 * bundled, so there is no binaural HRIR mode; SetYaw() is a hook only and does
 * not change the audio.
 */

#pragma once

#include <cstddef>
#include <cstdint>
#include <memory>
#include <vector>

namespace bitchord::convolver {

// Uniform partition size. Also the reported latency: output lags input by
// exactly this many frames while an impulse response is loaded.
inline constexpr int kBlockFrames = 256;
inline constexpr int kFftSize = kBlockFrames * 2;

// Hard upper bound for an impulse response after resampling. The default
// active cap is 1 second (see SetMaxIrSeconds); 2 seconds is opt-in.
inline constexpr int kMaxIrSeconds = 2;

// Default active IR length cap, in seconds.
inline constexpr float kDefaultIrSeconds = 1.0f;

// Windowed-sinc resampler half width, in input samples (64-tap total).
inline constexpr int kResampleHalfWidth = 32;

// Decoded WAV data. Mono files fill left and leave right empty.
struct WavIr {
  std::vector<float> left;
  std::vector<float> right;
  int sampleRate = 0;
  int channels = 0;
};

int MaxIrFramesForRate(int sampleRate);

// Parses a RIFF/WAVE file (PCM 8/16/24/32-bit, IEEE float 32/64-bit,
// WAVE_FORMAT_EXTENSIBLE). One or two channels. Decoded frames are capped so a
// huge file cannot allocate unbounded memory.
bool DecodeWav(const uint8_t* data, size_t size, WavIr& out);

// Windowed-sinc resampler (Blackman-Harris window). No-op copy for matching
// rates. Output is capped at MaxIrFramesForRate(outRate).
void ResampleIr(const std::vector<float>& in, int inRate, int outRate, std::vector<float>& out);

// Normalizes left and right by energy (RMS, wet gain ~= dry gain) with one
// shared gain so stereo balance is preserved, then applies a safe peak cap
// (kMaxIrPeak). Returns false for a silent or non-finite IR.
bool NormalizeIr(std::vector<float>& left, std::vector<float>& right);

class PartitionedConvolver {
 public:
  explicit PartitionedConvolver(int sampleRate);
  ~PartitionedConvolver();

  PartitionedConvolver(const PartitionedConvolver&) = delete;
  PartitionedConvolver& operator=(const PartitionedConvolver&) = delete;

  // Loads and prepares a WAV impulse response. Returns the loaded IR length in
  // frames (0 on failure, which leaves the convolver not ready).
  int LoadWavBytes(const uint8_t* data, size_t size);

  // Same, from already-decoded mono/stereo float channels. right may be null
  // for a mono IR. Returns the loaded IR length in frames, 0 on failure.
  int LoadImpulse(const float* left, const float* right, int frames, int sourceRate);

  // IR length cap for future loads and a live quality reduction (caps the
  // active partition count to one second) used by the adaptive guard. Both
  // are safe on the control thread; SetQualityReduced is a plain flag write
  // and is also safe on the audio thread.
  void SetMaxIrSeconds(float seconds);
  void SetQualityReduced(bool reduced);

  // Latency in frames at the current sample rate: kBlockFrames while ready,
  // 0 otherwise.
  int latencyFrames() const;
  int irFrames() const;
  bool ready() const;

  // Clears all streaming state (input history, overlap tails, FIFOs). Keeps
  // the loaded IR. Safe to call on the audio thread: no allocations.
  void Clear();

  // Processes `frames` interleaved stereo frames in place.
  // - Allocation-free, lock-free and branch-light in the steady state.
  // - `targetMix` is 0..1 (dry/delayed-dry to wet), smoothed over ~20 ms.
  // - Input/output are flushed to zero below -400 dB, and NaN/Inf become 0.
  // - When no IR is ready this is a bit-exact no-op.
  void Process(float* interleaved, int frames, float targetMix);

  // Reserved for a future HRIR renderer. Clamped to -180..180 degrees; with
  // user-supplied stereo IRs it does not alter the output.
  void SetYaw(float degrees);
  float yawDegrees() const;

 private:
  struct Impl;
  std::unique_ptr<Impl> impl_;
};

}  // namespace bitchord::convolver
