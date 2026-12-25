// Host regression test for the native impulse-response convolver.
//
// Build and run without Android/NDK (one line):
//   g++ -std=c++17 -O2 -Wall -Wextra -fno-fast-math -Inative -Inative/third_party
//     app/src/main/cpp/tests/impulse_convolver_test.cpp
//     native/convolver/impulse_convolver.cpp -o /tmp/impulse_convolver_test
//     && /tmp/impulse_convolver_test
//
// Covers: WAV decode (PCM16/float32), resampling, peak normalization, length
// cap, impulse -> IR against direct time-domain convolution, reported latency,
// silent/flushed tail, NaN/Inf sanitation, yaw hook no-op, and zero heap
// allocations inside Process().

#include "convolver/impulse_convolver.h"

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstdio>
#include <cstdlib>
#include <cstring>
#include <new>
#include <string>
#include <vector>

using bitchord::convolver::DecodeWav;
using bitchord::convolver::MaxIrFramesForRate;
using bitchord::convolver::PartitionedConvolver;
using bitchord::convolver::WavIr;
using bitchord::convolver::kBlockFrames;
using bitchord::convolver::kMaxIrSeconds;

// ---- allocation counter (test binary only) --------------------------------
static std::atomic<size_t> gAllocations{0};

void* operator new(std::size_t size) {
  gAllocations.fetch_add(1, std::memory_order_relaxed);
  void* p = std::malloc(size == 0 ? 1 : size);
  if (!p) throw std::bad_alloc();
  return p;
}
void* operator new[](std::size_t size) { return ::operator new(size); }
void operator delete(void* p) noexcept { std::free(p); }
void operator delete[](void* p) noexcept { std::free(p); }
void operator delete(void* p, std::size_t) noexcept { std::free(p); }
void operator delete[](void* p, std::size_t) noexcept { std::free(p); }

// ---- tiny test harness ----------------------------------------------------
static int gFailures = 0;
static int gChecks = 0;

#define CHECK(cond, msg)                                                           \
  do {                                                                             \
    ++gChecks;                                                                     \
    if (!(cond)) {                                                                 \
      ++gFailures;                                                                 \
      std::printf("FAIL %s:%d: %s\n", __FILE__, __LINE__, msg);                    \
    }                                                                              \
  } while (0)

#define CHECK_NEAR(a, b, tol, msg)                                                 \
  do {                                                                             \
    ++gChecks;                                                                     \
    const double va = static_cast<double>(a);                                      \
    const double vb = static_cast<double>(b);                                      \
    if (!(std::fabs(va - vb) <= (tol))) {                                          \
      ++gFailures;                                                                 \
      std::printf("FAIL %s:%d: %s (got %.9f, expected %.9f, tol %.3g)\n",          \
                  __FILE__, __LINE__, msg, va, vb, static_cast<double>(tol));      \
    }                                                                              \
  } while (0)

// ---- WAV builders ---------------------------------------------------------
static void PutU16(std::vector<uint8_t>& v, uint16_t x) {
  v.push_back(static_cast<uint8_t>(x & 0xFF));
  v.push_back(static_cast<uint8_t>((x >> 8) & 0xFF));
}
static void PutU32(std::vector<uint8_t>& v, uint32_t x) {
  v.push_back(static_cast<uint8_t>(x & 0xFF));
  v.push_back(static_cast<uint8_t>((x >> 8) & 0xFF));
  v.push_back(static_cast<uint8_t>((x >> 16) & 0xFF));
  v.push_back(static_cast<uint8_t>((x >> 24) & 0xFF));
}
static void PutTag(std::vector<uint8_t>& v, const char* tag) {
  v.insert(v.end(), tag, tag + 4);
}

static std::vector<uint8_t> BuildWavPcm16(const std::vector<std::vector<int16_t>>& channels, int rate) {
  const size_t frames = channels[0].size();
  const uint16_t ch = static_cast<uint16_t>(channels.size());
  const uint16_t bits = 16;
  const uint16_t blockAlign = static_cast<uint16_t>(ch * 2);
  const uint32_t dataBytes = static_cast<uint32_t>(frames * blockAlign);
  std::vector<uint8_t> wav;
  PutTag(wav, "RIFF");
  PutU32(wav, 36 + dataBytes);
  PutTag(wav, "WAVE");
  PutTag(wav, "fmt ");
  PutU32(wav, 16);
  PutU16(wav, 1);
  PutU16(wav, ch);
  PutU32(wav, static_cast<uint32_t>(rate));
  PutU32(wav, rate * blockAlign);
  PutU16(wav, blockAlign);
  PutU16(wav, bits);
  PutTag(wav, "data");
  PutU32(wav, dataBytes);
  for (size_t i = 0; i < frames; ++i) {
    for (size_t c = 0; c < channels.size(); ++c) PutU16(wav, static_cast<uint16_t>(channels[c][i]));
  }
  return wav;
}

