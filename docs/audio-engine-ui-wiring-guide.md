# Audio engine — UI wiring guide

This guide is for the person wiring the per-headphone audio engine and the DSP
stages into the Android UI. It is documentation only: no UI code, Composable or
string resource is changed here. For DSP setting types, ranges and per-effect
behavior, see [dsp-ui-wiring-guide.md](dsp-ui-wiring-guide.md).

## Where the data comes from

- `AudioEngineController` exposes `state: StateFlow<AudioEngineState>`.
- The controller is private in `PlaybackService` (`engineController`). There is
  no public accessor today. The service needs one bridge for the UI: a
  read-only `StateFlow<AudioEngineState>` plus forwarding functions for the
  intents below. Do not build a second controller or write engine preferences
  directly.
- The controller is the only path to the per-headphone EQ tuning. It owns the
  AutoEQ baseline, live tonal analysis, AutoEQ policy and per-device learner,
  and feeds both players through `attachTuningApplier`.
- The controller publishes a new state after lifecycle, device, runtime,
  intent or analysis changes. Its ticker calls `refreshRuntime()` every 2 s.
- DSP stage controls and status are separate: settings use the
  `AppSettings.dsp*` flows, and live stage status comes from
  `DspStatusBus.status: StateFlow<DspStatus>`. See the DSP guide.
- `AudioEngineController` persists its own settings in the private
  `audio_engine` `SharedPreferences` file (`auto_eq_enabled`, `auto_strength`,
  `auto_range_db`, `auto_target`, `song_adaptation_enabled`,
  `learned_taste_enabled`, `manual_profile_<deviceKey>`,
  `device_effects_<deviceKey>`, `device_effects_global`,
  `device_effects_car_active`). `device_effects_<deviceKey>` is a per-device
  effect profile (widener, crossfeed, room/convolver, Auto-EQ on/intensity/range)
  written as versioned text; car outputs get conservative defaults the first
  time they are active and the user's edits inside a car stay in that car's
  profile, never in the global defaults. While a car profile overrides the
  global values, `device_effects_global` keeps the pre-car snapshot and
  `device_effects_car_active` is true, so a restart inside a car can still
  restore the user's normal settings. Treat these as
  controller-owned; change them only through the intents. A missing
  `auto_eq_enabled` reads as `false` (Auto-EQ off until switched on); missing
  `auto_strength` reads as `60f`; missing `learned_taste_enabled` reads as
  `true`; missing `song_adaptation_enabled` follows `auto_eq_enabled`.

## 1. `AudioEngineState` fields

Top-level fields of `AudioEngineState`:

