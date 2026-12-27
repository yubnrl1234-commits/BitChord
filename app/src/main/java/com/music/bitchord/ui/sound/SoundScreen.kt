package com.music.bitchord.ui.sound

import android.Manifest
import android.content.res.Configuration
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.waitForUpOrCancellation
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.SnackbarResult
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.music.bitchord.R
import com.music.bitchord.data.settings.EqualizerMode
import com.music.bitchord.playback.EqBand
import com.music.bitchord.playback.EqBandType
import com.music.bitchord.playback.EqualizerPreset
import com.music.bitchord.playback.ParametricEq
import com.music.bitchord.playback.dsp.CrossfeedPreset
import com.music.bitchord.playback.dsp.CrossfeedSettings
import com.music.bitchord.playback.dsp.DspStatus
import com.music.bitchord.playback.dsp.StageStatus
import com.music.bitchord.playback.dsp.WarmthModel
import com.music.bitchord.playback.engine.ActiveDeviceState
import com.music.bitchord.playback.engine.AudioEngineController
import com.music.bitchord.playback.engine.AudioEngineState
import com.music.bitchord.playback.engine.AutoEqActivity
import com.music.bitchord.playback.engine.AutoEqMatchState
import com.music.bitchord.playback.engine.AutoEqReason
import com.music.bitchord.playback.engine.AutoEqStyle
import com.music.bitchord.playback.engine.AutoEqTarget
import com.music.bitchord.playback.engine.AutoEqTuning
import com.music.bitchord.playback.engine.AutoEqProfileSummary
import com.music.bitchord.playback.engine.DeviceCategory
import com.music.bitchord.playback.engine.LearnedTasteState
import com.music.bitchord.playback.engine.PcmOutputState
import com.music.bitchord.ui.components.IosSwitch
import com.music.bitchord.ui.components.SearchField
import com.music.bitchord.ui.haptics.Haptic
import com.music.bitchord.ui.haptics.rememberHaptics
import com.music.bitchord.ui.icons.SfIcons
import com.music.bitchord.ui.screens.Grid15Sliders
import com.music.bitchord.ui.screens.ChoiceRow
import com.music.bitchord.ui.screens.DestructiveRow
import com.music.bitchord.ui.screens.GROUP_INSET
import com.music.bitchord.ui.screens.ROW_INSET
import com.music.bitchord.ui.screens.RowDivider
import com.music.bitchord.ui.screens.SegmentedControl
import com.music.bitchord.ui.screens.SettingsGroup
import com.music.bitchord.ui.screens.SettingsPageTitle
import com.music.bitchord.ui.screens.SettingsRow
import com.music.bitchord.ui.screens.SettingsSubRow
import com.music.bitchord.ui.screens.SliderRow
import com.music.bitchord.ui.screens.TonePad
import com.music.bitchord.ui.screens.ToneReadout
import com.music.bitchord.ui.screens.localizedLabel
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Android full-screen Sound screen. State is hoisted in [SoundViewModel]; this
 * wrapper only handles the runtime permission prompt, the document picker,
 * snackbar undo and refresh-on-resume.
 */
@Composable
fun SoundScreen(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onOpenPresets: () -> Unit,
    onOpenLoudnessNormalization: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    val permissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted -> onIntent(SoundIntent.BluetoothPermissionResult(granted)) }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenDocument(),
    ) { uri -> if (uri != null) onIntent(SoundIntent.ImportImpulseResponse(uri.toString())) }

    LaunchedEffect(Unit) { onIntent(SoundIntent.RefreshBluetoothPermission) }
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) onIntent(SoundIntent.RefreshBluetoothPermission)
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }

    val snackbarHostState = remember { SnackbarHostState() }
    val undo = state.undo
    val undoMessage = if (undo != null) {
        stringResource(R.string.sound_profile_applied, profileLabel(undo.profile))
    } else {
        ""
    }
    val undoAction = stringResource(R.string.sound_profile_undo)
    LaunchedEffect(undo?.id) {
        if (undo != null) {
            val result = snackbarHostState.showSnackbar(
                message = undoMessage,
                actionLabel = undoAction,
                duration = SnackbarDuration.Short,
            )
            if (result == SnackbarResult.ActionPerformed) {
                onIntent(SoundIntent.UndoProfile)
            } else {
                onIntent(SoundIntent.DismissUndo)
            }
        }
    }

    Box(modifier.fillMaxSize()) {
        SoundScreenContent(
            state = state,
            onIntent = onIntent,
            onOpenPresets = onOpenPresets,
            onOpenLoudnessNormalization = onOpenLoudnessNormalization,
            onRequestBluetoothPermission = {
                permissionLauncher.launch(Manifest.permission.BLUETOOTH_CONNECT)
            },
            onPickIrFile = { filePicker.launch(arrayOf("audio/*")) },
            contentPadding = contentPadding,
        )
        SnackbarHost(
            hostState = snackbarHostState,
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp),
        )
    }
}

/** Stateless body, also used by previews and the Compose UI tests. */
@Composable
internal fun SoundScreenContent(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onOpenPresets: () -> Unit,
    onOpenLoudnessNormalization: () -> Unit,
    onRequestBluetoothPermission: () -> Unit,
    onPickIrFile: () -> Unit,
    contentPadding: PaddingValues,
    modifier: Modifier = Modifier,
) {
    Column(
        modifier = modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(contentPadding),
    ) {
        SettingsPageTitle(stringResource(R.string.sound_title))

        if (!state.isBypassed) {
            ProfileChipsRow(
                selected = state.selectedProfile,
                onSelect = { onIntent(SoundIntent.ApplyProfile(it)) },
            )
        }

        OutputCard(
            state = state,
            onIntent = onIntent,
            onRequestBluetoothPermission = onRequestBluetoothPermission,
        )

        if (state.isBypassed) {
            val message = stringResource(
                if (state.bypassMode == SoundBypassMode.PASSTHROUGH) {
                    R.string.sound_bypass_passthrough
                } else {
                    R.string.sound_bypass_bit_perfect
                },
            )
            BypassBanner(message)
        } else {
            // Hidden until an output device profile exists.
            if (state.engine.activeDevice != null) {
                AutoTuningSection(state, onIntent)
            }
            EqualizerSection(state, onIntent, onOpenPresets)
            SpaceSection(state, onIntent, onPickIrFile)
            CharacterSection(state, onIntent)
            LoudnessSection(state, onIntent, onOpenLoudnessNormalization)
        }

        Spacer(Modifier.height(32.dp))
    }
}

// ---- 7. Sound profiles -----------------------------------------------------