static std::vector<uint8_t> BuildWavFloat32(const std::vector<std::vector<float>>& channels, int rate) {
  const size_t frames = channels[0].size();
  const uint16_t ch = static_cast<uint16_t>(channels.size());
  const uint16_t blockAlign = static_cast<uint16_t>(ch * 4);
  const uint32_t dataBytes = static_cast<uint32_t>(frames * blockAlign);
  std::vector<uint8_t> wav;
  PutTag(wav, "RIFF");
  PutU32(wav, 36 + dataBytes);
  PutTag(wav, "WAVE");
  PutTag(wav, "fmt ");
  PutU32(wav, 16);
  PutU16(wav, 3);
  PutU16(wav, ch);
  PutU32(wav, static_cast<uint32_t>(rate));
  PutU32(wav, rate * blockAlign);
  PutU16(wav, blockAlign);
  PutU16(wav, 32);
  PutTag(wav, "data");
  PutU32(wav, dataBytes);
  for (size_t i = 0; i < frames; ++i) {
    for (size_t c = 0; c < channels.size(); ++c) {
      uint32_t raw;
      float v = channels[c][i];
      std::memcpy(&raw, &v, sizeof(raw));
      PutU32(wav, raw);
    }
  }
  return wav;
}

// ---- tests ----------------------------------------------------------------
static void TestImpulseToIrAndLatency() {
  const int rate = 48000;
  std::vector<int16_t> ir = {32767, 0, 0, 0};
  auto wav = BuildWavPcm16({ir}, rate);

  PartitionedConvolver conv(rate);
  CHECK(!conv.ready(), "fresh convolver is not ready");
  CHECK(conv.latencyFrames() == 0, "fresh convolver reports 0 latency");

  const int loaded = conv.LoadWavBytes(wav.data(), wav.size());
  CHECK(loaded == 4, "loaded IR frame count");
  CHECK(conv.ready(), "ready after load");
  CHECK(conv.latencyFrames() == kBlockFrames, "reported latency is the partition size");

  const int frames = 1024;
  std::vector<float> buf(static_cast<size_t>(frames) * 2, 0.0f);
  buf[0] = 1.0f;
  buf[1] = 0.75f;
  conv.Process(buf.data(), frames, 1.0f);

  int peakL = 0;
  int peakR = 0;
  for (int i = 0; i < frames; ++i) {
    if (std::fabs(buf[2 * i]) > std::fabs(buf[2 * peakL])) peakL = i;
    if (std::fabs(buf[2 * i + 1]) > std::fabs(buf[2 * peakR + 1])) peakR = i;
  }
  CHECK(peakL == kBlockFrames, "left impulse appears at the reported latency");
  CHECK(peakR == kBlockFrames, "right impulse appears at the reported latency");
  CHECK_NEAR(buf[2 * peakL], 1.0f, 1e-3, "delta IR output level");
  CHECK_NEAR(buf[2 * peakR + 1], 0.75f, 1e-3, "delta IR output level right");
  for (int i = 0; i < frames; ++i) {
    if (i == peakL) continue;
    CHECK_NEAR(buf[2 * i], 0.0f, 1e-4, "delta IR has no other non-zero output");
  }
}

