# FIX REPORT

Date: 2026-12-27. Branch: `freebuff/15-band-eq-only` (includes the earlier 15-band and car work that was not yet committed).

## Checks that were actually run

Environment: Linux VM, JDK 21 and Android SDK installed under `/tmp/tools`; no Android device or emulator (`adb devices` showed an empty list). "Works" below means the listed automated test/build ran and passed. It does not mean the screen was viewed or the sound was heard.

Final command (exit 0, BUILD SUCCESSFUL in 4m 39s):

```
./gradlew :shared:jvmTest :app:testDevDebugUnitTest :app:testProdDebugUnitTest \
  :app:compileDevDebugKotlin :desktopApp:test :tv:compileDevDebugKotlin \
  -Pbitchord.bundleWear=false --console=plain \
  -Dorg.gradle.jvmargs="-Xmx3g -XX:MaxMetaspaceSize=768m" \
  -Pkotlin.compiler.execution.strategy=in-process
```

Result from the JUnit XML reports:

| Suite | Tests | Skipped | Failures | Errors |
| --- | ---: | ---: | ---: | ---: |
| `shared/build/test-results/jvmTest` | 528 | 0 | 0 | 0 |
| `app/build/test-results/testDevDebugUnitTest` | 2266 | 1 | 0 | 0 |
| `app/build/test-results/testProdDebugUnitTest` | 2266 | 1 | 0 | 0 |
| `desktopApp/build/test-results/test` | 369 | 0 | 0 | 0 |

Earlier in this audit, `:tv:compileDevDebugKotlin` failed before the fix below and failed again until the TV dependency was added. That was reproduced and fixed. `:app:assembleProdRelease` and lint were not rerun in this audit.

## Feature table