| Field | Type | Default / empty value | Meaning and UI use |
|---|---|---|---|
| `activeDevice` | `ActiveDeviceState?` | `null` | Output device the engine resolved, or `null` before the first device resolution. Show the device name and category. |
| `autoEqMatch` | `AutoEqMatchState?` | `null` | Current AutoEQ match or manual selection. `null` before a device is known; otherwise a state object, often with `applied = false` when there is no usable match. |
| `tonalSummary` | `TonalSummaryState` | `smoothedVectorDb = emptyList()`, `available = false` | Smoothed live tonal vector and whether an analysis window has been accepted. Use for a live tonal display. |
| `learnedTaste` | `LearnedTasteState` | `active = false`, counts 0, confidence 0 | Per-device learner status. Use for the Learned taste row and reset button. |
| `pcm` | `PcmOutputState` | `opened = false`, encoding `"not opened"`, other flags false, reasons `null` | What the output actually opened and whether DSP/EQ/analysis are bypassed. |
| `spatial` | `SpatialState` | all flags false, gain 0 | Read-only platform spatial availability and legacy widener/crossfeed state. No control is driven from these fields. |
| `engineBypassReason` | `String?` | `null` | `null` when active; `"bypassed: bit-perfect"` or `"bypassed: compressed passthrough"` when bypassed. The controller can fall back to `"bypassed"` if a probe reports bypass with no reason. |
| `autoEqEnabled` | `Boolean` | `true` in the state default; persisted value defaults to `false` | Persisted AutoEQ toggle. A fresh install has Auto-EQ off until the listener turns it on. Bind the switch to this field and send `setAutoEqEnabled`. |
| `autoStrengthPercent` | `Float` | `60f` | AutoEQ live intensity, 0..100 (percent). Bind the slider to this field and send `setAutoStrength`. |
| `autoRangeDb` | `Float` | `3f` | Live AutoEQ range cap in dB, 1..6. Bind the slider to this field and send `setAutoRangeDb`. |
| `autoTarget` | `AutoEqTarget` | `AutoEqTarget.NEUTRAL` | Target curve for the live song layer (`NEUTRAL`, `WARM`, `BRIGHT`, `BASSY`, `BY_STYLE`). Send `setAutoTarget`. |
| `autoCategory` | `AutoEqCategory` | `AutoEqCategory.HEADPHONES` | Target family for the active output category: `HEADPHONES`, `SPEAKER` (built-in speaker) or `CAR` (`CAR_BLUETOOTH`, `CAR_PROJECTION`). The category house curve is added on top of the target/style curve; car defaults to a 2 dB range cap. Read-only. |
| `autoEqActivity` | `AutoEqActivity` | `AutoEqActivity()` | Observable "why is nothing changing?" state for the live layer: `reason`, `smoothedTonalDb`, `targetDb`, `rawOffsetsDb`, `finalOffsetsDb`, `pendingWindows`, `consecutiveWindowsOverThreshold`, `timeSinceLastChangeMs`, `style`, `styleConfidence`, `targetChoice`, `category`, `intensityPercent`, `rangeDb`, `compareActive` and `statusText`. Read-only. |
| `learnedTasteEnabled` | `Boolean` | `true` | Persisted Learned taste toggle. Bind the switch to this field and send `setLearnedTasteEnabled`. |
| `autoEqBaselineBands` | `List<EqBand>` | `emptyList()` | Read-only AutoEQ baseline bands for the active device; empty when Auto-EQ is off or no profile is applied. |
| `effectiveEq` | `EffectiveEq` | `EffectiveEq()` | The composed four-layer curve (headphone correction, user, song adaptation, learned taste) and its pre-amp. Read-only; the same value is on `AudioEngineBus.effectiveEq`. |

Derived property:

| Property | Type | Meaning and UI use |
|---|---|---|
| `isBypassed` | `Boolean` | `engineBypassReason != null`. Use it to disable or grey the AutoEQ, Learned taste and tonal controls and show the bypass banner. |

### `ActiveDeviceState`

| Field | Type | Meaning and UI use |
|---|---|---|
| `displayName` | `String` | Human-readable device name, for example `"WH-1000XM5"`, `"Built-in speaker"` or `"Wired headset"`. |
| `deviceKey` | `String` | Stable per-device key. Pass it to `resetDeviceProfile`. It contains no raw MAC address. Do not show it as the device name. |
| `category` | `DeviceCategory` | One of `BLUETOOTH`, `USB`, `WIRED`, `BUILTIN_SPEAKER`, `OTHER`. Map it to the category strings below; do not show the enum name. |

### `AutoEqMatchState`

| Field | Type | Default | Meaning and UI use |
|---|---|---|---|
| `profileId` | `String?` | `null` | Profile id used for the match or manual pick. Pass it to `pickAutoEqProfile` when the UI has its own selector. |
| `profileName` | `String?` | `null` | Profile display name, for example `"Sony WH-1000XM5"`. Show it in the profile row. |
| `confidence` | `Float` | `0f` | Match confidence in 0..1. Show as `round(confidence * 100)` percent. A manual pick reports `1f`. |
| `manual` | `Boolean` | `false` | `true` when the listener picked the profile by hand (remembered per `deviceKey`). Show the manual badge and offer a way back to automatic matching. |
| `applied` | `Boolean` | `false` | `true` when a profile is currently applied as the device baseline. When `false` but `profileName` is non-null, it is only a suggestion below the auto-apply threshold; do not call it applied. |
| `noMeasuredProfile` | `Boolean` | `false` | `true` for car outputs, which have no measured AutoEQ profile: the baseline is flat and the learner still adapts from the user's adjustments. |

Automatic matching only applies a profile at or above
`AutoEqMatcher.AUTO_APPLY_THRESHOLD` (0.55). A manual pick always applies when
the profile exists. If the catalog is still loading, or no profile matches,
`applied` is `false`.

