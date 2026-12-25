/*
 * Native partitioned-FFT impulse-response convolver for BitChord.
 *
 * Copyright (C) 2026 Kushagra Singh / BitChord contributors.
 * GPL-3.0-or-later, with the rest of BitChord.
 *
 * FFT: Signalsmith Linear SimpleFFT (MIT). See docs/THIRD_PARTY.md.
 */

#include "convolver/impulse_convolver.h"

#include "signalsmith-linear/fft.h"

#include <algorithm>
#include <cmath>
#include <complex>
#include <cstring>
#include <limits>
#include <utility>

namespace bitchord::convolver {

namespace {

constexpr double kPi = 3.14159265358979323846;

// Energy-normalized IRs are capped at full scale, so even a sparse or
// single-channel IR can never ask for peaks above 0 dBFS.
constexpr float kMaxIrPeak = 1.0f;

inline uint16_t ReadU16(const uint8_t* p) {
  return static_cast<uint16_t>(p[0]) | (static_cast<uint16_t>(p[1]) << 8);
}

inline uint32_t ReadU32(const uint8_t* p) {
  return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
         (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}

inline float FlushSmall(float v) {
  if (!std::isfinite(v)) return 0.0f;
  if (std::fabs(v) < 1e-20f) return 0.0f;
  return v;
}

inline float DecodeSample(const uint8_t* p, uint16_t format, uint16_t bits) {
  if (format == 3) {
    if (bits == 32) {
      uint32_t raw = ReadU32(p);
      float v;
      std::memcpy(&v, &raw, sizeof(v));
      return std::isfinite(v) ? v : 0.0f;
    }
    if (bits == 64) {
      uint64_t raw = static_cast<uint64_t>(ReadU32(p)) |
                     (static_cast<uint64_t>(ReadU32(p + 4)) << 32);
      double v;
      std::memcpy(&v, &raw, sizeof(v));
      if (!std::isfinite(v)) return 0.0f;
      const double clamped = std::max(-1.0, std::min(1.0, v));
      return static_cast<float>(clamped);
    }
    return 0.0f;
  }
  // PCM.
  switch (bits) {
    case 8:
      return (static_cast<int>(p[0]) - 128) / 128.0f;
    case 16: {
      const int16_t v = static_cast<int16_t>(ReadU16(p));
      return v / 32768.0f;
    }
    case 24: {
      int32_t v = static_cast<int32_t>(p[0]) | (static_cast<int32_t>(p[1]) << 8) |
                  (static_cast<int32_t>(p[2]) << 16);
      if (v & 0x800000) v |= ~0xFFFFFF;
      return v / 8388608.0f;
    }
    case 32: {
      const int32_t v = static_cast<int32_t>(ReadU32(p));
      return static_cast<float>(v / 2147483648.0);
    }
    default:
      return 0.0f;
  }
}

}  // namespace

int MaxIrFramesForRate(int sampleRate) {
  const int rate = std::max(1, sampleRate);
  return rate * kMaxIrSeconds;
}

bool DecodeWav(const uint8_t* data, size_t size, WavIr& out) {
  out = WavIr{};
  if (data == nullptr || size < 12) return false;
  if (std::memcmp(data, "RIFF", 4) != 0 || std::memcmp(data + 8, "WAVE", 4) != 0) return false;

  uint16_t format = 0;
  uint16_t channels = 0;
  uint16_t bits = 0;
  uint16_t blockAlign = 0;
  uint32_t rate = 0;
  const uint8_t* pcmData = nullptr;
  size_t pcmSize = 0;
  bool haveFmt = false;
  bool haveData = false;

  size_t pos = 12;
  while (pos + 8 <= size) {
    const uint8_t* id = data + pos;
    uint32_t chunkSize = ReadU32(data + pos + 4);
    const size_t body = pos + 8;
    if (chunkSize > size - body) chunkSize = static_cast<uint32_t>(size - body);

    if (std::memcmp(id, "fmt ", 4) == 0) {
      if (chunkSize < 16) return false;
      const uint16_t tag = ReadU16(data + body);
      channels = ReadU16(data + body + 2);
      rate = ReadU32(data + body + 4);
      blockAlign = ReadU16(data + body + 12);
      bits = ReadU16(data + body + 14);
      if (tag == 0xFFFE) {
        if (chunkSize < 40) return false;
        format = ReadU16(data + body + 24);
      } else {
        format = tag;
      }
      haveFmt = true;
    } else if (std::memcmp(id, "data", 4) == 0) {
      pcmData = data + body;
      pcmSize = chunkSize;
      haveData = true;
    }

    const size_t next = body + chunkSize + (chunkSize & 1u);
    if (next <= pos) break;
    pos = next;
    if (haveFmt && haveData) break;
  }

  if (!haveFmt || !haveData || pcmData == nullptr || rate == 0) return false;
  if (channels < 1 || channels > 2) return false;
  if (format == 1) {
    if (bits != 8 && bits != 16 && bits != 24 && bits != 32) return false;
  } else if (format == 3) {
    if (bits != 32 && bits != 64) return false;
  } else {
    return false;
  }

  const int bytesPerSample = bits / 8;
  const size_t frameBytes = static_cast<size_t>(bytesPerSample) * channels;
  if (frameBytes == 0) return false;
  if (blockAlign != 0 && blockAlign < frameBytes) return false;

  const size_t declaredFrames = pcmSize / frameBytes;
  if (declaredFrames == 0) return false;

  // Decode at most the cap plus resampler margins; anything beyond cannot
  // affect a capped IR and must not allocate.
  const size_t inputCap = static_cast<size_t>(MaxIrFramesForRate(static_cast<int>(rate))) +
                          2 * static_cast<size_t>(kResampleHalfWidth);
  const size_t frames = std::min(declaredFrames, inputCap);

  out.left.resize(frames);
  out.right.resize(frames);
  for (size_t i = 0; i < frames; ++i) {
    const uint8_t* frame = pcmData + i * frameBytes;
    const float l = FlushSmall(DecodeSample(frame, format, bits));
    out.left[i] = l;
    if (channels == 2) {
      out.right[i] = FlushSmall(DecodeSample(frame + bytesPerSample, format, bits));
    } else {
      out.right[i] = l;
    }
  }
  out.sampleRate = static_cast<int>(rate);
  out.channels = channels;
  return true;
}

void ResampleIr(const std::vector<float>& in, int inRate, int outRate, std::vector<float>& out) {
  out.clear();
  if (in.empty() || inRate <= 0 || outRate <= 0) return;

  const size_t maxOut = static_cast<size_t>(MaxIrFramesForRate(outRate));
  if (inRate == outRate) {
    out = in;
    if (out.size() > maxOut) out.resize(maxOut);
    return;
  }

  const double step = static_cast<double>(inRate) / static_cast<double>(outRate);
  size_t outFrames = static_cast<size_t>(std::llround(static_cast<double>(in.size()) * outRate / inRate));
  if (outFrames < 1) outFrames = 1;
  if (outFrames > maxOut) outFrames = maxOut;
  out.assign(outFrames, 0.0f);

  const double cutoff = std::min(1.0, static_cast<double>(outRate) / static_cast<double>(inRate));
  const long long inFrames = static_cast<long long>(in.size());
  const int half = kResampleHalfWidth;

  for (size_t o = 0; o < outFrames; ++o) {
    const double pos = static_cast<double>(o) * step;
    const long long center = static_cast<long long>(std::floor(pos));
    double sum = 0.0;
    double weightSum = 0.0;
    for (long long n = center - half + 1; n <= center + half; ++n) {
      const double x = pos - static_cast<double>(n);
      if (x <= -half || x >= half) continue;
      const double u = 0.5 * x / half + 0.5;
      const double window = 0.35875 - 0.48829 * std::cos(2.0 * kPi * u) +
                            0.14128 * std::cos(4.0 * kPi * u) -
                            0.01168 * std::cos(6.0 * kPi * u);
      const double arg = cutoff * x;
      const double sinc = std::fabs(arg) < 1e-12 ? 1.0 : std::sin(kPi * arg) / (kPi * arg);
      const double weight = cutoff * sinc * window;
      if (n >= 0 && n < inFrames) sum += weight * static_cast<double>(in[static_cast<size_t>(n)]);
      weightSum += weight;
    }
    if (weightSum > 1e-12) {
      const double v = sum / weightSum;
      out[o] = std::isfinite(v) ? static_cast<float>(v) : 0.0f;
    }
  }
}

bool NormalizeIr(std::vector<float>& left, std::vector<float>& right) {
  if (left.empty()) return false;
  if (right.size() != left.size()) right.resize(left.size(), 0.0f);

  double energy = 0.0;
  float peak = 0.0f;
  for (size_t i = 0; i < left.size(); ++i) {
    if (!std::isfinite(left[i])) left[i] = 0.0f;
    if (!std::isfinite(right[i])) right[i] = 0.0f;
    const double l = left[i];
    const double r = right[i];
    energy += 0.5 * (l * l + r * r);
    peak = std::max(peak, std::fabs(left[i]));
    peak = std::max(peak, std::fabs(right[i]));
  }
  if (!std::isfinite(energy) || energy <= 1e-24 || !std::isfinite(peak) || peak <= 1e-12f) {
    return false;
  }

  // Energy (RMS) normalization: convolving white noise with this IR keeps its
  // RMS level, instead of letting a long decaying IR raise it by 10+ dB the
  // way peak normalization did. One shared gain keeps stereo balance.
  double gain = 1.0 / std::sqrt(energy);
  if (peak * gain > kMaxIrPeak) gain = kMaxIrPeak / peak;
  const float gainF = static_cast<float>(gain);
  for (size_t i = 0; i < left.size(); ++i) {
    left[i] = FlushSmall(left[i] * gainF);
    right[i] = FlushSmall(right[i] * gainF);
  }
  return true;
}

struct PartitionedConvolver::Impl {
  using Complex = std::complex<float>;
  static constexpr int B = kBlockFrames;
  static constexpr int N = kFftSize;

