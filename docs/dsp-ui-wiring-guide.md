# DSP stages — UI wiring guide

This guide is for the person wiring the new DSP stages into the UI later. The
stages are **backend only** in this change: there are no Composable changes, no
new string resources and no per-effect controller plumbing.

## How settings flow

1. The UI observes the `AppSettings.<name>` `StateFlow` and writes through the
   matching `AppSettings.set…()` function. Each setter clamps to the documented
   range and persists to `SharedPreferences` under the listed key.
2. `PlaybackService` observes all new flows and calls **one** function,
   `applyDspSettings()`. It builds one immutable `DspSettings` snapshot with
   `AppSettings.dspSettings(bypassAll, widenerEnabled, bypassStereoOnly)` and
   swaps that same snapshot into both ExoPlayer chains (`dspChainA` and
   `dspChainB`). Do not call any renderer or player method per effect; there is
   no per-effect controller function to call.
3. A format change re-configures the existing chain (`configure(sampleRate,
   channelCount)`); no per-block allocation happens. Stereo-only stages pass
   mono, multichannel and Dolby Atmos streams through untouched.
4. All new stages are **off by default**, return before reading a sample when
   inactive, and are bit-exact passthrough when inactive. Parameter changes are
   smoothed. `dspNeedsLimiter` includes every new gain-adding stage.

Settings live in `app/.../data/settings/AppSettings.kt`; the immutable types,
ranges, defaults and the loudness-compensation math are in
`shared/.../playback/dsp/DspSettings.kt`.

## Settings

All values use `Float` where a slider is implied; clamp happens in the setter.
The preference key is the `SharedPreferences` key used by `AppSettings`.

### Crossfeed (BS2B / Meier) — stage id `crossfeed`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `crossfeedEnabled` | `dsp_crossfeed_enabled` | Boolean | false/true | `false` | — | `setCrossfeedEnabled(Boolean)` |
| `crossfeedPreset` | `dsp_crossfeed_preset` | `CrossfeedPreset` enum (`OFF`, `DEFAULT`, `CHU_MOY`, `JAN_MEIER`, `CUSTOM`) | — | `OFF` | — | `setCrossfeedPreset(CrossfeedPreset)` |
| `crossfeedCutoffHz` | `dsp_crossfeed_cutoff_hz` | Float | 300..2000 | 700 | Hz | `setCrossfeedCutoffHz(Float)` |
| `crossfeedLevelDb` | `dsp_crossfeed_level_db` | Float | 1..15 | 4.5 | dB | `setCrossfeedLevelDb(Float)` |

- Presets: Default = 700 Hz / 4.5 dB; Chu Moy = 700 Hz / 6 dB; Jan Meier =
  650 Hz / 9.5 dB. Cutoff and level settings apply only when preset is
  `CUSTOM`; preset values cannot be edited by the custom fields.
- The stage is active only when enabled **and** the preset is not `OFF`.
- It is independent of the existing stereo widener (`spatial_audio` /
  `setSpatialAudio`). Crossfeed and the widener are mutually exclusive:
  crossfeed wins when both are on. The widener stays its own setting and works
  when crossfeed is off/`OFF`.
- The UI should normally show preset chips first and reveal cutoff/level only
  for Custom. Values are smoothed, no restart is needed.

### Loudness compensation — stage id `loudness_compensation`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `loudnessCompEnabled` | `dsp_loudness_comp_enabled` | Boolean | false/true | `false` | — | `setLoudnessCompEnabled(Boolean)` |
| `loudnessCompStrength` | `dsp_loudness_comp_strength` | Float | 0..100 | 0 | % | `setLoudnessCompStrength(Float)` |
| `loudnessCompReference` | `dsp_loudness_comp_reference` | Float | 0..100 | 70 | % of maximum volume | `setLoudnessCompReference(Float)` |

- Inputs are the music stream volume (observed from Android's music-stream
  volume broadcast and the existing `DacVolume` USB-direct path), the player
  volume, and `loudnessCompReference`. The effective level is
  `musicStreamVolume × playerVolume`, compared with the reference fraction.
- Gains are low shelf at 120 Hz and high shelf at 8 kHz, smoothed, and capped
  at **+10 dB bass / +6 dB treble** at 100% strength (treble grows with the
  square of the shortfall). Zero at or above the reference.
- Absolute SPL is unknowable (transducer, coupling, hearing); this is a
  relative approximation based on ISO 226 contour shape. Put a short note in
  the UI that the reference is the user's preferred listening level, not dB
  SPL.
- Computed gains are exposed in status (`loudnessBassGainDb`,
  `loudnessTrebleGainDb`) so the UI can show the current boost.