| Feature | Status | Cause | Files changed | How verified |
| --- | --- | --- | --- | --- |
| 15-band parametric EQ core: up to 15 biquads, glide, summed-response pre-amp, bit-exact null at flat, zero allocation in `process()` | works | No defect found in this audit; code was already in commit `815094a5`. | None in this audit. | `ParametricEqCoreTest`, `EqGrid15Test`, `ParametricEqCoreTest`, `EqualizerProcessorTest`, `EqAudioPathAllocationTest` passed; `:shared:jvmTest` and `:app:compileDevDebugKotlin` passed. Not listened to on a device. |
| Output-device identity: category, normalised name, truncated SHA-256 of address, 500 ms debounce, no raw MAC stored | works | No defect found. | None in this audit. | `DeviceIdentityTest`, `CarOutputTest` passed. `ActiveDeviceTracker` reviewed. Not tested with real Bluetooth addresses. |
| AutoEQ catalog: bundled profiles, parser, fuzzy matcher, 15-filter import cap and dropped-filter report | works | No defect found. A comment still said "ten-band"; corrected. | `shared/.../autoeq/AutoEqProfile.kt` | `AutoEqCatalogTest`, `AutoEqTest`, `EqGrid15Test` passed. Bundled match quality not listened to. |
| Live tonal analysis tap + AutoEqPolicy + StyleResolver + TrackContextProvider (10 octave analysis bands) | works | No defect found. 10 octave analysis bands are deliberate and are not EQ bands. | None in this audit. | `AnalysisTapTest`, `AutoEqSimulationTest`, `EqControllerIntegrationTest` passed. |
| Per-device taste learner (RLS), atomic profile repository, v1 to v2 schema migration, device isolation, volume-drop signal wiring | works | No defect found. | None in this audit. | `DeviceTasteModelTest`, `DeviceTasteRepositoryTest`, `AudioEngineControllerTest`, `CarEqTest` passed. |
| DSP stages: equal-loudness compensation, BS2B/Meier crossfeed, transient designer, sub-harmonic synthesizer, analog warmth (Tube/Tape) | works | No defect found. | None in this audit. | `CrossfeedTest`, `LoudnessCompensationMathTest`, `LoudnessCompensationProcessorTest`, `TransientDesignerTest`, `SubHarmonicTest`, `AnalogWarmthTest`, `DspFoundationTest`, `DspStatusAndBenchmarkTest` passed. |
| Native impulse-response convolver: WAV loading, up to 2 s IR, latency report, `setYaw` hook, dither/status rules | works | No defect found. | None in this audit. | `ImpulseConvolverTest`, `AppConvolverSettingsTest`, `FloatDspChainTest`, `DspStatusAndBenchmarkTest`, `StagesBufferSafetyTest` passed. Native/convolver release build was not rerun. |
| Room + Warmth noise fix: gain staging, IR normalisation, oversampling, denormal handling, adaptive quality guard | works | No defect found; already covered by commit `815094a5`. | None in this audit. | `RoomWarmthRegressionTest`, `WarmthLimiterQualityTest`, `AnalogWarmthTest` passed. Long listening test and adaptive guard under real load not run. |
| EQ layers unified: `EqState` / `EffectiveEq` with headphone, user, song-adaptation and learned-taste layers, summed pre-amp, approximation reporting | works | No defect found in layer composition. | None in this audit. | `EqCompositionTest`, `EqControllerIntegrationTest`, `EqGrid15Test` passed. |
| Auto-EQ visibility and control: `AutoEqActivity`, Intensity, Range, targets, style confidence, Compare state | works | No defect found in state or policy. Compare is a hold gesture, so its touch behaviour was not tested. | None in this audit. | `AutoEqSimulationTest`, `EqControllerIntegrationTest`, `SoundViewModelTest` passed. |
| Android Sound screen: Output card, Auto-tuning, Equalizer, Space, Character, Loudness, bypass banner, profiles, Bluetooth permission card, IR picker, previews | not tested | No device or emulator was available; UI was not rendered or viewed. | None in this audit for the main screen. | `:app:compileDevDebugKotlin`, `SoundViewModelTest`, `SoundScreenStringsTest` passed. Layout, touch targets and visual states are unverified. |
| Startup crash safety: crash handler writes a report, next launch shows it and removes it on dismiss, fail-safe feature wrappers and non-fatal notes | works | No defect found. | None in this audit. | `CrashReporterTest`, `StartupSafetyTest`, `EqMigrationAndroidTest` passed. A real 60 s app launch was not possible without a device. |
| Audio diagnostics screen reachable with raw output type, product name, CarConnection state and UI mode | not tested | No device or emulator was available. | Car fields were added by the earlier car work (`AudioDiagnostics.kt`, `PlaybackService.kt`, `AudioDiagnosticsScreen.kt`). | Code review and `:app:compileDevDebugKotlin` passed. Screen was not opened. |
| 15-band-only EQ: legacy fixed 10-slot types removed; one band list; presets re-authored; fail-safe 7-slot and tone migration; old keys left readable; tone-pad macro separate from slider gains; desktop and TV updated | works | No defect found in migration or composition in this audit. | Earlier uncommitted work: `EqGrid15.kt`, `EqState.kt`, `EqualizerCurve.kt`, `EqualizerPreset.kt`, `AppSettings.kt`, `EqualizerProcessor.kt`, `DesktopEqualizer*.kt`, `TvEqualizerDialog.kt`, locale strings, tests. | `EqGrid15Test`, `EqMigrationAndroidTest`, `EqGrid15AndroidTest`, `EqCompositionTest`, `DesktopEqualizerTest` passed; `:tv:compileDevDebugKotlin` passed. UI was not visually checked. |
| Advanced parametric EQ editing (frequency, gain, Q on 15 bands) | fixed partly | `EqComposer` ignored `advancedBands` unless the mode was Manual. Turning Advanced on while Dynamic, or choosing Dynamic later, left the editor visible but ineffective. Grid and preset edits did not turn Advanced off, so those edits were ignored while Advanced was on. Accessibility descriptions were hard-coded English. | `shared/.../EqState.kt`, `app/.../data/settings/AppSettings.kt`, `app/.../ui/screens/EqualizerScreen.kt`, `app/src/main/res/values/strings.xml`, `shared/src/jvmTest/.../EqGrid15Test.kt` | Added test `advanced parametric bands stay active in dynamic mode`; `EqGrid15Test`, `EqCompositionTest`, `LocaleStringsTest`, `AllLocaleCataloguesTest`, `SoundScreenStringsTest` and `:app:compileDevDebugKotlin` passed. UI not viewed on a device. |
| Car detection, keys and diagnostics: `CAR_BLUETOOTH`, `CAR_PROJECTION`, `car_bt_<name>_<hash>`, generic projection key, `UiModeManager` as weak signal, `CarConnection` probe, fail-safe `SecurityException` paths | fixed partly | Detection logic had no test failure. The TV module builds the phone sources, but `androidx.car.app:app:1.8.0` was added only to `app`, so `:tv:compileDevDebugKotlin` failed with unresolved `CarConnection`. | `tv/build.gradle.kts` (dependency); earlier car files: `DeviceCategory.kt`, `DeviceIdentity.kt`, `CarProjectionProbe.kt`, `AudioRouting.kt`, `PlaybackService.kt`, `AudioDiagnostics.kt` | `CarOutputTest`, `CarEqTest` passed; `:tv:compileDevDebugKotlin` passed after the dependency fix. No real car, Android Auto session or Bluetooth car kit was available. |
| Car baseline and target: flat baseline, "no measured profile", CAR/SPEAKER/HEADPHONES target table, 2 dB default range cap, user can raise to 6 dB | works | No defect found in this audit. | None in this audit (earlier car work). | `CarEqTest`, `CarOutputTest` passed. Real-car target sound not listened to. |
| Car per-device effect defaults and restore: widener/crossfeed/room off, Auto-EQ on at 50%, 2 dB range, loudness normalisation untouched; switching devices restores settings; global defaults not overwritten | fixed partly | `globalDefaultEffects` was held only in memory and the car values were written into the normal Auto-EQ preferences. Closing the app while still on the car made the car values the "global" defaults on the next launch, so an unseen non-car device received them. | `app/.../playback/engine/EngineRuntime.kt`, `app/.../playback/engine/AudioEngineController.kt`, `app/src/test/.../CarOutputTest.kt`, `docs/audio-engine-ui-wiring-guide.md` | Added persisted `device_effects_global` snapshot and `device_effects_car_active` flag, plus test `car settings do not become global defaults after a restart inside the car`. `CarOutputTest` passed; `WiringGuideDocsTest` passed. Not run on a device. |
| Car learner uses the same taste model, isolated by device key; context extension point documented | works | No defect found. | None in this audit (earlier car work). | `CarEqTest`, `DeviceTasteModelTest` passed; schema unchanged. |
| Sound screen car Output card: car name, Car chip, "No measured profile for cars..." line, controls-to-flat tip | not tested | No device or emulator was available; UI was not viewed. | Earlier car work: `SoundScreen.kt`, `SoundModels.kt`, `app/src/main/res/values/strings.xml`. | String resources exist, `:app:compileDevDebugKotlin` and `SoundScreenStringsTest` passed. Visual layout and real car display name unverified. |
| Sound screen UI strings in resources, no literal user-facing text in Sound screen | works | No defect found for Sound screen; `SoundScreenStringsTest` guards it. Advanced EQ descriptions were hard-coded and are fixed in the Advanced row. | `EqualizerScreen.kt`, `app/src/main/res/values/strings.xml` | `SoundScreenStringsTest`, `LocaleStringsTest`, `AllLocaleCataloguesTest` passed. |
| TV and desktop targets updated for the shared 15-band EQ | works | No defect in the 15-band changes themselves. TV failed to compile until the car library dependency was added (row above). | Earlier uncommitted: `DesktopEqualizer*.kt`, `TvEqualizerDialog.kt`, `TvSettingsScreen.kt`, desktop catalogues; plus `tv/build.gradle.kts` here. | `DesktopEqualizerTest`, `:desktopApp:test` (369 tests), `:tv:compileDevDebugKotlin` passed. Apps were not launched. |
| Desktop head-gesture settings strings | fixed partly | Commit `9a5bc382` added `gestures` and `head_gestures` only to `desktop-en.xml`. `DesktopStringsTest` requires both keys in every `desktop-<tag>.xml`, so `:desktopApp:test` failed in 90 catalogues. | `desktopApp/src/main/resources/strings/desktop-*.xml` (91 files; added the two keys). | `DesktopStringsTest` and the full `:desktopApp:test` suite (369 tests) passed. The macOS head-gesture controls themselves were not run (Linux VM). |
| Wiring guides match code for state fields, intents and persisted keys | works | New car persistence keys were not in the guide yet. | `docs/audio-engine-ui-wiring-guide.md` | `WiringGuideDocsTest` passed. |