@Composable
private fun ProfileChipsRow(
    selected: SoundProfile,
    onSelect: (SoundProfile) -> Unit,
) {
    val haptics = rememberHaptics()
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = GROUP_INSET)
            .padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        SoundProfile.entries.forEach { profile ->
            SoundChip(
                label = profileLabel(profile),
                selected = profile == selected,
                enabled = profile != SoundProfile.CUSTOM,
                onClick = {
                    if (profile != SoundProfile.CUSTOM && profile != selected) {
                        haptics.play(Haptic.Select)
                        onSelect(profile)
                    }
                },
            )
        }
    }
}

@Composable
private fun SoundChip(
    label: String,
    selected: Boolean,
    enabled: Boolean,
    onClick: () -> Unit,
) {
    val background = if (selected) {
        MaterialTheme.colorScheme.primary
    } else {
        MaterialTheme.colorScheme.surfaceVariant
    }
    val foreground = if (selected) {
        MaterialTheme.colorScheme.onPrimary
    } else {
        MaterialTheme.colorScheme.onSurfaceVariant
    }
    Box(
        modifier = Modifier
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(24.dp))
            .background(background)
            .selectable(
                selected = selected,
                enabled = enabled,
                role = Role.RadioButton,
                onClick = onClick,
            )
            .padding(horizontal = 18.dp, vertical = 10.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelLarge,
            color = foreground,
            maxLines = 1,
        )
    }
}

// ---- 1. Output card --------------------------------------------------------

@Composable
private fun OutputCard(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onRequestBluetoothPermission: () -> Unit,
) {
    var showPicker by rememberSaveable { mutableStateOf(false) }
    val device = state.engine.activeDevice
    val isCar = device?.category?.isCar == true
    val (tunedName, tunedHint) = tunedSummary(state.engine.autoEqMatch)

    SettingsGroup(header = stringResource(R.string.sound_output_title)) {
        SettingsRow(
            icon = SfIcons.VolumeUp,
            title = device?.displayName ?: stringResource(R.string.audio_engine_no_device),
            subtitle = device?.let { deviceCategoryLabel(it.category) },
        )
        RowDivider()
        SettingsRow(
            icon = SfIcons.AutoAwesome,
            title = stringResource(
                if (isCar) R.string.sound_tuned_for_car else R.string.sound_tuned_for_headphone,
            ),
            subtitleContent = {
                Text(
                    text = tunedName,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onBackground,
                )
                if (tunedHint.isNotBlank()) {
                    Text(
                        text = tunedHint,
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                if (isCar) {
                    Text(
                        text = stringResource(R.string.sound_car_controls_tip),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            },
            // Cars have no measured AutoEQ profile to pick.
            value = if (isCar) null else stringResource(R.string.sound_change),
            onClick = if (device != null && !isCar) {
                {
                    onIntent(SoundIntent.RefreshProfiles)
                    showPicker = true
                }
            } else {
                null
            },
        )
        RowDivider()
        OutputChipsRow(state)
        if (state.bluetoothPermissionCard) {
            RowDivider()
            BluetoothPermissionCard(onAllow = onRequestBluetoothPermission)
        }
    }

    if (showPicker && !isCar) {
        AutoEqPickerDialog(
            state = state,
            onIntent = onIntent,
            onDismiss = { showPicker = false },
        )
    }
}

@Composable
private fun tunedSummary(match: AutoEqMatchState?): Pair<String, String> {
    if (match?.noMeasuredProfile == true) {
        return stringResource(R.string.sound_no_measured_profile_car) to ""
    }
    if (match != null && match.applied && !match.profileName.isNullOrBlank()) {
        val name = match.profileName.orEmpty()
        val hint = if (match.manual) {
            stringResource(R.string.sound_profile_picked_manually)
        } else {
            stringResource(R.string.sound_match_confidence, (match.confidence.coerceIn(0f, 1f) * 100f).roundToInt())
        }
        return name to hint
    }
    if (match?.manual == true && match.profileId == AudioEngineController.NO_CORRECTION_PROFILE) {
        return stringResource(R.string.sound_no_correction) to stringResource(R.string.sound_no_correction_hint)
    }
    if (match != null && !match.profileName.isNullOrBlank()) {
        val name = match.profileName.orEmpty()
        val pct = (match.confidence.coerceIn(0f, 1f) * 100f).roundToInt()
        return stringResource(R.string.sound_suggested_profile, name) to
            stringResource(R.string.sound_match_low_confidence, pct)
    }
    return stringResource(R.string.sound_no_autoeq_match) to stringResource(R.string.sound_no_autoeq_hint)
}

@Composable
private fun OutputChipsRow(state: SoundUiState) {
    val pcm = state.engine.pcm
    val formatChip = when {
        !pcm.opened -> stringResource(R.string.sound_chip_not_opened)
        pcm.isFloat || (pcm.sampleRateHz ?: 0) > 48_000 -> stringResource(R.string.sound_chip_hires)
        pcm.is16Bit -> stringResource(R.string.sound_chip_16bit)
        else -> pcm.encoding
    }
    val bitPerfectChip = stringResource(
        if (pcm.bitPerfect) R.string.sound_chip_bit_perfect else R.string.sound_chip_not_bit_perfect,
    )
    val spatialChip = stringResource(
        if (state.spaceUnavailable) R.string.sound_chip_spatial_unavailable else R.string.sound_chip_spatial_available,
    )
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = ROW_INSET, vertical = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (state.engine.activeDevice?.category?.isCar == true) {
            StatusChip(stringResource(R.string.sound_chip_car))
        }
        StatusChip(formatChip)
        StatusChip(bitPerfectChip)
        StatusChip(spatialChip)
    }
}

@Composable
private fun StatusChip(text: String) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.primary,
        modifier = Modifier
            .clip(RoundedCornerShape(8.dp))
            .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.16f))
            .padding(horizontal = 10.dp, vertical = 6.dp),
    )
}

@Composable
private fun BluetoothPermissionCard(onAllow: () -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = ROW_INSET, vertical = 14.dp)
            .semantics { liveRegion = LiveRegionMode.Polite },
    ) {
        Text(
            text = stringResource(R.string.sound_bluetooth_permission_title),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onBackground,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.sound_bluetooth_permission_body),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(4.dp))
        Text(
            text = stringResource(R.string.sound_bluetooth_permission_shared_hint),
            style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        Button(
            onClick = onAllow,
            modifier = Modifier.heightIn(min = 48.dp),
        ) {
            Text(stringResource(R.string.sound_allow))
        }
    }
}