static void TestMultiPartitionAgreesWithDirectConvolution() {
  const int rate = 48000;
  const int irLen = 700;  // spans 3 partitions (256 frames each)
  std::vector<float> irL(irLen);
  std::vector<float> irR(irLen);
  for (int i = 0; i < irLen; ++i) {
    const float t = static_cast<float>(i);
    irL[i] = (i == 0 ? 1.0f : 0.0f) + 0.25f * std::exp(-t / 90.0f) * std::sin(t * 0.11f);
    irR[i] = 0.6f * (i == 0 ? 1.0f : 0.0f) + 0.20f * std::exp(-t / 70.0f) * std::cos(t * 0.09f);
  }
  // Apply the same energy normalization (with the 1.0 peak cap) the loader
  // applies, so the direct-convolution reference uses the loaded IR.
  float peak = 0.0f;
  double energy = 0.0;
  for (int i = 0; i < irLen; ++i) {
    peak = std::max(peak, std::max(std::fabs(irL[i]), std::fabs(irR[i])));
    energy += 0.5 * (static_cast<double>(irL[i]) * irL[i] + static_cast<double>(irR[i]) * irR[i]);
  }
  double normGain = 1.0 / std::sqrt(energy);
  if (peak * normGain > 1.0) normGain = 1.0 / peak;
  for (int i = 0; i < irLen; ++i) {
    irL[i] = static_cast<float>(irL[i] * normGain);
    irR[i] = static_cast<float>(irR[i] * normGain);
  }

  PartitionedConvolver conv(rate);
  CHECK(conv.LoadImpulse(irL.data(), irR.data(), irLen, rate) == irLen, "loaded multi-partition IR");

  const int frames = 2048;
  std::vector<float> inputL(frames);
  std::vector<float> inputR(frames);
  std::vector<float> buf(static_cast<size_t>(frames) * 2);
  for (int i = 0; i < frames; ++i) {
    inputL[i] = 0.4f * std::sin(i * 0.071f) + (i == 5 ? 0.5f : 0.0f);
    inputR[i] = 0.3f * std::cos(i * 0.053f);
    buf[2 * i] = inputL[i];
    buf[2 * i + 1] = inputR[i];
  }
  conv.Process(buf.data(), frames, 1.0f);

  const int latency = conv.latencyFrames();
  for (int i = 0; i < frames; i += 7) {
    float refL = 0.0f;
    float refR = 0.0f;
    const int n = i - latency;
    if (n >= 0) {
      for (int k = 0; k < irLen && k <= n; ++k) {
        refL += inputL[n - k] * irL[k];
        refR += inputR[n - k] * irR[k];
      }
    }
    CHECK_NEAR(buf[2 * i], refL, 2e-3, "left matches direct convolution");
    CHECK_NEAR(buf[2 * i + 1], refR, 2e-3, "right matches direct convolution");
  }
}

static void TestResampleNormalizeAndFloatWav() {
  // 24 kHz mono float WAV with a 0.25 impulse at frame 20, 64 frames.
  std::vector<float> ir(64, 0.0f);
  ir[20] = 0.25f;
  auto wav = BuildWavFloat32({ir}, 24000);

  PartitionedConvolver conv(48000);
  const int loaded = conv.LoadWavBytes(wav.data(), wav.size());
  CHECK(loaded > 0, "resampled IR loaded");
  CHECK(loaded <= 2 * 64 + 2 && loaded >= 2 * 64 - 2, "resampled length scales with rate");

  const int frames = 1024;
  std::vector<float> buf(static_cast<size_t>(frames) * 2, 0.0f);
  buf[0] = 1.0f;
  buf[1] = 1.0f;
  conv.Process(buf.data(), frames, 1.0f);
  int peak = 0;
  for (int i = 0; i < frames; ++i) {
    if (std::fabs(buf[2 * i]) > std::fabs(buf[2 * peak])) peak = i;
  }
  const int irPeak = peak - kBlockFrames;
  CHECK(std::abs(irPeak - 40) <= 1, "impulse position scales by the resample ratio");
  CHECK(std::fabs(buf[2 * peak]) > 0.1f && std::fabs(buf[2 * peak]) <= 1.0f,
        "IR is energy-normalized within the peak cap");

  // Energy normalization with a shared gain and a 2.0 peak cap.
  std::vector<float> nl = {0.5f, 0.0f, 0.0f, 0.0f};
  std::vector<float> nr = {0.5f, 0.0f, 0.0f, 0.0f};
  CHECK(bitchord::convolver::NormalizeIr(nl, nr), "single-tap IR normalizes");
  CHECK_NEAR(nl[0], 1.0f, 1e-4, "single-tap IR reaches unity");
  std::vector<float> denseL(1000, 0.1f);
  std::vector<float> denseR(1000, 0.1f);
  CHECK(bitchord::convolver::NormalizeIr(denseL, denseR), "dense IR normalizes");
  double energy = 0.0;
  for (size_t i = 0; i < denseL.size(); ++i) energy += 0.5 * (denseL[i] * denseL[i] + denseR[i] * denseR[i]);
  CHECK_NEAR(std::sqrt(energy), 1.0f, 1e-3, "dense IR has unit energy");
  std::vector<float> capL = {2.0f};
  std::vector<float> capR = {0.2f};
  CHECK(bitchord::convolver::NormalizeIr(capL, capR), "sparse IR normalizes");
  CHECK_NEAR(capL[0], 1.0f, 1e-4, "sparse IR peak is capped at 1.0");
}