### `TonalSummaryState`

| Field | Type | Default | Meaning and UI use |
|---|---|---|---|
| `smoothedVectorDb` | `List<Float>` | `emptyList()` | Ten smoothed band levels in dB, relative to their mean. Band centres are 31.5, 63, 125, 250, 500, 1000, 2000, 4000, 8000 and 16000 Hz. Empty when unavailable. Plot it only when `available` is true and the list has 10 values. |
| `available` | `Boolean` | `false` | `true` after a non-silent, playing analysis window is accepted. `false` before enough playback, on silence, on pause, after a track or device change, or while bypassed. |

### `LearnedTasteState`

| Field | Type | Default | Meaning and UI use |
|---|---|---|---|
| `active` | `Boolean` | `false` | `true` when learned corrections are currently applied. It needs Learned taste enabled, enough samples and a prediction. |
| `adjustmentCount` | `Int` | `0` | Number of manual EQ adjustments folded into this device's learner. Show as a count. |
| `confidence` | `Float` | `0f` | Learner confidence in 0..1. Show as `round(confidence * 100)` percent. |

### `PcmOutputState`

| Field | Type | Default | Meaning and UI use |
|---|---|---|---|
| `opened` | `Boolean` | `false` | `true` when the output reports an encoding or sample rate. |
| `encoding` | `String` | `"not opened"` | Actual output encoding. Values include `"Float32"`, `"PCM16"`, `"PCM24"`, `"PCM32"`, `"unknown"`, `"not opened"` and `"PCM (<code>)"`. Localize `"not opened"` and `"unknown"`; show other values as the raw label. |
| `sampleRateHz` | `Int?` | `null` | Actual output sample rate in Hz, or `null` when not known. Show `"Sample rate: %1$d Hz"` only when non-null. |
| `isFloat` | `Boolean` | `false` | `true` when the output is float PCM. |
| `is16Bit` | `Boolean` | `false` | `true` when `encoding == "PCM16"`. |
| `bitPerfect` | `Boolean` | `false` | `true` when a bit-perfect mode is selected. |
| `dspBypassed` | `Boolean` | `false` | `true` when DSP, EQ and analysis are bypassed (bit-perfect mode or compressed passthrough). |
| `bypassReason` | `String?` | `null` | Mirrors `engineBypassReason`: `"bypassed: bit-perfect"`, `"bypassed: compressed passthrough"`, `"bypassed"` or `null`. |

### `SpatialState`

| Field | Type | Default | Meaning and UI use |
|---|---|---|---|
| `spatializerAvailable` | `Boolean` | `false` | Platform spatializer availability (Android 12L+ probe). Status only. |
| `headTrackerAvailable` | `Boolean` | `false` | Platform head-tracker availability. Status only; the engine does no head-tracking processing. |
| `widenerEnabled` | `Boolean` | `false` | Legacy stereo widener is currently active. |
| `crossfeedEnabled` | `Boolean` | `false` | Legacy `SpatialAudioProcessor` crossfeed state. For the new `crossfeed` DSP stage, read `DspStatus.stage("crossfeed")` instead. |
| `crossfeedGain` | `Float` | `0f` | Legacy linear crossfeed amount from that processor. It is not a dB value; do not label it as dB. |

### Bypass values and UI behavior

- `engineBypassReason`, `pcm.bypassReason` and the default of
  `pcm.dspBypassed` use the long `"bypassed: ..."` values above.
- `DspStatus.bypassReason` uses different short values, `"bit-perfect"` and
  `"passthrough"`. Map each field from its own source; do not compare the two
  strings directly.
- While bypassed, the controller skips analysis windows and ignores manual EQ,
  track-completion and volume-drop learner signals. Show one bypass banner and
  grey the AutoEQ, Learned taste and tonal controls. Keep the persisted
  switches and values readable.
- A track or device change resets the tonal vector and marks
  `tonalSummary.available` false.

## 2. Controller methods and intents

### UI intents

These are the state-changing and selection calls the UI may invoke. Send them
through the service bridge; each updates `state` when it finishes.