  explicit Impl(int rate)
      : sampleRate(std::max(1, rate)),
        fft(static_cast<size_t>(N)) {
    mixCoef = 1.0f - std::exp(-1.0f / (0.020f * static_cast<float>(sampleRate)));
  }

  int sampleRate;
  bool prepared = false;
  int irFrames = 0;
  int partitions = 0;
  float yaw = 0.0f;
  float maxIrSeconds = kDefaultIrSeconds;
  bool qualityReduced = false;

  signalsmith::linear::SimpleFFT<float> fft;

  std::vector<Complex> irSpecL;
  std::vector<Complex> irSpecR;
  std::vector<Complex> histL;
  std::vector<Complex> histR;
  std::vector<Complex> timeBuf;
  std::vector<Complex> accL;
  std::vector<Complex> accR;
  std::vector<Complex> invL;
  std::vector<Complex> invR;
  std::vector<float> tailL;
  std::vector<float> tailR;

  std::vector<float> inL;
  std::vector<float> inR;
  int inFill = 0;

  std::vector<float> dryL;
  std::vector<float> dryR;
  int dryPos = 0;

  std::vector<float> outL;
  std::vector<float> outR;
  int outRead = 0;
  int outWrite = 0;
  int outCount = 0;

  int histPos = 0;
  float mix = 1.0f;
  float mixCoef = 0.0f;