@Composable
private fun AutoEqPickerDialog(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onDismiss: () -> Unit,
) {
    var query by remember { mutableStateOf("") }
    val trimmed = query.trim()
    val filtered = state.profiles.filter { profile ->
        trimmed.isBlank() ||
            profile.name.contains(trimmed, ignoreCase = true) ||
            profile.source.contains(trimmed, ignoreCase = true)
    }
    val match = state.engine.autoEqMatch
    val noCorrection = match?.manual == true && match.profileId == AudioEngineController.NO_CORRECTION_PROFILE
    val automatic = match?.manual != true

    AlertDialog(
        onDismissRequest = onDismiss,
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.heightIn(min = 48.dp),
            ) {
                Text(stringResource(R.string.done))
            }
        },
        title = { Text(stringResource(R.string.sound_choose_profile)) },
        text = {
            Column(Modifier.fillMaxWidth()) {
                SearchField(
                    query = query,
                    onQueryChange = { query = it },
                    onSubmit = {},
                    placeholder = stringResource(R.string.sound_profile_search_hint),
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(8.dp))
                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 420.dp),
                ) {
                    item {
                        ChoiceRow(
                            label = stringResource(R.string.sound_profile_automatic),
                            selected = automatic,
                            enabled = true,
                            onClick = {
                                onIntent(SoundIntent.PickAutoEqProfile(null))
                                onDismiss()
                            },
                        )
                    }
                    item {
                        ChoiceRow(
                            label = stringResource(R.string.sound_profile_none_option),
                            selected = noCorrection,
                            enabled = true,
                            onClick = {
                                onIntent(SoundIntent.PickAutoEqProfile(AudioEngineController.NO_CORRECTION_PROFILE))
                                onDismiss()
                            },
                        )
                    }
                    items(filtered, key = { it.id }) { profile ->
                        ChoiceRow(
                            label = profile.name,
                            selected = match?.manual == true && match.profileId == profile.id,
                            enabled = true,
                            onClick = {
                                onIntent(SoundIntent.PickAutoEqProfile(profile.id))
                                onDismiss()
                            },
                        )
                    }
                    if (filtered.isEmpty()) {
                        item {
                            Text(
                                text = stringResource(R.string.sound_profile_list_empty),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(horizontal = ROW_INSET, vertical = 12.dp),
                            )
                        }
                    }
                }
            }
        },
    )
}

// ---- 2. Auto-tuning --------------------------------------------------------

@Composable
private fun AutoTuningSection(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
) {
    val engine = state.engine
    val device = engine.activeDevice
    val activity = engine.autoEqActivity
    var confirmReset by remember { mutableStateOf(false) }

    DisposableEffect(Unit) {
        onDispose { onIntent(SoundIntent.SetAutoEqCompare(false)) }
    }

    SettingsGroup(header = stringResource(R.string.sound_autotuning_title)) {
        SettingsSubRow(
            title = stringResource(R.string.sound_adapt_each_song),
            subtitle = stringResource(R.string.sound_adapt_each_song_subtitle),
            checked = engine.autoEqEnabled,
            onCheckedChange = { onIntent(SoundIntent.SetAutoEqEnabled(it)) },
        )
        RowDivider()
        AutoEqStatusBlock(activity, engine)
        RowDivider()
        SliderRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.sound_strength),
            value = percent(engine.autoStrengthPercent),
            sliderValue = engine.autoStrengthPercent,
            onSliderValue = { onIntent(SoundIntent.SetAutoStrength(it)) },
            valueRange = 0f..100f,
            steps = 0,
            sliderContentDescription = stringResource(R.string.sound_strength),
        )
        RowDivider()
        SliderRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.sound_auto_range),
            value = stringResource(
                R.string.sound_auto_range_value,
                kotlin.math.round(engine.autoRangeDb * 10f) / 10f,
            ),
            sliderValue = engine.autoRangeDb,
            onSliderValue = { onIntent(SoundIntent.SetAutoRangeDb(it)) },
            valueRange = AutoEqTuning.MIN_RANGE_DB..AutoEqTuning.MAX_RANGE_DB,
            steps = 0,
            sliderContentDescription = stringResource(R.string.sound_auto_range),
        )
        RowDivider()
        Text(
            text = stringResource(R.string.sound_auto_target),
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(horizontal = ROW_INSET, vertical = 10.dp),
        )
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState())
                .padding(horizontal = ROW_INSET, vertical = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            AutoEqTarget.entries.forEach { target ->
                val selected = engine.autoTarget == target
                Surface(
                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceVariant,
                    contentColor = if (selected) {
                        MaterialTheme.colorScheme.onPrimary
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    },
                    shape = RoundedCornerShape(50),
                    modifier = Modifier
                        .heightIn(min = 40.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable { onIntent(SoundIntent.SetAutoTarget(target)) },
                ) {
                    Text(
                        text = autoEqTargetLabel(target),
                        style = MaterialTheme.typography.labelLarge,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 9.dp),
                    )
                }
            }
        }
        RowDivider()
        Surface(
            color = if (activity.compareActive) {
                MaterialTheme.colorScheme.primary
            } else {
                MaterialTheme.colorScheme.surfaceVariant
            },
            contentColor = if (activity.compareActive) {
                MaterialTheme.colorScheme.onPrimary
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            shape = RoundedCornerShape(12.dp),
            modifier = Modifier
                .padding(horizontal = ROW_INSET, vertical = 10.dp)
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .pointerInput(Unit) {
                    awaitEachGesture {
                        awaitFirstDown(requireUnconsumed = false)
                        onIntent(SoundIntent.SetAutoEqCompare(true))
                        waitForUpOrCancellation()
                        onIntent(SoundIntent.SetAutoEqCompare(false))
                    }
                },
        ) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text = stringResource(
                        if (activity.compareActive) R.string.sound_auto_compare_active else R.string.sound_auto_compare,
                    ),
                    style = MaterialTheme.typography.labelLarge,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 12.dp),
                )
            }
        }
        if (device != null) {
            RowDivider()
            SettingsSubRow(
                title = stringResource(R.string.sound_learned_taste, engine.learnedTaste.adjustmentCount),
                subtitle = stringResource(R.string.sound_learned_taste_subtitle),
                checked = engine.learnedTasteEnabled,
                onCheckedChange = { onIntent(SoundIntent.SetLearnedTasteEnabled(it)) },
                titleMaxLines = 2,
            )
            RowDivider()
            DestructiveRow(
                label = stringResource(R.string.sound_learned_taste_reset),
                onClick = { confirmReset = true },
            )
        }
    }

    if (engine.autoEqEnabled) {
        Spacer(Modifier.height(12.dp))
        AutoEqCurveCard(engine.autoEqBaselineBands, engine.effectiveEq.songDb)
    }

    if (confirmReset && device != null) {
        AlertDialog(
            onDismissRequest = { confirmReset = false },
            title = { Text(stringResource(R.string.sound_reset_confirm_title)) },
            text = { Text(stringResource(R.string.sound_reset_confirm_message, device.displayName)) },
            confirmButton = {
                TextButton(
                    onClick = {
                        confirmReset = false
                        onIntent(SoundIntent.ResetLearnedTaste)
                    },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.sound_reset_confirm_action))
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { confirmReset = false },
                    modifier = Modifier.heightIn(min = 48.dp),
                ) {
                    Text(stringResource(R.string.cancel))
                }
            },
        )
    }
}