| Intent | Parameter | Effect | UI notes |
|---|---|---|---|
| `setAutoEqEnabled(enabled)` | `Boolean` | Persists the AutoEQ toggle. Turning it off resets the automatic correction, cancels a glide and decays learned-taste confidence. Turning it on re-runs matching for the active device. | Bind the AutoEQ switch. The result is visible in `autoEqEnabled` and `autoEqMatch`. |
| `setAutoStrength(percent)` | `Float` | Clamps to 0..100, persists it and updates the AutoEQ policy. | Bind the Intensity slider. Values above/below the range are clamped, not rejected. |
| `setAutoRangeDb(db)` | `Float` | Clamps to 1..6 dB, persists it and updates the policy ceiling. Default is 3 dB. | Bind the Range slider. |
| `setAutoTarget(target)` | `AutoEqTarget` | Persists the target choice and updates the policy. | Target chips: Neutral, Warm, Bright, Bassy, By style. |
| `onEffectsChanged()` | none | Saves the active device's current widener, crossfeed, room and Auto-EQ settings into that device's own profile (`device_effects_<deviceKey>`). No-op before a device is known. | Called after any sound-control change while a device is active. |
| `setAutoEqCompare(active)` | `Boolean` | While `true`, the headphone, song and learned layers are turned off (glide 150 ms) so the listener hears the user EQ only. Releasing returns smoothly. | Hold-to-compare button. Also reset to `false` when the screen leaves composition. |
| `setSongAdaptationEnabled(enabled)` | `Boolean` | Toggles only the live song-adaptation layer. When `false` the live offsets are reset. | Optional split control for the live layer; the Sound screen's "Adapt to each song" switch currently sends `setAutoEqEnabled` instead. |
| `pickAutoEqProfile(profileId)` | `String?` | Saves a manual profile for the active `deviceKey` and applies it. Pass `null` to clear the manual pick and return to automatic matching. Does nothing when there is no active device, and ignores an unknown id. | Use ids from `listDeviceProfiles()`. Manual picks are remembered per device and always apply; confidence reads `1f`. |
| `setLearnedTasteEnabled(enabled)` | `Boolean` | Persists the learner toggle and recomputes tuning. Learned offsets apply only when this is true. | Bind the Learned taste switch. `learnedTaste.active` shows whether offsets are currently applied. |
| `resetDeviceProfile(deviceKey)` | `String` | Clears that device's learner model, its in-memory registry entry and its persisted taste file. Recomputes tuning for the active device. | Pass `activeDevice.deviceKey`. There is no confirmation inside the controller; show a confirm dialog in the UI. |
| `listDeviceProfiles()` | none | Returns the current `List<AutoEqProfileSummary>` (`id`, `name`, `source`, `bandCount`). Returns an empty list while the catalog is null or still loading. | Synchronous query, not a `Flow`. Call on screen open and when the catalog may have loaded; show the empty-list string if it stays empty. |

### Service-owned methods (not UI buttons)

The service calls these. The UI must not call them to implement controls.

| Method | Purpose |
|---|---|
| `attachTuningApplier(applier)` | Service hook that gives the combined curve (baseline + AutoEQ correction + learner + user EQ) to both players. |
| `start()` / `close()` | Start or stop the ticker, catalog load and persistence in the service lifecycle. |
| `onActiveDeviceChanged(identity)` | Service signal after the debounced output-device resolution. Resets per-device analysis and loads the learner. |
| `setUserEqLayer(layer, balance)` | Service forwards the 15-band Equalizer layer (mode, grid/advanced bands, preset, enabled) and balance. The UI changes those through the Equalizer controls. |
| `onManualEqChanged(bandsDb)` | Service reports a manual EQ slider/preset change as learner ground truth. |
| `onTrackChanged()` | Service reports a new track; resets the tonal analyser and per-track touch flag. |
| `onTrackEnded(fractionPlayed)` | Service reports track end; a track played at least 60% without EQ touch is a small learner signal. |
| `onOutputVolumeChanged(previous, new)` | Service reports volume drops; counted only within 5 s of an automatic EQ change and at most once per change. |
| `refreshRuntime()` | Re-reads PCM, bit-perfect and spatial probes. The controller also calls it on its 2 s tick and on runtime notifications. |