  bool Prepare(std::vector<float>&& left, std::vector<float>&& right) {
    if (left.empty() || left.size() != right.size()) return false;
    irFrames = static_cast<int>(left.size());
    partitions = (irFrames + B - 1) / B;
    if (partitions < 1) partitions = 1;

    const size_t bins = static_cast<size_t>(partitions) * N;
    irSpecL.assign(bins, Complex{0.0f, 0.0f});
    irSpecR.assign(bins, Complex{0.0f, 0.0f});
    histL.assign(bins, Complex{0.0f, 0.0f});
    histR.assign(bins, Complex{0.0f, 0.0f});
    timeBuf.assign(N, Complex{0.0f, 0.0f});
    accL.assign(N, Complex{0.0f, 0.0f});
    accR.assign(N, Complex{0.0f, 0.0f});
    invL.assign(N, Complex{0.0f, 0.0f});
    invR.assign(N, Complex{0.0f, 0.0f});
    tailL.assign(B, 0.0f);
    tailR.assign(B, 0.0f);
    inL.assign(B, 0.0f);
    inR.assign(B, 0.0f);
    dryL.assign(B, 0.0f);
    dryR.assign(B, 0.0f);
    outL.assign(static_cast<size_t>(2 * B), 0.0f);
    outR.assign(static_cast<size_t>(2 * B), 0.0f);

    for (int k = 0; k < partitions; ++k) {
      const int start = k * B;
      const int count = std::min(B, irFrames - start);
      std::fill(timeBuf.begin(), timeBuf.end(), Complex{0.0f, 0.0f});
      for (int i = 0; i < count; ++i) timeBuf[i] = Complex{left[static_cast<size_t>(start + i)], 0.0f};
      fft.fft(timeBuf.data(), &irSpecL[static_cast<size_t>(k) * N]);

      std::fill(timeBuf.begin(), timeBuf.end(), Complex{0.0f, 0.0f});
      for (int i = 0; i < count; ++i) timeBuf[i] = Complex{right[static_cast<size_t>(start + i)], 0.0f};
      fft.fft(timeBuf.data(), &irSpecR[static_cast<size_t>(k) * N]);
    }

    prepared = true;
    mix = 1.0f;
    ResetStreamingState();
    return true;
  }