static void TestStereoWavAndCapLength() {
  // 8 kHz, 3 seconds long -> capped to 2 seconds after loading.
  const int rate = 8000;
  const int inFrames = rate * 3;
  std::vector<float> l(inFrames);
  std::vector<float> r(inFrames);
  for (int i = 0; i < inFrames; ++i) {
    l[i] = (i == 0 ? 0.8f : 0.0f) + 0.1f * std::sin(i * 0.01f);
    r[i] = (i == 0 ? -0.4f : 0.0f) + 0.05f * std::cos(i * 0.02f);
  }
  PartitionedConvolver conv(rate);
  const int loaded = conv.LoadImpulse(l.data(), r.data(), inFrames, rate);
  CHECK(loaded == rate, "IR length is capped at 1 second by default");
  conv.SetMaxIrSeconds(2.0f);
  const int loadedLong = conv.LoadImpulse(l.data(), r.data(), inFrames, rate);
  CHECK(loadedLong == MaxIrFramesForRate(rate), "IR length is capped at 2 seconds on request");
  CHECK(loadedLong == rate * kMaxIrSeconds, "cap constant matches 2 seconds");

  // Also via WAV decode: declared frames are capped before allocation.
  std::vector<std::vector<float>> channels = {l, r};
  auto wav = BuildWavFloat32(channels, rate);
  WavIr decoded;
  CHECK(DecodeWav(wav.data(), wav.size(), decoded), "3-second stereo float WAV decodes");
  CHECK(decoded.left.size() == static_cast<size_t>(rate * kMaxIrSeconds) + 64,
        "decoded frames are capped before resampling");
  CHECK(decoded.channels == 2, "stereo channel count");
  CHECK(decoded.right[100] == channels[1][100], "right channel decoded separately");
}

static void TestWavDecodeFormats() {
  // 16-bit stereo.
  std::vector<int16_t> l = {0, 16384, -32768, 32767};
  std::vector<int16_t> r = {32767, 0, 0, -16384};
  auto wav = BuildWavPcm16({l, r}, 44100);
  WavIr out;
  CHECK(DecodeWav(wav.data(), wav.size(), out), "PCM16 stereo decodes");
  CHECK(out.sampleRate == 44100 && out.channels == 2 && out.left.size() == 4, "PCM16 header values");
  CHECK_NEAR(out.left[1], 0.5f, 1e-4, "PCM16 scale");
  CHECK_NEAR(out.left[2], -1.0f, 1e-4, "PCM16 negative full scale");
  CHECK_NEAR(out.right[0], 32767 / 32768.0f, 1e-4, "PCM16 stereo right");

  // Invalid files.
  std::vector<uint8_t> junk = {'R', 'I', 'F', 'F', 0, 0, 0, 0, 'W', 'A', 'V', 'E'};
  CHECK(!DecodeWav(junk.data(), junk.size(), out), "truncated WAV rejected");
  CHECK(!DecodeWav(nullptr, 0, out), "null WAV rejected");

  // Failed load leaves the convolver not ready, and Process is a null pass-through.
  PartitionedConvolver conv(48000);
  CHECK(conv.LoadWavBytes(junk.data(), junk.size()) == 0, "bad WAV load returns 0");
  CHECK(!conv.ready() && conv.latencyFrames() == 0, "failed load leaves no IR");
  std::vector<float> buf = {0.25f, -0.5f, 0.75f, 0.125f};
  const std::vector<float> before = buf;
  conv.Process(buf.data(), 2, 1.0f);
  for (size_t i = 0; i < buf.size(); ++i) CHECK(buf[i] == before[i], "not-ready Process is a null");
}