`AudioEngineController.BANDS` is 10, `MAX_CORRECTION_DB` is 3 dB and the
analysis tick is 2 s. `AutoEqTuning` holds the live-layer constants:
`DEFAULT_INTENSITY_PERCENT = 60f`, `DEFAULT_RANGE_DB = 3f`,
`MIN_RANGE_DB = 1f`, `MAX_RANGE_DB = 6f`, `DEADBAND_DB = 0.5f`,
`CONSECUTIVE_WINDOWS = 2`, `EMA_SECONDS = 10f`, `WINDOW_SECONDS = 2f`,
`SMOOTHING_MS = 300`, `COMPARE_SMOOTHING_MS = 150` and
`MIN_STYLE_CONFIDENCE = 0.35f`. `AutoEqActivity.bands` and the target curves
use the 10 octave centres; the composed effective EQ uses the 15-band grid.
`AutoEqProfileSummary` fields are `id`, `name`, `source` and `bandCount`.
`TrackContextProvider.NONE` is the current track-context provider; no genre
classifier is active.

## 3. Strings the UI will need

No new strings were added by the backend work. Add new keys to
`app/src/main/res/values/strings.xml` and to every `values-*/strings.xml`
locale file, or mark a key `translatable="false"`. `LocaleStringsTest` fails
when a translatable default key is missing from a supported locale. For a later
desktop wiring, add matching `DesktopStrings` fallback keys as well.

The tables below separate existing reusable keys from suggested new keys.
Suggested names are not yet in the catalog.

### Existing reusable keys

| Key | Current English | Use |
|---|---|---|
| `spatial_audio` | Spatial audio | Existing widener title. |
| `spatial_audio_subtitle` | Widens stereo tracks for a more immersive feel | Existing widener subtitle. |
| `spatial_audio_atmos_subtitle` | Paused for this track — Dolby Atmos is already spatial | Existing widener state on Atmos tracks. |
| `pipeline_dsp` | DSP | DSP section/row label. |
| `pipeline_output_device` | Output Device | Output device row. |
| `pipeline_format` | Format | Output format label. |
| `pipeline_sample_rate` | Sample Rate | Output sample-rate label. |
| `pipeline_pcm_format` | PCM Format | PCM format label. |
| `pipeline_bit_exact` | Bit-exact | Bit-exact status. |
| `bit_perfect_output` | Bit-perfect output | Bit-perfect setting and status. |
| `bit_perfect_bypassed_footer` | Bit-perfect output is ready, so the faded settings are bypassed and Dolby Atmos versions aren't requested. They work again when the DAC is disconnected or the mode is off. | Bypass explanation where the bit-perfect setting is shown. |
| `bit_perfect_sheet_warning` | Sends the track to the DAC unchanged. The equalizer, loudness normalization, crossfade, Automix, playback speed and BitChord's volume are bypassed. | Bit-perfect confirmation sheet. |
| `bit_perfect_status_active` | `%1$s · %2$s kHz · %3$d-bit` | Existing bit-perfect status line. |
| `bit_perfect_status_inexact` | `%1$s · not exact: this source isn't lossless PCM` | Existing bit-perfect status line. |
| `bit_perfect_status_waiting` | Waiting for a lossless track on a supported output | Existing bit-perfect status line. |
| `bit_perfect_status_unavailable` | Not available for this track (%1$s) | Existing bit-perfect status line. |
| `equalizer` | Equalizer | Existing Equalizer title. |
| `equalizer_subtitle` | Tone, 15 bands and balance | Existing Equalizer subtitle. |
| `equalizer_footer` | Shapes the sound inside BitChord, before it reaches the system. | Existing Equalizer footer. |
| `equalizer_bitstream_title` | Not running right now | Existing EQ bypass title for bitstream tracks. |
| `equalizer_bitstream_subtitle` | This track is sent to the output undecoded | Existing EQ bypass subtitle. |
| `equalizer_bitstream_footer` | The equaliser works on decoded audio. This track is passed through as a bitstream for your device to decode, so there are no samples here to filter. | Existing EQ bypass footer. |
| `off` | Off | Generic off label/value. |
| `reset_to_default` | Reset to default | Generic reset label, if a reset action needs it. |
| `cancel` | Cancel | Confirm-dialog cancel action. |