## What you need to test yourself

No Android device, emulator or real car was available in this workspace, so do these on a device:

1. **Normal playback and EQ**: upgrade from a build with old 7-slider/tone settings. Check the old curve is preserved, the 15-band screen opens, presets change the curve, the tone pad still works in Dynamic, and Reset only clears the User EQ layer.
2. **Advanced parametric EQ**: turn Advanced on while on Dynamic. It should switch to Manual and audibly change frequency, gain and Q. Choose a preset or move a grid slider; check Advanced turns off and the new curve is audible. Switch to Dynamic; check the tone pad works again.
3. **Auto-EQ**: turn "Adapt to each song" on, check the status line, Intensity, Range (default 3 dB, car default 2 dB), target chips, and hold Compare; release should return smoothly. Check learned-taste reset asks for confirmation and clears only that device.
4. **DSP stages**: try each stage alone (Crossfeed presets, Widen, Room with a WAV IR, Warmth Tube/Tape, Bass depth, Punch, loudness compensation). Check no crackle with Room + Warmth, bypass banner in bit-perfect and passthrough modes, and that multichannel/Atmos disables stereo-only stages.
5. **Crash and diagnostics**: force a crash or use an existing test hook if present; next launch should show the crash report, and dismiss should remove it. Open Audio diagnostics and check the stage statuses and car lines.
6. **Bluetooth permission**: with Bluetooth off/unpaired or permission denied, confirm the app does not crash at startup, no raw Bluetooth address appears in diagnostics, and the Sound screen offers the permission card.
7. **Car over Bluetooth**: connect a car kit that reports `AUDIO_VIDEO_CAR_AUDIO`. Check the Output card shows the car name, Car chip, no-measured-profile line and tip. Check widener, crossfeed and room turn off, Auto-EQ turns on at 50% with 2 dB range, and loudness normalisation is unchanged. Change settings in the car, switch to headphones and back, then close the app while on the car and reopen with headphones: your headphone settings must come back.
8. **Android Auto / projection**: connect Android Auto. Check the same car card and settings, check Audio diagnostics shows the raw output type, product name, CarConnection state and UI mode, and check whether a car name is exposed (currently the key is generic `car_projection_android_auto` because `CarConnection` exposes no name).
9. **TV/desktop**: open the TV equalizer and desktop equalizer. Check 15 sliders and presets work; on macOS only, open Settings and check the Gestures / Head gestures labels show.
10. **Release build**: run `./gradlew :app:assembleProdRelease` and lint, and install the release APK. I did not rerun those in this audit.