static void TestSilenceFlushYawAndSanitize() {
  const int rate = 48000;
  const int irLen = 512;
  std::vector<float> ir(irLen, 0.0f);
  ir[0] = 1.0f;
  ir[10] = 0.5f;

  PartitionedConvolver a(rate);
  PartitionedConvolver b(rate);
  CHECK(a.LoadImpulse(ir.data(), nullptr, irLen, rate) == irLen, "load mono IR into a");
  CHECK(b.LoadImpulse(ir.data(), ir.data(), irLen, rate) == irLen, "load stereo IR into b");

  const int frames = 1024;
  std::vector<float> aBuf(static_cast<size_t>(frames) * 2, 0.0f);
  std::vector<float> bBuf(static_cast<size_t>(frames) * 2, 0.0f);
  aBuf[0] = aBuf[1] = 1.0f;
  bBuf[0] = bBuf[1] = 1.0f;
  a.Process(aBuf.data(), frames, 1.0f);

  b.SetYaw(90.0f);
  CHECK_NEAR(b.yawDegrees(), 90.0f, 1e-6, "yaw stored");
  b.SetYaw(1000.0f);
  CHECK_NEAR(b.yawDegrees(), 180.0f, 1e-6, "yaw clamped high");
  b.SetYaw(-1000.0f);
  CHECK_NEAR(b.yawDegrees(), -180.0f, 1e-6, "yaw clamped low");
  b.SetYaw(NAN);
  CHECK_NEAR(b.yawDegrees(), 0.0f, 1e-6, "non-finite yaw becomes 0");
  b.SetYaw(90.0f);
  b.Process(bBuf.data(), frames, 1.0f);
  for (int i = 0; i < frames * 2; ++i) {
    CHECK_NEAR(aBuf[i], bBuf[i], 1e-6, "yaw hook does not change the audio");
  }

  // Zero input -> zero output.
  std::vector<float> zeros(static_cast<size_t>(frames) * 2, 0.0f);
  PartitionedConvolver silent(rate);
  CHECK(silent.LoadImpulse(ir.data(), nullptr, irLen, rate) == irLen, "load into silent");
  silent.Process(zeros.data(), frames, 1.0f);
  for (float v : zeros) CHECK(v == 0.0f, "silence in is silence out");

  // Flush clears the tail: after Clear, zero input stays exactly zero.
  a.Clear();
  std::vector<float> afterClear(static_cast<size_t>(frames) * 2, 0.0f);
  a.Process(afterClear.data(), frames, 1.0f);
  for (float v : afterClear) CHECK(v == 0.0f, "flush leaves no residual tail");

  // NaN/Inf input is sanitized, never propagated.
  std::vector<float> bad(static_cast<size_t>(frames) * 2, 0.0f);
  bad[0] = std::numeric_limits<float>::quiet_NaN();
  bad[1] = std::numeric_limits<float>::infinity();
  bad[2] = -std::numeric_limits<float>::infinity();
  bad[3] = 0.5f;
  a.Process(bad.data(), frames, 1.0f);
  for (float v : bad) CHECK(std::isfinite(v), "NaN/Inf do not propagate");
}

static void TestMixSmoothingAndZeroAllocation() {
  const int rate = 48000;
  // One-sample delay IR: wet and dry differ, so the mix glide is visible.
  std::vector<float> ir(600, 0.0f);
  ir[1] = 1.0f;

  PartitionedConvolver conv(rate);
  CHECK(conv.LoadImpulse(ir.data(), nullptr, 600, rate) == 600, "load IR for mix test");

  const int frames = 4096;
  std::vector<float> buf(static_cast<size_t>(frames) * 2);
  for (int i = 0; i < frames; ++i) {
    buf[2 * i] = 0.25f * std::sin(i * 0.02f);
    buf[2 * i + 1] = 0.20f * std::cos(i * 0.03f);
  }

  // Warm up without counting, then verify the steady-state process path.
  conv.Process(buf.data(), frames, 0.5f);
  conv.Clear();
  const size_t allocsBefore = gAllocations.load(std::memory_order_relaxed);
  for (int rep = 0; rep < 20; ++rep) conv.Process(buf.data(), frames, 0.5f);
  const size_t allocsAfter = gAllocations.load(std::memory_order_relaxed);
  CHECK(allocsAfter == allocsBefore, "Process performs no heap allocations");

  // Mix change is smoothed: first frames stay close to the previous mix.
  conv.Clear();
  std::vector<float> step(static_cast<size_t>(kBlockFrames) * 2, 0.0f);
  for (int i = 0; i < kBlockFrames; ++i) {
    step[2 * i] = 1.0f;
    step[2 * i + 1] = 1.0f;
  }
  conv.Process(step.data(), 1, 1.0f);   // mix stays near 1
  conv.Process(step.data(), kBlockFrames, 0.0f);  // start moving toward 0
  // At the first wet frame the dry path is aligned; a jumped mix would give
  // ~1.0, a held mix ~0.0, and the ~20 ms glide leaves a value in between.
  const float mixed = step[2 * (kBlockFrames - 1)];
  CHECK(mixed > 0.05f && mixed < 0.95f, "mix glides instead of jumping");
}

int main() {
  TestImpulseToIrAndLatency();
  TestMultiPartitionAgreesWithDirectConvolution();
  TestResampleNormalizeAndFloatWav();
  TestStereoWavAndCapLength();
  TestWavDecodeFormats();
  TestSilenceFlushYawAndSanitize();
  TestMixSmoothingAndZeroAllocation();

  if (gFailures == 0) {
    std::printf("PASS impulse_convolver_test (%d checks)\n", gChecks);
    return 0;
  }
  std::printf("FAILED impulse_convolver_test: %d of %d checks failed\n", gFailures, gChecks);
  return 1;
}