### New strings for the audio engine

| Key | Suggested English | Where / when |
|---|---|---|
| `audio_engine_title` | Audio engine | Section title. |
| `audio_engine_subtitle` | Headphone matching and live tone correction | Section subtitle. |
| `audio_engine_active_device` | Current output | Label above the device name. |
| `audio_engine_no_device` | No output device | Shown when `activeDevice == null`. |
| `audio_engine_device_bluetooth` | Bluetooth | `DeviceCategory.BLUETOOTH` label. |
| `audio_engine_device_usb` | USB | `DeviceCategory.USB` label. |
| `audio_engine_device_wired` | Wired | `DeviceCategory.WIRED` label. |
| `audio_engine_device_builtin_speaker` | Built-in speaker | `DeviceCategory.BUILTIN_SPEAKER` label. |
| `audio_engine_device_other` | Other | `DeviceCategory.OTHER` label. |
| `audio_engine_bypass_bit_perfect` | Bypassed in bit-perfect mode | `engineBypassReason == "bypassed: bit-perfect"`. |
| `audio_engine_bypass_passthrough` | Bypassed for compressed passthrough | `engineBypassReason == "bypassed: compressed passthrough"`. |
| `audio_engine_bypass_generic` | Bypassed | Fallback when a bypass reason is `"bypassed"` or unknown. |
| `audio_engine_bypass_footer` | Auto EQ, learned taste and live analysis are paused. | Bypass banner or footer. |
| `audio_engine_auto_eq_title` | Auto EQ | AutoEQ row and switch label. |
| `audio_engine_auto_eq_subtitle` | Matches your headphones to an AutoEQ profile and gently corrects the tone | AutoEQ row subtitle. |
| `audio_engine_auto_eq_strength` | Strength | Slider label for `autoStrengthPercent`. |
| `audio_engine_percent` | `%1$d%%` | Percent value for strength, confidence and counters. |
| `audio_engine_profile_label` | Profile | Label for the matched/manual profile row. |
| `audio_engine_profile_automatic` | Automatic | Picker option that calls `pickAutoEqProfile(null)`. |
| `audio_engine_profile_auto_badge` | Matched automatically | Badge when `applied && !manual`. |
| `audio_engine_profile_manual_badge` | Picked by you | Badge when `applied && manual`. |
| `audio_engine_profile_match` | Matched profile: %1$s | `applied == true`; placeholder is `profileName`. |
| `audio_engine_profile_suggested` | Suggested profile: %1$s | `applied == false` with a candidate `profileName`. |
| `audio_engine_profile_confidence` | Confidence: %1$d%% | Show when a profile name is present. |
| `audio_engine_profile_low_confidence` | Match confidence is low. Pick a profile if this is wrong. | `applied == false`, or low-confidence candidate. |
| `audio_engine_profile_none` | No matching profile found | `autoEqMatch == null`, or `profileName == null` after matching. |
| `audio_engine_profile_pick_title` | Choose a profile | Profile picker screen or sheet title. |
| `audio_engine_profile_list_empty` | No AutoEQ profiles are available. | `listDeviceProfiles()` returns an empty list. |
| `audio_engine_profile_search_hint` | Search profiles | Optional search field in the picker. |
| `audio_engine_learned_taste_title` | Learned taste | Learner row and switch label. |
| `audio_engine_learned_taste_subtitle` | Learns small tone changes from your EQ moves and listening | Learner row subtitle. |
| `audio_engine_learned_taste_active` | Active | `learnedTaste.active == true`. |
| `audio_engine_learned_taste_inactive` | Not active yet | `learnedTaste.active == false`. |
| `audio_engine_learned_taste_adjustments` | Adjustments: %1$d | Placeholder is `adjustmentCount`. |
| `audio_engine_learned_taste_confidence` | Confidence: %1$d%% | Placeholder is `round(confidence * 100)`. |
| `audio_engine_learned_taste_reset` | Reset learned taste for this device | Reset button label. |
| `audio_engine_learned_taste_reset_done` | Learned taste reset for this device. | Snackbar after `resetDeviceProfile`. |
| `audio_engine_tonal_title` | Live tonal balance | Tonal summary title. |
| `audio_engine_tonal_available` | Analyzing playback | `tonalSummary.available == true`. |
| `audio_engine_tonal_unavailable` | Play a song to start analysis | Available is false and engine is not bypassed. |
| `audio_engine_tonal_bypassed` | Analysis paused while DSP is bypassed | Available is false while `isBypassed`. |
| `audio_engine_output_title` | Output status | PCM output section title. |
| `audio_engine_output_not_opened` | No output opened yet | `pcm.opened == false` or `encoding == "not opened"`. |
| `audio_engine_output_unknown_format` | Unknown format | `encoding == "unknown"`. |
| `audio_engine_output_format` | Format: %1$s | Placeholder is `encoding` (raw value or a localized unknown). |
| `audio_engine_output_sample_rate` | Sample rate: %1$d Hz | Placeholder is `sampleRateHz`. |
| `audio_engine_output_float` | Float PCM | `isFloat == true`. |
| `audio_engine_output_pcm16` | 16-bit PCM | `is16Bit == true`. |
| `audio_engine_output_bit_perfect` | Bit-perfect output is on | `bitPerfect == true`. |
| `audio_engine_output_dsp_active` | DSP is running | `dspBypassed == false`. |
| `audio_engine_output_dsp_bypassed` | DSP is bypassed | `dspBypassed == true`. |
| `audio_engine_spatial_title` | Spatial status | Read-only spatial section. |
| `audio_engine_spatializer_available` | Platform spatializer available | `spatializerAvailable == true`. |
| `audio_engine_spatializer_unavailable` | Platform spatializer not available | `spatializerAvailable == false`. |
| `audio_engine_head_tracker_available` | Head tracker available | `headTrackerAvailable == true`; status only. |
| `audio_engine_head_tracker_unavailable` | Head tracker not available | `headTrackerAvailable == false`. |
| `audio_engine_spatial_widener_active` | Stereo widener active | `widenerEnabled == true`. |
| `audio_engine_spatial_crossfeed_active` | Crossfeed active | `crossfeedEnabled == true` or new `crossfeed` stage active. |
| `audio_engine_spatial_no_tracking_note` | BitChord does not process head tracking. | Show near the availability flags so they are not read as controls. |
| `audio_engine_confirm_reset_title` | Reset learned taste? | Confirm dialog title. |
| `audio_engine_confirm_reset_message` | This removes the learned tone changes for %1$s. Auto EQ and your manual EQ stay as they are. | Confirm dialog message; placeholder is `activeDevice.displayName`. |
| `audio_engine_reset_action` | Reset | Confirm dialog confirm action. |