// ---- 3. Equalizer ----------------------------------------------------------

@Composable
private fun EqualizerSection(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onOpenPresets: () -> Unit,
) {
    val c = state.controls
    val enabled = c.equalizerEnabled
    val haptics = rememberHaptics()
    val contentAlpha by animateFloatAsState(
        targetValue = if (enabled) 1f else 0.38f,
        animationSpec = tween(220),
        label = "soundEqualizerEnabled",
    )
    val match = state.engine.autoEqMatch
    val baseline = state.engine.autoEqBaselineBands

    SettingsGroup(header = stringResource(R.string.equalizer)) {
        SettingsRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.equalizer),
            subtitle = stringResource(R.string.equalizer_subtitle),
            trailing = {
                IosSwitch(
                    checked = enabled,
                    onCheckedChange = {
                        haptics.play(if (it) Haptic.ToggleOn else Haptic.ToggleOff)
                        onIntent(SoundIntent.SetEqualizerEnabled(it))
                    },
                )
            },
            onClick = {
                haptics.play(if (!enabled) Haptic.ToggleOn else Haptic.ToggleOff)
                onIntent(SoundIntent.SetEqualizerEnabled(!enabled))
            },
        )
    }

    Column(Modifier.graphicsLayer { alpha = contentAlpha }) {
        Spacer(Modifier.height(18.dp))
        SegmentedControl(
            options = EqualizerMode.entries.map { it.localizedLabel() },
            selectedIndex = EqualizerMode.entries.indexOf(c.equalizerMode),
            onSelect = { onIntent(SoundIntent.SetEqualizerMode(EqualizerMode.entries[it])) },
            enabled = enabled,
            modifier = Modifier
                .padding(horizontal = GROUP_INSET)
                .heightIn(min = 48.dp),
        )
        when (c.equalizerMode) {
            EqualizerMode.DYNAMIC -> {
                SettingsGroup(
                    header = stringResource(R.string.equalizer_tone),
                    footer = stringResource(
                        if (c.equalizerFocused) R.string.equalizer_focused_footer else R.string.equalizer_broad_footer,
                    ),
                ) {
                    TonePad(
                        x = c.equalizerToneX,
                        y = c.equalizerToneY,
                        onChange = { newX, newY -> onIntent(SoundIntent.SetEqualizerTone(newX, newY)) },
                        enabled = enabled,
                    )
                    ToneReadout(x = c.equalizerToneX, y = c.equalizerToneY)
                    RowDivider()
                    ChoiceRow(
                        label = stringResource(R.string.equalizer_broad),
                        selected = !c.equalizerFocused,
                        onClick = { onIntent(SoundIntent.SetEqualizerFocused(false)) },
                        enabled = enabled,
                    )
                    RowDivider()
                    ChoiceRow(
                        label = stringResource(R.string.equalizer_focused),
                        selected = c.equalizerFocused,
                        onClick = { onIntent(SoundIntent.SetEqualizerFocused(true)) },
                        enabled = enabled,
                    )
                }
            }

            EqualizerMode.MANUAL -> {
                SettingsGroup {
                    SettingsRow(
                        icon = SfIcons.GraphicEq,
                        title = stringResource(R.string.equalizer_preset),
                        value = c.equalizerPreset.localizedLabel(),
                        onClick = onOpenPresets,
                        enabled = enabled,
                    )
                }
                SettingsGroup(
                    header = stringResource(R.string.equalizer_15_header),
                    footer = stringResource(R.string.equalizer_15_footer),
                ) {
                    Grid15Sliders(
                        bands = c.equalizerBands,
                        onChange = { onIntent(SoundIntent.SetEqualizerBands(it)) },
                        enabled = enabled,
                    )
                    RowDivider()
                    DestructiveRow(
                        label = stringResource(R.string.equalizer_reset),
                        enabled = enabled,
                        onClick = { onIntent(SoundIntent.ResetEqualizerBands) },
                    )
                }
            }
        }
    }
}