### Transient designer — stage id `transient_designer`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `transientEnabled` | `dsp_transient_enabled` | Boolean | false/true | `false` | — | `setTransientEnabled(Boolean)` |
| `transientAttack` | `dsp_transient_attack` | Float | −100..+100 | 0 | % | `setTransientAttack(Float)` |
| `transientSustain` | `dsp_transient_sustain` | Float | −100..+100 | 0 | % | `setTransientSustain(Float)` |

- Stereo-linked detection; positive values boost, negative values soften.
  Attack and sustain are independent controls; a stage with both at 0 does
  nothing even when enabled. Sustain is gated at a low level so it does not
  lift the noise floor. Gain is smoothed with a safety cap.

### Sub-harmonic synthesizer — stage id `sub_harmonic`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `subHarmonicEnabled` | `dsp_subharmonic_enabled` | Boolean | false/true | `false` | — | `setSubHarmonicEnabled(Boolean)` |
| `subHarmonicLevel` | `dsp_subharmonic_level` | Float | 0..100 | 35 | % | `setSubHarmonicLevel(Float)` |

- Octave-down generation from the mono 40–120 Hz band with a ~25 Hz safety
  high-pass. Wet mix is capped at `SubHarmonicSettings.MAX_MIX` (0.5) even at
  100%. The stage produces nothing when the input has no low-band content.
- Read `DspStatus.subBassRouteHint` before/while showing this control. It is a
  read-only hint from `AudioRouting.canUsuallyReproduceSubBass(kind)`:
  `true` for wired/USB/HDMI, `false` for phone speaker, Bluetooth (earbuds or
  small speakers) and other. Warn on `false`; do not block the setting.

### Analog warmth — stage id `analog_warmth`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `warmthEnabled` | `dsp_warmth_enabled` | Boolean | false/true | `false` | — | `setWarmthEnabled(Boolean)` |
| `warmthModel` | `dsp_warmth_model` | `WarmthModel` enum (`TUBE`, `TAPE`) | — | `TUBE` | — | `setWarmthModel(WarmthModel)` |
| `warmthDrive` | `dsp_warmth_drive` | Float | 0..100 | 0 | % | `setWarmthDrive(Float)` |
| `warmthTone` | `dsp_warmth_tone` | Float | 0..100 | 50 | % (0 dark, 50 neutral, 100 bright) | `setWarmthTone(Float)` |
| `warmthMix` | `dsp_warmth_mix` | Float | 0..100 | 100 | % wet | `setWarmthMix(Float)` |

- `TUBE`: asymmetric soft saturation (even harmonics); `TAPE`: symmetric soft
  saturation with gentle head bump and high-frequency roll-off.
- 4x oversampling with preallocated polyphase FIR, DC blocker and automatic
  output-gain compensation. Stage is inactive (bit-exact null) when disabled,
  `drivePercent == 0` or `mixPercent == 0`.
- When active on stereo, it reports `latencyFrames = 48` (one block is not
  delayed by the chain; this is reported for status only). Mono/multichannel
  streams pass through with 0 latency.

### Impulse-response convolver — stage id `convolver`

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `convolverEnabled` | `dsp_convolver_enabled` | Boolean | false/true | `false` | — | `setConvolverEnabled(Boolean)` |
| `convolverIrPath` | `dsp_convolver_ir_path` | String | file path (blank = none) | `""` | — | `setConvolverIrPath(String)` |
| `convolverMix` | `dsp_convolver_mix` | Float | 0..100 | 100 | % wet | `setConvolverMix(Float)` |

`ConvolverSettings.allowLongIr` (default `false` in the data class) is set to
`true` by `AppSettings.dspSettings()`. It is not a separate preference key.

- Loads a **user-supplied** WAV impulse response (RIFF/WAVE; PCM 8/16/24/32-bit
  or IEEE float 32/64-bit, mono or stereo,   WAVE_FORMAT_EXTENSIBLE), at most 2 seconds long. The native backend decodes,
  resamples to the playback sample rate, energy-normalizes with one shared
  stereo gain and applies a peak cap. The hard limit is 2 seconds; the active
  cap is 1 second unless `ConvolverSettings.allowLongIr` is `true`.
  `AppSettings.dspSettings()` sets `allowLongIr = true`, so an IR imported by
  the Sound screen (up to 2 s) is used in full. The adaptive guard can later
  cap the active IR to 1 second (see `qualityReductions`).
- Native uniform partitioned-FFT convolver (`bitchord_convolver`), 256-frame
  partitions, allocation-free and lock-free `process()`. While active it
  reports `latencyFrames = 256`; output lags input by 256 frames. Inactive
  (disabled, blank/missing/invalid IR, mix 0, mono/multichannel/Atmos) it is
  bit-exact passthrough with 0 latency. Mix changes are smoothed (~20 ms).