### New strings for the DSP stages

These come from the DSP wiring guide. Use only when the DSP UI is wired; do
not present the controls on desktop/macOS or on the TV module.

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

## 4. Wiring rules and limits

- Keep all controls bound to controller state, not local copies. A slider drag
  can send many `setAutoStrength` calls; the controller clamps and publishes
  the stored value.
- Disable AutoEQ, Learned taste and tonal controls while `isBypassed`; show the
  matching bypass string. Do not clear the user's saved switches.
- The AutoEQ profile picker lists `listDeviceProfiles()`. A manual pick applies
  immediately; "Automatic" calls `pickAutoEqProfile(null)` and re-runs match.
- Device switching changes the profile, the learner and the tonal summary.
  Observe `activeDevice` and refresh any device-specific confirmation text.
- `resetDeviceProfile` needs confirmation. Its effect updates `learnedTaste`
  after the next state publication; the controller does not return a result.
- The engine has no head-tracking processing and no bundled HRIR data. Do not
  present a head-tracking or binaural-HRIR control. `SpatialState` availability
  flags are informational; the `setYaw` hook is not wired to any UI.
- Do not write DSP renderer/player methods per effect. DSP changes go through
  `AppSettings` setters and the single `PlaybackService.applyDspSettings()`
  snapshot, as described in the DSP guide.
- Do not use the long `"bypassed: ..."` engine strings and the short DSP
  bypass strings interchangeably. Read each from its own state source.
- The new DSP stages are Android-only in this change. Do not show their
  controls on desktop/macOS or on TV until those engines are ported.