@Composable
private fun AutoEqStatusBlock(activity: AutoEqActivity, engine: AudioEngineState) {
    val lowStyle = activity.styleConfidence < AutoEqTuning.MIN_STYLE_CONFIDENCE
    Column(Modifier.padding(horizontal = ROW_INSET, vertical = 12.dp)) {
        Text(
            text = activity.statusText,
            style = MaterialTheme.typography.bodyMedium,
            color = if (activity.bypassed || activity.reason == AutoEqReason.ERROR) {
                MaterialTheme.colorScheme.error
            } else {
                MaterialTheme.colorScheme.onSurface
            },
            modifier = Modifier.semantics { liveRegion = LiveRegionMode.Polite },
        )
        Spacer(Modifier.height(4.dp))
        val styleLabel = if (lowStyle) stringResource(R.string.sound_auto_style_low) else activity.style.label
        val confidence = (activity.styleConfidence * 100f).toInt().coerceIn(0, 100)
        Text(
            text = stringResource(R.string.sound_auto_style, styleLabel, confidence),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (activity.reason == AutoEqReason.ACTIVE) {
            val pending = activity.consecutiveWindowsOverThreshold
            val since = activity.timeSinceLastChangeMs
            val offsets = activity.finalOffsetsDb.joinToString(", ") { it.toString().take(5) }
            val status = if (since >= 0L) {
                stringResource(R.string.sound_auto_offsets_since, offsets, pending, since / 1000)
            } else {
                stringResource(R.string.sound_auto_offsets_status, offsets, pending)
            }
            Text(
                text = status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        if (engine.autoTarget == AutoEqTarget.BY_STYLE && lowStyle) {
            Text(
                text = stringResource(R.string.sound_auto_style_fallback),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

@Composable
private fun AutoEqCurveCard(bands: List<EqBand>, overlayDb: List<Float> = emptyList()) {
    val description = stringResource(R.string.sound_autoeq_curve_description)
    SettingsGroup(
        header = stringResource(R.string.sound_autoeq_curve),
        footer = stringResource(R.string.sound_autoeq_curve_footer),
    ) {
        val lineColor = MaterialTheme.colorScheme.primary
        val overlayColor = MaterialTheme.colorScheme.secondary
        val centerColor = MaterialTheme.colorScheme.outline
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(140.dp)
                .padding(horizontal = ROW_INSET, vertical = 14.dp)
                .semantics { contentDescription = description },
        ) {
            val samples = 96
            val values = FloatArray(samples + 1)
            var maxAbs = 3f
            for (i in 0..samples) {
                val fraction = i.toFloat() / samples
                val hz = 20f * (1000f).pow(fraction)
                val db = if (bands.isEmpty()) 0f else ParametricEq.responseDb(bands, hz)
                values[i] = db
                if (abs(db) > maxAbs) maxAbs = abs(db)
            }
            for (db in overlayDb) {
                if (abs(db) > maxAbs) maxAbs = abs(db)
            }
            val limit = maxAbs.coerceAtLeast(3f) * 1.15f
            val midY = size.height / 2f
            drawLine(
                color = centerColor.copy(alpha = 0.6f),
                start = Offset(0f, midY),
                end = Offset(size.width, midY),
                strokeWidth = 1.dp.toPx(),
            )
            val path = Path()
            values.forEachIndexed { index, db ->
                val x = size.width * index / samples
                val y = midY - (db / limit) * (size.height / 2f)
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            drawPath(path, lineColor, style = Stroke(width = 2.dp.toPx()))
            if (overlayDb.size >= 2) {
                val overlayPath = Path()
                overlayDb.forEachIndexed { index, db ->
                    val x = size.width * index / (overlayDb.size - 1)
                    val y = midY - (db / limit) * (size.height / 2f)
                    if (index == 0) overlayPath.moveTo(x, y) else overlayPath.lineTo(x, y)
                }
                drawPath(overlayPath, overlayColor, style = Stroke(width = 2.dp.toPx()))
            }
        }
    }
}

// ---- 4. Space --------------------------------------------------------------

@Composable
private fun SpaceSection(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onPickIrFile: () -> Unit,
) {
    SettingsGroup(header = stringResource(R.string.sound_space)) {
        if (state.spaceUnavailable) {
            Text(
                text = stringResource(
                    if (state.spaceUnavailableAtmos) {
                        R.string.sound_space_unavailable_atmos
                    } else {
                        R.string.sound_space_unavailable_multichannel
                    },
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = ROW_INSET, vertical = 16.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        } else {
            Column(Modifier.padding(horizontal = ROW_INSET, vertical = 14.dp)) {
                SegmentedControl(
                    options = listOf(
                        stringResource(R.string.off),
                        stringResource(R.string.sound_space_crossfeed),
                        stringResource(R.string.sound_space_widen),
                        stringResource(R.string.sound_space_room),
                    ),
                    selectedIndex = state.spaceMode.ordinal,
                    onSelect = { onIntent(SoundIntent.SetSpaceMode(SoundSpaceMode.entries[it])) },
                    modifier = Modifier.heightIn(min = 48.dp),
                )
            }
            when (state.spaceMode) {
                SoundSpaceMode.OFF -> Unit
                SoundSpaceMode.CROSSFEED -> CrossfeedControls(state, onIntent)
                SoundSpaceMode.WIDEN -> {
                    RowDivider()
                    Column(Modifier.padding(horizontal = ROW_INSET, vertical = 14.dp)) {
                        Text(
                            text = stringResource(R.string.spatial_audio_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        StageBypassNote(state.dsp.stage("spatial_widener")?.bypassReason)
                    }
                }
                SoundSpaceMode.ROOM -> RoomControls(state, onIntent, onPickIrFile)
            }
        }
    }
}

@Composable
private fun CrossfeedControls(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val c = state.controls
    val presets = listOf(CrossfeedPreset.DEFAULT, CrossfeedPreset.CHU_MOY, CrossfeedPreset.JAN_MEIER)
    val selectedIndex = presets.indexOf(c.crossfeedPreset)
    RowDivider()
    Column(Modifier.padding(horizontal = ROW_INSET, vertical = 12.dp)) {
        Text(
            text = stringResource(R.string.dsp_crossfeed_preset_label),
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Spacer(Modifier.height(8.dp))
        SegmentedControl(
            options = presets.map { crossfeedPresetLabel(it) },
            selectedIndex = selectedIndex,
            onSelect = { onIntent(SoundIntent.SetCrossfeedPreset(presets[it])) },
            modifier = Modifier.heightIn(min = 48.dp),
        )
        if (c.crossfeedPreset == CrossfeedPreset.CUSTOM) {
            Spacer(Modifier.height(6.dp))
            Text(
                text = stringResource(
                    R.string.sound_crossfeed_custom_value,
                    "${c.crossfeedCutoffHz.roundToInt()} Hz",
                    formatDb(c.crossfeedLevelDb),
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        StageBypassNote(state.dsp.stage("crossfeed")?.bypassReason)
    }
    RowDivider()
    AdvancedRow(expanded = advanced, onToggle = { advanced = !advanced })
    if (advanced) {
        RowDivider()
        SliderRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.dsp_crossfeed_cutoff),
            value = "${c.crossfeedCutoffHz.roundToInt()} Hz",
            sliderValue = c.crossfeedCutoffHz,
            onSliderValue = { onIntent(SoundIntent.SetCrossfeedCutoff(it)) },
            valueRange = CrossfeedSettings.MIN_CUTOFF_HZ..CrossfeedSettings.MAX_CUTOFF_HZ,
            steps = 0,
            sliderContentDescription = stringResource(R.string.dsp_crossfeed_cutoff),
        )
        SliderRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.dsp_crossfeed_level),
            value = formatDb(c.crossfeedLevelDb),
            sliderValue = c.crossfeedLevelDb,
            onSliderValue = { onIntent(SoundIntent.SetCrossfeedLevel(it)) },
            valueRange = CrossfeedSettings.MIN_LEVEL_DB..CrossfeedSettings.MAX_LEVEL_DB,
            steps = 0,
            sliderContentDescription = stringResource(R.string.dsp_crossfeed_level),
        )
    }
}

@Composable
private fun RoomControls(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onPickIrFile: () -> Unit,
) {
    val c = state.controls
    val info = state.irInfo
    RowDivider()
    if (info != null) {
        Column(Modifier.padding(horizontal = ROW_INSET, vertical = 14.dp)) {
            Text(
                text = info.fileName,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(2.dp))
            val duration = stringResource(R.string.sound_value_seconds, info.durationSeconds)
            val latency = state.dsp.stage("convolver")?.latencyFrames ?: 0
            Text(
                text = stringResource(R.string.sound_room_file_details, duration, latency),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            StageBypassNote(state.dsp.stage("convolver")?.bypassReason)
        }
        SliderRow(
            icon = SfIcons.Tune,
            title = stringResource(R.string.dsp_convolver_mix),
            value = percent(c.convolverMix),
            sliderValue = c.convolverMix,
            onSliderValue = { onIntent(SoundIntent.SetConvolverMix(it)) },
            valueRange = 0f..100f,
            steps = 0,
            sliderContentDescription = stringResource(R.string.dsp_convolver_mix),
        )
        RowDivider()
        DestructiveRow(
            label = stringResource(R.string.remove),
            onClick = { onIntent(SoundIntent.RemoveImpulseResponse) },
        )
        RowDivider()
        SettingsRow(
            icon = SfIcons.FileUpload,
            title = stringResource(R.string.sound_room_replace_file),
            onClick = onPickIrFile,
        )
    } else {
        SettingsRow(
            icon = SfIcons.FileUpload,
            title = stringResource(R.string.sound_room_choose_file),
            subtitle = stringResource(R.string.sound_room_choose_file_hint),
            onClick = onPickIrFile,
        )
    }
    if (state.irImporting) {
        RowDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ROW_INSET, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            CircularProgressIndicator(Modifier.size(20.dp), strokeWidth = 2.dp)
            Spacer(Modifier.width(10.dp))
            Text(
                text = stringResource(R.string.sound_room_importing),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
    state.irError?.let { error ->
        RowDivider()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ROW_INSET, vertical = 14.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.Top,
        ) {
            Icon(
                imageVector = SfIcons.Warning,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.error,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(8.dp))
            Text(
                text = stringResource(irErrorText(error)),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.error,
            )
        }
    }
}

private fun irErrorText(error: IrImportError): Int = when (error) {
    IrImportError.TOO_LONG -> R.string.sound_room_error_too_long
    IrImportError.UNSUPPORTED_FORMAT -> R.string.sound_room_error_unsupported
    IrImportError.IO -> R.string.sound_room_error_read
}

// ---- 5. Character ----------------------------------------------------------

@Composable
private fun CharacterSection(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
) {
    var warmthAdvanced by rememberSaveable { mutableStateOf(false) }
    var punchAdvanced by rememberSaveable { mutableStateOf(false) }
    val c = state.controls

    SettingsGroup(
        header = stringResource(R.string.dsp_warmth_title),
        footer = stringResource(R.string.sound_warmth_battery),
    ) {
        Column(Modifier.padding(horizontal = ROW_INSET, vertical = 12.dp)) {
            SegmentedControl(
                options = listOf(
                    stringResource(R.string.off),
                    stringResource(R.string.sound_warmth_tube),
                    stringResource(R.string.sound_warmth_tape),
                ),
                selectedIndex = c.warmthChoice.ordinal,
                onSelect = { onIntent(SoundIntent.SetWarmth(SoundWarmthChoice.entries[it])) },
                modifier = Modifier.heightIn(min = 48.dp),
            )
            StageBypassNote(state.dsp.stage("analog_warmth")?.bypassReason)
        }
        RowDivider()
        AdvancedRow(expanded = warmthAdvanced, onToggle = { warmthAdvanced = !warmthAdvanced })
        if (warmthAdvanced) {
            RowDivider()
            SliderRow(
                icon = SfIcons.Tune,
                title = stringResource(R.string.dsp_warmth_drive),
                value = percent(c.warmthDrive),
                sliderValue = c.warmthDrive,
                onSliderValue = { onIntent(SoundIntent.SetWarmthDrive(it)) },
                valueRange = 0f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_warmth_drive),
            )
            SliderRow(
                icon = SfIcons.Tune,
                title = stringResource(R.string.dsp_warmth_mix),
                value = percent(c.warmthMix),
                sliderValue = c.warmthMix,
                onSliderValue = { onIntent(SoundIntent.SetWarmthMix(it)) },
                valueRange = 0f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_warmth_mix),
            )
            SliderRow(
                icon = SfIcons.Tune,
                title = stringResource(R.string.dsp_warmth_tone),
                value = percent(c.warmthTone),
                sliderValue = c.warmthTone,
                onSliderValue = { onIntent(SoundIntent.SetWarmthTone(it)) },
                valueRange = 0f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_warmth_tone),
            )
        }
    }

    SettingsGroup(
        header = stringResource(R.string.sound_bass_depth),
        footer = if (state.subBassRouteLimited) {
            stringResource(R.string.dsp_subharmonic_route_warning)
        } else {
            stringResource(R.string.dsp_subharmonic_subtitle)
        },
    ) {
        SettingsSubRow(
            title = stringResource(R.string.dsp_subharmonic_title),
            checked = c.subHarmonicEnabled,
            onCheckedChange = { onIntent(SoundIntent.SetSubHarmonicEnabled(it)) },
        )
        SliderRow(
            icon = SfIcons.Waves,
            title = stringResource(R.string.dsp_subharmonic_level),
            value = percent(c.subHarmonicLevel),
            sliderValue = c.subHarmonicLevel,
            onSliderValue = { onIntent(SoundIntent.SetSubHarmonicLevel(it)) },
            valueRange = 0f..100f,
            steps = 0,
            subtitle = if (state.subBassRouteLimited) {
                stringResource(R.string.dsp_subharmonic_route_warning)
            } else {
                null
            },
            sliderContentDescription = stringResource(R.string.dsp_subharmonic_level),
        )
        StageBypassNote(
            reason = state.dsp.stage("sub_harmonic")?.bypassReason,
            modifier = Modifier.padding(horizontal = ROW_INSET),
        )
    }

    SettingsGroup(
        header = stringResource(R.string.sound_punch),
        footer = stringResource(R.string.dsp_transient_subtitle),
    ) {
        SettingsSubRow(
            title = stringResource(R.string.dsp_transient_title),
            checked = c.transientEnabled,
            onCheckedChange = { onIntent(SoundIntent.SetTransientEnabled(it)) },
        )
        StageBypassNote(
            reason = state.dsp.stage("transient_designer")?.bypassReason,
            modifier = Modifier.padding(horizontal = ROW_INSET),
        )
        RowDivider()
        AdvancedRow(expanded = punchAdvanced, onToggle = { punchAdvanced = !punchAdvanced })
        if (punchAdvanced) {
            RowDivider()
            SliderRow(
                icon = SfIcons.Tune,
                title = stringResource(R.string.dsp_transient_attack),
                value = signedPercent(c.transientAttack),
                sliderValue = c.transientAttack,
                onSliderValue = { onIntent(SoundIntent.SetTransientAttack(it)) },
                valueRange = -100f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_transient_attack),
            )
            SliderRow(
                icon = SfIcons.Tune,
                title = stringResource(R.string.dsp_transient_sustain),
                value = signedPercent(c.transientSustain),
                sliderValue = c.transientSustain,
                onSliderValue = { onIntent(SoundIntent.SetTransientSustain(it)) },
                valueRange = -100f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_transient_sustain),
            )
        }
    }
}

// ---- 6. Loudness -----------------------------------------------------------

@Composable
private fun LoudnessSection(
    state: SoundUiState,
    onIntent: (SoundIntent) -> Unit,
    onOpenLoudnessNormalization: () -> Unit,
) {
    var advanced by rememberSaveable { mutableStateOf(false) }
    val c = state.controls

    SettingsGroup(
        header = stringResource(R.string.sound_loudness),
        footer = stringResource(R.string.dsp_loudness_comp_relative_note),
    ) {
        SettingsSubRow(
            title = stringResource(R.string.sound_loudness_keep),
            subtitle = stringResource(R.string.dsp_loudness_comp_subtitle),
            checked = c.loudnessCompEnabled,
            onCheckedChange = { onIntent(SoundIntent.SetLoudnessCompEnabled(it)) },
            titleMaxLines = 2,
        )
        RowDivider()
        SliderRow(
            icon = SfIcons.VolumeUp,
            title = stringResource(R.string.dsp_loudness_comp_strength),
            value = percent(c.loudnessCompStrength),
            sliderValue = c.loudnessCompStrength,
            onSliderValue = { onIntent(SoundIntent.SetLoudnessCompStrength(it)) },
            valueRange = 0f..100f,
            steps = 0,
            sliderContentDescription = stringResource(R.string.dsp_loudness_comp_strength),
        )
        if (state.dsp.loudnessBassGainDb > 0.05f || state.dsp.loudnessTrebleGainDb > 0.05f) {
            Text(
                text = stringResource(
                    R.string.sound_loudness_gains,
                    state.dsp.loudnessBassGainDb,
                    state.dsp.loudnessTrebleGainDb,
                ),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier
                    .padding(horizontal = ROW_INSET, vertical = 4.dp)
                    .semantics { liveRegion = LiveRegionMode.Polite },
            )
        }
        RowDivider()
        AdvancedRow(expanded = advanced, onToggle = { advanced = !advanced })
        if (advanced) {
            RowDivider()
            SliderRow(
                icon = SfIcons.VolumeUp,
                title = stringResource(R.string.dsp_loudness_comp_reference),
                value = percent(c.loudnessCompReference),
                sliderValue = c.loudnessCompReference,
                onSliderValue = { onIntent(SoundIntent.SetLoudnessCompReference(it)) },
                valueRange = 0f..100f,
                steps = 0,
                sliderContentDescription = stringResource(R.string.dsp_loudness_comp_reference),
            )
            StageBypassNote(
                reason = state.dsp.stage("loudness_compensation")?.bypassReason,
                modifier = Modifier.padding(horizontal = ROW_INSET),
            )
        }
        RowDivider()
        SettingsRow(
            icon = SfIcons.VolumeUp,
            title = stringResource(R.string.loudness_normalization),
            subtitle = stringResource(R.string.sound_loudness_normalization_link_subtitle),
            onClick = onOpenLoudnessNormalization,
        )
    }
}

// ---- Shared bits -----------------------------------------------------------

@Composable
private fun BypassBanner(message: String) {
    SettingsGroup(footer = stringResource(R.string.sound_bypass_footer)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = ROW_INSET, vertical = 16.dp)
                .semantics { liveRegion = LiveRegionMode.Polite },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                imageVector = SfIcons.Info,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(20.dp),
            )
            Spacer(Modifier.width(10.dp))
            Text(
                text = message,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onBackground,
            )
        }
    }
}

@Composable
private fun AdvancedRow(
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .clickable(onClick = onToggle)
            .padding(horizontal = ROW_INSET, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            text = stringResource(R.string.sound_advanced),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.primary,
            modifier = Modifier.weight(1f),
        )
        Icon(
            imageVector = SfIcons.ChevronRight,
            contentDescription = stringResource(
                if (expanded) R.string.sound_advanced_collapse else R.string.sound_advanced_expand,
            ),
            tint = MaterialTheme.colorScheme.primary,
            modifier = Modifier
                .size(20.dp)
                .rotate(if (expanded) 90f else 0f),
        )
    }
}

@Composable
private fun StageBypassNote(
    reason: String?,
    modifier: Modifier = Modifier,
) {
    val text = stageBypassText(reason) ?: return
    Text(
        text = text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(top = 6.dp),
    )
}

@Composable
private fun stageBypassText(reason: String?): String? = when (reason) {
    null -> null
    "unsupported format" -> stringResource(R.string.dsp_bypass_unsupported_format)
    "bit-perfect" -> stringResource(R.string.dsp_bypass_bit_perfect)
    "passthrough" -> stringResource(R.string.dsp_bypass_passthrough)
    else -> reason
}

@Composable
private fun profileLabel(profile: SoundProfile): String = stringResource(
    when (profile) {
        SoundProfile.FLAT -> R.string.sound_profile_flat
        SoundProfile.WARM -> R.string.sound_profile_warm
        SoundProfile.BASS -> R.string.sound_profile_bass
        SoundProfile.VOCAL -> R.string.sound_profile_vocal
        SoundProfile.CUSTOM -> R.string.sound_profile_custom
    },
)

@Composable
private fun crossfeedPresetLabel(preset: CrossfeedPreset): String = stringResource(
    when (preset) {
        CrossfeedPreset.OFF -> R.string.off
        CrossfeedPreset.DEFAULT -> R.string.dsp_crossfeed_preset_default
        CrossfeedPreset.CHU_MOY -> R.string.dsp_crossfeed_preset_chu_moy
        CrossfeedPreset.JAN_MEIER -> R.string.dsp_crossfeed_preset_jan_meier
        CrossfeedPreset.CUSTOM -> R.string.dsp_crossfeed_preset_custom
    },
)

@Composable
private fun deviceCategoryLabel(category: DeviceCategory): String = stringResource(
    when (category) {
        DeviceCategory.BLUETOOTH -> R.string.sound_device_bluetooth
        DeviceCategory.CAR_BLUETOOTH -> R.string.sound_device_car_bluetooth
        DeviceCategory.CAR_PROJECTION -> R.string.sound_device_car_projection
        DeviceCategory.USB -> R.string.sound_device_usb
        DeviceCategory.WIRED -> R.string.sound_device_wired
        DeviceCategory.BUILTIN_SPEAKER -> R.string.sound_device_speaker
        DeviceCategory.OTHER -> R.string.sound_device_other
    },
)

@Composable
private fun autoEqTargetLabel(target: AutoEqTarget): String = stringResource(
    when (target) {
        AutoEqTarget.NEUTRAL -> R.string.sound_auto_target_neutral
        AutoEqTarget.WARM -> R.string.sound_auto_target_warm
        AutoEqTarget.BRIGHT -> R.string.sound_auto_target_bright
        AutoEqTarget.BASSY -> R.string.sound_auto_target_bassy
        AutoEqTarget.BY_STYLE -> R.string.sound_auto_target_by_style
    },
)

@Composable
private fun percent(value: Float): String =
    stringResource(R.string.sound_value_percent, value.roundToInt())

@Composable
private fun signedPercent(value: Float): String =
    if (value > 0.5f) {
        stringResource(R.string.sound_value_percent_plus, value.roundToInt())
    } else {
        stringResource(R.string.sound_value_percent, value.roundToInt())
    }

@Composable
private fun formatDb(value: Float): String = stringResource(R.string.sound_value_db, value)

// ---- Previews --------------------------------------------------------------

private fun previewState(
    bypass: SoundBypassMode? = null,
    bluetoothPermissionMissing: Boolean = false,
    noAutoEqMatch: Boolean = false,
    convolverError: IrImportError? = null,
): SoundUiState {
    val activeDevice = ActiveDeviceState("WH-1000XM5", "bluetooth_wh-1000xm5", DeviceCategory.BLUETOOTH)
    val match = if (noAutoEqMatch) {
        AutoEqMatchState()
    } else {
        AutoEqMatchState("sony_wh_1000xm5", "Sony WH-1000XM5", 0.92f, manual = false, applied = true)
    }
    val pcm = PcmOutputState(
        opened = true,
        encoding = "Float32",
        sampleRateHz = 96_000,
        isFloat = true,
        is16Bit = false,
        bitPerfect = bypass == SoundBypassMode.BIT_PERFECT,
        dspBypassed = bypass != null,
        bypassReason = when (bypass) {
            SoundBypassMode.BIT_PERFECT -> "bypassed: bit-perfect"
            SoundBypassMode.PASSTHROUGH -> "bypassed: compressed passthrough"
            null -> null
        },
    )
    val engine = AudioEngineState(
        activeDevice = activeDevice,
        autoEqMatch = match,
        learnedTaste = LearnedTasteState(active = true, adjustmentCount = 12, confidence = 0.7f),
        pcm = pcm,
        engineBypassReason = pcm.bypassReason,
        autoEqEnabled = true,
        autoStrengthPercent = 50f,
        learnedTasteEnabled = true,
        autoEqBaselineBands = if (noAutoEqMatch) {
            emptyList()
        } else {
            listOf(
                EqBand(EqBandType.PEAK, 120f, -2f, 0.9f),
                EqBand(EqBandType.PEAK, 3_500f, -1.5f, 1.2f),
            )
        },
    )
    val stages = listOf(
        StageStatus("equalizer", active = bypass == null, bypassed = bypass != null, latencyFrames = 0),
        StageStatus("loudness_compensation", active = bypass == null, bypassed = bypass != null, latencyFrames = 0),
        StageStatus("transient_designer", active = bypass == null, bypassed = bypass != null, latencyFrames = 0),
        StageStatus("sub_harmonic", active = bypass == null, bypassed = bypass != null, latencyFrames = 0),
        StageStatus("analog_warmth", active = bypass == null, bypassed = bypass != null, latencyFrames = if (bypass == null) 48 else 0),
        StageStatus("convolver", active = false, bypassed = true, latencyFrames = if (convolverError != null) 256 else 0),
        StageStatus("spatial_widener", active = false, bypassed = true, latencyFrames = 0),
        StageStatus("crossfeed", active = bypass == null, bypassed = bypass != null, latencyFrames = 0),
    )
    val dsp = DspStatus(
        stages = stages,
        totalLatencyFrames = if (bypass == null) 48 else 0,
        bypassReason = when (bypass) {
            SoundBypassMode.BIT_PERFECT -> "bit-perfect"
            SoundBypassMode.PASSTHROUGH -> "passthrough"
            null -> null
        },
        loudnessBassGainDb = if (bypass == null) 3.2f else 0f,
        loudnessTrebleGainDb = if (bypass == null) 1.1f else 0f,
        subBassRouteHint = false,
        anyStageActive = bypass == null,
    )
    val controls = SoundControls(
        crossfeedEnabled = convolverError == null,
        crossfeedPreset = if (convolverError == null) CrossfeedPreset.DEFAULT else CrossfeedPreset.OFF,
        spatialAudio = false,
        convolverEnabled = convolverError != null,
        convolverIrPath = if (convolverError != null) "/files/impulse_responses/studio_hall.wav" else "",
        warmthEnabled = true,
        warmthModel = WarmthModel.TUBE,
        warmthDrive = 30f,
        warmthMix = 40f,
        subHarmonicEnabled = true,
        subHarmonicLevel = 40f,
        transientEnabled = true,
        transientAttack = 20f,
        transientSustain = 0f,
        loudnessCompEnabled = true,
        loudnessCompStrength = 30f,
        equalizerEnabled = true,
        equalizerBands = EqualizerPreset.BASS_BOOST.bands,
        equalizerPreset = EqualizerPreset.BASS_BOOST,
    )
    return SoundUiState(
        engine = engine,
        dsp = dsp,
        controls = controls,
        profiles = listOf(
            AutoEqProfileSummary("sony_wh_1000xm5", "Sony WH-1000XM5", "oratory1990", 10),
            AutoEqProfileSummary("sony_wh_1000xm4", "Sony WH-1000XM4", "oratory1990", 10),
        ),
        selectedProfile = SoundProfile.CUSTOM,
        spaceMode = if (convolverError != null) SoundSpaceMode.ROOM else SoundSpaceMode.CROSSFEED,
        bypassMode = bypass,
        spaceUnavailable = false,
        spaceUnavailableAtmos = false,
        subBassRouteLimited = true,
        bluetoothPermissionGranted = !bluetoothPermissionMissing,
        bluetoothPermissionCard = bluetoothPermissionMissing,
        irInfo = if (convolverError != null) SoundIrInfo("studio_hall.wav", 1.25f) else null,
        irError = convolverError,
    )
}

@Composable
private fun SoundPreview(state: SoundUiState) {
    Surface(color = MaterialTheme.colorScheme.background) {
        SoundScreenContent(
            state = state,
            onIntent = {},
            onOpenPresets = {},
            onOpenLoudnessNormalization = {},
            onRequestBluetoothPermission = {},
            onPickIrFile = {},
            contentPadding = PaddingValues(0.dp),
        )
    }
}

@Preview(name = "Sound - normal", showBackground = true)
@Composable
private fun SoundPreviewNormal() {
    SoundPreview(previewState())
}

@Preview(name = "Sound - bypassed", showBackground = true)
@Composable
private fun SoundPreviewBypassed() {
    SoundPreview(previewState(bypass = SoundBypassMode.BIT_PERFECT))
}

@Preview(name = "Sound - no Bluetooth permission", showBackground = true)
@Composable
private fun SoundPreviewNoPermission() {
    SoundPreview(previewState(bluetoothPermissionMissing = true))
}

@Preview(name = "Sound - no AutoEQ match", showBackground = true)
@Composable
private fun SoundPreviewNoMatch() {
    SoundPreview(previewState(noAutoEqMatch = true))
}

@Preview(name = "Sound - convolver error (dark)", showBackground = true, uiMode = Configuration.UI_MODE_NIGHT_YES)
@Composable
private fun SoundPreviewConvolverError() {
    SoundPreview(previewState(convolverError = IrImportError.UNSUPPORTED_FORMAT))
}