  void ResetStreamingState() {
    std::fill(histL.begin(), histL.end(), Complex{0.0f, 0.0f});
    std::fill(histR.begin(), histR.end(), Complex{0.0f, 0.0f});
    std::fill(tailL.begin(), tailL.end(), 0.0f);
    std::fill(tailR.begin(), tailR.end(), 0.0f);
    std::fill(inL.begin(), inL.end(), 0.0f);
    std::fill(inR.begin(), inR.end(), 0.0f);
    std::fill(dryL.begin(), dryL.end(), 0.0f);
    std::fill(dryR.begin(), dryR.end(), 0.0f);
    std::fill(outL.begin(), outL.end(), 0.0f);
    std::fill(outR.begin(), outR.end(), 0.0f);
    inFill = 0;
    dryPos = 0;
    histPos = 0;
    // Start with B frames of silence in the output ring, so the steady-state
    // latency is always B frames regardless of the caller's block size.
    outRead = 0;
    outWrite = B;
    outCount = B;
  }

  void ProcessBlock() {
    // Adaptive quality reduction: stop convolving IR partitions beyond the
    // first second. History still cycles through every allocated slot, so
    // truncating the IR is a plain loop bound change with no allocation.
    int activePartitions = partitions;
    if (qualityReduced) {
      const int oneSecond = std::max(1, (sampleRate + B - 1) / B);
      if (activePartitions > oneSecond) activePartitions = oneSecond;
    }

    // Forward FFT of the new input block, stored at histPos.
    std::fill(timeBuf.begin(), timeBuf.end(), Complex{0.0f, 0.0f});
    for (int i = 0; i < B; ++i) timeBuf[i] = Complex{inL[i], 0.0f};
    fft.fft(timeBuf.data(), &histL[static_cast<size_t>(histPos) * N]);

    std::fill(timeBuf.begin(), timeBuf.end(), Complex{0.0f, 0.0f});
    for (int i = 0; i < B; ++i) timeBuf[i] = Complex{inR[i], 0.0f};
    fft.fft(timeBuf.data(), &histR[static_cast<size_t>(histPos) * N]);

    std::fill(accL.begin(), accL.end(), Complex{0.0f, 0.0f});
    std::fill(accR.begin(), accR.end(), Complex{0.0f, 0.0f});

    for (int k = 0; k < activePartitions; ++k) {
      int slot = histPos - k;
      if (slot < 0) slot += partitions;
      const Complex* xL = &histL[static_cast<size_t>(slot) * N];
      const Complex* xR = &histR[static_cast<size_t>(slot) * N];
      const Complex* hL = &irSpecL[static_cast<size_t>(k) * N];
      const Complex* hR = &irSpecR[static_cast<size_t>(k) * N];
      for (int n = 0; n < N; ++n) {
        accL[n] += xL[n] * hL[n];
        accR[n] += xR[n] * hR[n];
      }
    }

    // SimpleFFT's inverse is unnormalized: scale by 1/N.
    fft.ifft(accL.data(), invL.data());
    fft.ifft(accR.data(), invR.data());
    const float invN = 1.0f / static_cast<float>(N);

    const int ringSize = 2 * B;
    for (int i = 0; i < B; ++i) {
      const float yL = FlushSmall(invL[i].real() * invN + tailL[i]);
      const float yR = FlushSmall(invR[i].real() * invN + tailR[i]);
      tailL[i] = FlushSmall(invL[i + B].real() * invN);
      tailR[i] = FlushSmall(invR[i + B].real() * invN);
      outL[outWrite] = yL;
      outR[outWrite] = yR;
      if (++outWrite == ringSize) outWrite = 0;
      ++outCount;
    }

    if (++histPos == partitions) histPos = 0;
  }
};

PartitionedConvolver::PartitionedConvolver(int sampleRate)
    : impl_(std::make_unique<Impl>(sampleRate)) {}

PartitionedConvolver::~PartitionedConvolver() = default;

int PartitionedConvolver::LoadWavBytes(const uint8_t* data, size_t size) {
  if (!impl_) return 0;
  impl_->prepared = false;
  impl_->irFrames = 0;
  WavIr wav;
  if (!DecodeWav(data, size, wav)) return 0;
  if (wav.channels == 2 && wav.right.size() == wav.left.size()) {
    return LoadImpulse(wav.left.data(), wav.right.data(), static_cast<int>(wav.left.size()), wav.sampleRate);
  }
  return LoadImpulse(wav.left.data(), nullptr, static_cast<int>(wav.left.size()), wav.sampleRate);
}

int PartitionedConvolver::LoadImpulse(const float* left, const float* right, int frames, int sourceRate) {
  if (!impl_) return 0;
  impl_->prepared = false;
  impl_->irFrames = 0;
  if (left == nullptr || frames <= 0 || sourceRate <= 0) return 0;

  size_t count = static_cast<size_t>(frames);
  const size_t inputCap = static_cast<size_t>(MaxIrFramesForRate(sourceRate)) +
                          2 * static_cast<size_t>(kResampleHalfWidth);
  if (count > inputCap) count = inputCap;

  std::vector<float> l(count);
  for (size_t i = 0; i < count; ++i) l[i] = std::isfinite(left[i]) ? left[i] : 0.0f;

  std::vector<float> rl;
  std::vector<float> rr;
  ResampleIr(l, sourceRate, impl_->sampleRate, rl);
  if (right != nullptr) {
    std::vector<float> r(count);
    for (size_t i = 0; i < count; ++i) r[i] = std::isfinite(right[i]) ? right[i] : 0.0f;
    ResampleIr(r, sourceRate, impl_->sampleRate, rr);
  } else {
    rr = rl;
  }

  if (rl.empty() || rl.size() != rr.size()) return 0;
  // Active IR length cap (1 s by default, 2 s on request).
  const size_t cap = static_cast<size_t>(std::max(1, static_cast<int>(
      std::llround(static_cast<double>(impl_->sampleRate) * impl_->maxIrSeconds))));
  if (rl.size() > cap) {
    rl.resize(cap);
    rr.resize(cap);
  }
  if (!NormalizeIr(rl, rr)) return 0;
  if (!impl_->Prepare(std::move(rl), std::move(rr))) {
    impl_->prepared = false;
    impl_->irFrames = 0;
    return 0;
  }
  return impl_->irFrames;
}

int PartitionedConvolver::latencyFrames() const {
  return impl_ && impl_->prepared ? kBlockFrames : 0;
}

int PartitionedConvolver::irFrames() const {
  return impl_ && impl_->prepared ? impl_->irFrames : 0;
}

bool PartitionedConvolver::ready() const {
  return impl_ && impl_->prepared;
}

void PartitionedConvolver::SetMaxIrSeconds(float seconds) {
  if (!impl_) return;
  if (!std::isfinite(seconds)) seconds = kDefaultIrSeconds;
  impl_->maxIrSeconds = std::max(0.1f, std::min(static_cast<float>(kMaxIrSeconds), seconds));
}

void PartitionedConvolver::SetQualityReduced(bool reduced) {
  if (!impl_) return;
  impl_->qualityReduced = reduced;
}

void PartitionedConvolver::Clear() {
  if (!impl_ || !impl_->prepared) return;
  impl_->ResetStreamingState();
}

void PartitionedConvolver::Process(float* interleaved, int frames, float targetMix) {
  if (impl_ == nullptr || !impl_->prepared || interleaved == nullptr || frames <= 0) return;
  Impl& m = *impl_;
  if (!std::isfinite(targetMix)) targetMix = m.mix;
  targetMix = std::max(0.0f, std::min(1.0f, targetMix));

  const int ringSize = 2 * kBlockFrames;
  for (int f = 0; f < frames; ++f) {
    const int idx = 2 * f;
    const float dryInL = FlushSmall(interleaved[idx]);
    const float dryInR = FlushSmall(interleaved[idx + 1]);

    // Dry is delayed by the same B frames as the wet path, so a partial mix
    // stays aligned and does not comb.
    const float alignedDryL = m.dryL[m.dryPos];
    const float alignedDryR = m.dryR[m.dryPos];
    m.dryL[m.dryPos] = dryInL;
    m.dryR[m.dryPos] = dryInR;
    if (++m.dryPos == kBlockFrames) m.dryPos = 0;

    m.inL[m.inFill] = dryInL;
    m.inR[m.inFill] = dryInR;
    if (++m.inFill == kBlockFrames) {
      m.ProcessBlock();
      m.inFill = 0;
    }

    const float wetL = m.outL[m.outRead];
    const float wetR = m.outR[m.outRead];
    if (++m.outRead == ringSize) m.outRead = 0;
    --m.outCount;

    m.mix += (targetMix - m.mix) * m.mixCoef;
    if (!std::isfinite(m.mix)) m.mix = targetMix;
    m.mix = std::max(0.0f, std::min(1.0f, m.mix));
    // Constant-power wet/dry law: the dry and wet paths are uncorrelated, so
    // their gains follow cos/sin (sqrt form) and a 50% mix loses 3 dB on each
    // instead of summing to +6 dB the way a linear crossfade could.
    const float dryGain = std::sqrt(1.0f - m.mix);
    const float wetGain = std::sqrt(m.mix);

    interleaved[idx] = FlushSmall(alignedDryL * dryGain + wetL * wetGain);
    interleaved[idx + 1] = FlushSmall(alignedDryR * dryGain + wetR * wetGain);
  }
}

void PartitionedConvolver::SetYaw(float degrees) {
  if (!impl_) return;
  if (!std::isfinite(degrees)) degrees = 0.0f;
  impl_->yaw = std::max(-180.0f, std::min(180.0f, degrees));
}

float PartitionedConvolver::yawDegrees() const {
  return impl_ ? impl_->yaw : 0.0f;
}

}  // namespace bitchord::convolver