- **No HRIR dataset is bundled** and there is no binaural HRIR mode. The
  `setYaw(degrees)` hook on `ImpulseConvolverProcessor`/`ImpulseConvolverRenderer`
  is reserved for a future clearly-licensed HRIR renderer; today it clamps to
  −180..+180 degrees and does not change the audio. Do not present head
  tracking or binaural controls.
- UI should offer a file picker that writes an absolute path into
  `setConvolverIrPath`. Reloading the same path is skipped unless the path
  changes; changing the file at the same path needs a different path or a
  reconfigure. The stage is stereo-only, like crossfeed/warmth.

### Existing widener (for reference, not new)

| AppSettings flow | Pref key | Type | Range | Default | Unit | Setter |
|---|---|---|---|---|---|---|
| `spatialAudio` | `spatial_audio` | Boolean | false/true | `false` | — | `setSpatialAudio(Boolean)` |

Existing behavior is unchanged, except that crossfeed takes precedence while
enabled and Dolby Atmos still pauses the widener.

## Status

Collect `DspStatusBus.status` (`StateFlow<DspStatus>`) from the app process.
`PlaybackService.applyDspSettings()` publishes a new snapshot after every
settings, route, volume or bypass-mode change.

`DspStatus` fields:

| Field | Meaning |
|---|---|
| `stages: List<StageStatus>` | Fixed-order list, one entry per stage. |
| `stages[i].id` | `"analysis"`, `"karaoke"`, `"equalizer"`, `"loudness_compensation"`, `"transient_designer"`, `"sub_harmonic"`, `"analog_warmth"`, `"convolver"`, `"spatial_widener"`, `"crossfeed"`, `"transition_filter"`, `"loudness_limiter"`. |
| `stages[i].active` | True when this stage is currently changing samples (or is a read-only tap that is enabled, e.g. `analysis`). |
| `stages[i].bypassed` | Logical inverse of `active`; true when inactive or bypassed. |
| `stages[i].latencyFrames` | Stage latency in frames at the current sample rate (0 for bypassed/zero-latency stages; 48 for active stereo analog warmth; 256 for an active stereo convolver with an IR loaded). |
| `stages[i].bypassReason` | Null when active. Otherwise `"bit-perfect"`, `"passthrough"`, `"unsupported format"` (stereo-only stage requested on mono/multichannel/Dolby Atmos) or `"unavailable"` (the stage failed and was disabled for good). |
| `qualityReductions` | Labels of active adaptive quality reductions: `"warmth: 2x oversampling"`, `"convolver: IR capped to 1 s"`. Empty when none. |
| `totalLatencyFrames` | Sum of stage latencies in frames. |
| `bypassReason` | Chain-wide bypass reason: `"bit-perfect"` when any bit-perfect mode is selected, `"passthrough"` when the output path is compressed passthrough (`dspAvailable == false`), otherwise null. |
| `loudnessBassGainDb` | Current computed loudness-compensation low-shelf gain in dB (0 when inactive). |
| `loudnessTrebleGainDb` | Current computed loudness-compensation high-shelf gain in dB (0 when inactive). |
| `subBassRouteHint` | Read-only route hint: true when the active output kind can usually reproduce sub-60 Hz content. |
| `anyStageActive` | True when at least one signal-altering stage is currently active. |
| `stage(id)` | Helper returning the `StageStatus` for a stage id, or null. |

Notes:
- In bit-perfect modes and compressed passthrough every stage reports
  bypassed with the chain-wide reason; the UI can show one "DSP bypassed:
  bit-perfect / passthrough" banner instead of listing every control.
- When the track is Dolby Atmos, stereo-only stages (`spatial_widener`,
  `crossfeed`, `transient_designer`, `sub_harmonic`, `analog_warmth`,
  `convolver`) report bypassed with `"unsupported format"`; loudness
  compensation and EQ are not stereo-only and may still run.
- 16-bit PCM output uses TPDF dither whenever a signal-altering DSP stage is
  active (including a 16-bit source), and whenever a source with more than
  16 bits of precision is reduced to 16-bit. The read-only `analysis` tap is
  not signal-altering and never triggers dither. With a 16-bit source and no
  active signal-altering stage, the 16-bit encode path stays bit-exact.

## String keys the UI will need

No strings were added in this backend change. The Android UI will need keys
in `app/src/main/res/values/strings.xml` (and every `values-*/strings.xml`
locale file — `LocaleStringsTest` fails if a translatable key is missing) and,
if the desktop app is wired later, matching `DesktopStrings` lookups with
English fallbacks.

Existing keys that already cover the widener:

| Key | Current English |
|---|---|
| `spatial_audio` | Spatial audio |
| `spatial_audio_subtitle` | Widens stereo tracks for a more immersive feel |
| `spatial_audio_atmos_subtitle` | Paused for this track — Dolby Atmos is already spatial |
| `pipeline_dsp` | DSP |

Suggested new Android keys (same names as `DesktopStrings` fallback keys):

| Key | Suggested English |
|---|---|
| `dsp_section_title` | DSP effects |
| `dsp_bypass_bit_perfect` | Bypassed in bit-perfect mode |
| `dsp_bypass_passthrough` | Bypassed for passthrough output |
| `dsp_bypass_unsupported_format` | Not available for this audio format |
| `dsp_status_active` | Active |
| `dsp_status_bypassed` | Bypassed |
| `dsp_status_latency` | Latency: %1$d frames |
| `dsp_status_bass_gain` | Bass boost: +%1$.1f dB |
| `dsp_status_treble_gain` | Treble boost: +%1$.1f dB |
| `dsp_crossfeed_title` | Crossfeed |
| `dsp_crossfeed_subtitle` | Blends left and right for headphone listening |
| `dsp_crossfeed_preset_label` | Preset |
| `dsp_crossfeed_preset_off` | Off |
| `dsp_crossfeed_preset_default` | Default (700 Hz, 4.5 dB) |
| `dsp_crossfeed_preset_chu_moy` | Chu Moy (700 Hz, 6 dB) |
| `dsp_crossfeed_preset_jan_meier` | Jan Meier (650 Hz, 9.5 dB) |
| `dsp_crossfeed_preset_custom` | Custom |
| `dsp_crossfeed_cutoff` | Cutoff |
| `dsp_crossfeed_level` | Crossfeed level |
| `dsp_crossfeed_mutual_exclusive` | Turns off the stereo widener while crossfeed is on |
| `dsp_loudness_comp_title` | Loudness compensation |
| `dsp_loudness_comp_subtitle` | Adds bass and treble when listening below your reference level |
| `dsp_loudness_comp_strength` | Strength |
| `dsp_loudness_comp_reference` | Reference level |
| `dsp_loudness_comp_relative_note` | Relative approximation; absolute loudness depends on your headphones |
| `dsp_transient_title` | Transient designer |
| `dsp_transient_subtitle` | Shapes attack and sustain of drums and plucks |
| `dsp_transient_attack` | Attack |
| `dsp_transient_sustain` | Sustain |
| `dsp_subharmonic_title` | Sub-harmonic bass |
| `dsp_subharmonic_subtitle` | Synthesizes an octave below low bass notes |
| `dsp_subharmonic_level` | Level |
| `dsp_subharmonic_route_warning` | Your current output may not reproduce sub-bass |
| `dsp_warmth_title` | Analog warmth |
| `dsp_warmth_subtitle` | Tube or tape saturation with oversampling |
| `dsp_warmth_model_label` | Model |
| `dsp_warmth_model_tube` | Tube |
| `dsp_warmth_model_tape` | Tape |
| `dsp_warmth_drive` | Drive |
| `dsp_warmth_tone` | Tone |
| `dsp_warmth_mix` | Dry/wet mix |
| `dsp_convolver_title` | Impulse response |
| `dsp_convolver_subtitle` | Convolve playback with a WAV impulse response |
| `dsp_convolver_ir_path` | Impulse response file |
| `dsp_convolver_mix` | Dry/wet mix |
| `dsp_convolver_no_hrir_note` | No bundled HRIR set; binaural HRIR mode is not available |

## Platform and capability notes

- **Android only in this change**: the new settings live in the Android
  `app` module's `AppSettings` and are applied by `PlaybackService`. The
  desktop/macOS `DesktopAudioEngine` and the TV module do not use these new
  stages yet; `DesktopStrings` keys are listed above only for future wiring.
  Do not present these controls on desktop/macOS until that engine is ported.
- **Capability-dependent controls**:
  - `subBassRouteHint` depends on `AudioOutputStatus.routeKind`; warn on small
    speakers/earbuds but allow the user to keep the setting.
  - Loudness compensation depends on the music stream volume path and player
    volume; on USB direct output the existing `DacVolume` collector feeds it.
  - Bit-perfect modes and compressed passthrough force every stage bypassed
    and show the chain-wide bypass reason.
  - Mono, multichannel and Dolby Atmos bypass stereo-only stages; show the
    per-stage `"unsupported format"` reason where useful.
  - All settings are stereo/DSP dependent: changes require an active float
    playback path and are applied on the next `applyDspSettings()` snapshot.
- **No UI restriction** on most ranges beyond the clamp; the loudness
  reference is a 0..100% of the volume scale (not dB), and warmth tone is
  0..100% with 50 neutral.