## Open risks

- **No on-device verification**: audio listening, glitches, latency, UI layout, accessibility, permission dialogs, IR picker, Compare hold gesture and crash-report screen are untested on a device.
- **Android Auto car name**: `CarConnection` does not expose a car name, so all projected cars share `car_projection_android_auto` unless a name is later supplied. Different cars connected through Android Auto will share one car profile.
- **Car detection without permission**: the Bluetooth car class needs `BLUETOOTH_CONNECT` and a valid address; without it the device keeps the normal Bluetooth category. `UiModeManager` car mode alone never changes the category by design.
- **Global snapshot edge cases**: if the saved `device_effects_global` snapshot is corrupt, the controller records a non-fatal error and falls back to the current values; the user's pre-car defaults cannot be recovered in that case.
- **Other devices**: a previously seen headphone has its own saved effect profile and restores that profile when you leave a car; an unseen non-car device gets the pre-car snapshot. This is intended, but worth checking on real hardware.
- **Desktop gesture strings**: the two new desktop entries are English placeholders in non-English catalogues (the project already does this for several recent desktop strings). They need real translation later.
- **Localisation**: the Auto-EQ activity status line and layer titles/descriptions still come from English strings in shared Kotlin; they are not Android string resources.
- **TV dependency size**: `androidx.car.app:app:1.8.0` is now linked into the TV module because TV compiles the phone sources; it adds about 0.7 MB (Apache-2.0) to the TV build.
- **Not rerun**: release assembly, release lint, native CMake rebuild for all ABIs, and clean builds were not rerun after these final edits.
