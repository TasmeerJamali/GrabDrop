package app.grabdrop.ui.screens

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import app.grabdrop.BuildConfig
import app.grabdrop.core.node.Visibility
import app.grabdrop.data.Sensitivity
import app.grabdrop.net.ControllerUi
import app.grabdrop.net.DeviceUi
import app.grabdrop.ui.AppViewModel
import app.grabdrop.ui.Screen
import app.grabdrop.ui.components.DeviceAvatar
import app.grabdrop.ui.components.Glyphs
import app.grabdrop.ui.theme.Mono
import app.grabdrop.camera.GESTURES_NEED_ANDROID_9
import app.grabdrop.camera.HAND_GESTURES_SUPPORTED
import app.grabdrop.ui.theme.Palette

@Composable
fun SettingsScreen(vm: AppViewModel, ui: ControllerUi) {
    val name by vm.settings.deviceName.collectAsStateWithLifecycle()
    val visibility by vm.settings.visibility.collectAsStateWithLifecycle()
    val sensitivity by vm.settings.sensitivity.collectAsStateWithLifecycle()
    val haptics by vm.settings.haptics.collectAsStateWithLifecycle()
    val ready by vm.settings.readyMode.collectAsStateWithLifecycle()
    val beamWatch by vm.settings.beamWatch.collectAsStateWithLifecycle()
    val privateBeams by vm.settings.privateBeams.collectAsStateWithLifecycle()
    val context = androidx.compose.ui.platform.LocalContext.current
    val handDebug by vm.settings.handDebug.collectAsStateWithLifecycle()
    val manual by vm.settings.manualPeers.collectAsStateWithLifecycle()
    var editedName by rememberSaveable(name) { mutableStateOf(name) }
    var unpairTarget by remember { mutableStateOf<DeviceUi?>(null) }
    val focus = LocalFocusManager.current

    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp, bottom = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = { vm.back() }) { Icon(Glyphs.Back, contentDescription = "Back", tint = Palette.Text) }
            Text("Settings", style = MaterialTheme.typography.titleLarge)
        }
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 16.dp, vertical = 4.dp)) {
            Section("This phone") {
                OutlinedTextField(
                    value = editedName, onValueChange = { editedName = it.take(64) }, singleLine = true,
                    label = { Text("Name other phones see") }, modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { vm.settings.setDeviceName(editedName); focus.clearFocus() }),
                    trailingIcon = {
                        if (editedName != name) TextButton(onClick = { vm.settings.setDeviceName(editedName); focus.clearFocus() }) { Text("Save") }
                    },
                )
                Spacer(Modifier.height(12.dp))
                val addresses = ui.network.addresses.mapNotNull { it.hostAddress }
                Info("Address", if (addresses.isEmpty()) "Not on a local network" else addresses.joinToString() + "  ·  port ${ui.port}")
                ui.fingerprint?.let { Info("Security key", it.split(' ').take(8).joinToString(" "), mono = true) }
            }

            Section("Who can drop things here") {
                Choice("Paired phones only", "Recommended. Only phones you have paired with can offer you anything.", visibility == Visibility.PAIRED_ONLY) {
                    vm.settings.setVisibility(Visibility.PAIRED_ONLY)
                }
                Choice("Everyone nearby for 10 minutes", "Any GrabDrop phone on this network can offer you something. You still catch it with your hand.", visibility == Visibility.EVERYONE) {
                    vm.settings.setVisibility(Visibility.EVERYONE)
                }
                Choice("Nobody", "Receiving is off. You can still send.", visibility == Visibility.RECEIVING_OFF) {
                    vm.settings.setVisibility(Visibility.RECEIVING_OFF)
                }
            }

            Section("Hand gestures") {
                if (HAND_GESTURES_SUPPORTED) {
                    for (s in Sensitivity.values()) Choice(s.label, s.detail, sensitivity == s) { vm.settings.setSensitivity(s) }
                    Spacer(Modifier.height(4.dp))
                } else {
                    Text(
                        "$GESTURES_NEED_ANDROID_9. On this phone the Grab, Catch and Put it back buttons do the same.",
                        style = MaterialTheme.typography.bodyMedium, color = Palette.TextDim, modifier = Modifier.padding(vertical = 6.dp),
                    )
                }
                Toggle("Vibrate on grab and catch", haptics) { vm.settings.setHaptics(it) }
                Toggle("Ready mode: catch with GrabDrop closed", ready) { on ->
                    vm.settings.setReadyMode(on)
                    if (on) app.grabdrop.service.ReadyService.start(context) else app.grabdrop.service.ReadyService.stop(context)
                }
                Text(
                    "Paired phones can drop on this one while GrabDrop is closed: when one of them grabs something, the camera " +
                        "watches for your hand opening over this phone, only until it is caught. A notification shows while it is on.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.padding(bottom = 6.dp),
                )
                if (HAND_GESTURES_SUPPORTED) Toggle("Show what the camera sees (for troubleshooting)", handDebug) { vm.settings.setHandDebug(it) }
            }

            Section("No network at all") {
                Text(
                    "With no Wi-Fi, Bluetooth or mobile data, a phone beams what you grabbed from its screen: hold it face down " +
                        "a hand's length above the other phone, or tap Beam. The other phone catches it with its camera and answers with a chime.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.padding(vertical = 6.dp),
                )
                Toggle("Catch beams by themselves when there is no network", beamWatch) { vm.settings.setBeamWatch(it) }
                Text(
                    "While GrabDrop is open with no network, the front camera watches for a beam held over this phone. Nothing is " +
                        "recorded or sent anywhere. Off: tap Catch beam instead.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.padding(bottom = 6.dp),
                )
                Toggle("Private beams", privateBeams) { vm.settings.setPrivateBeams(it) }
                Text(
                    "What this phone beams is sealed for the phone that catches it: that phone chimes a one-time key, and only it can " +
                        "open what arrives, even if someone films the screen. Needs the microphone. Off: beams anyone's camera can read.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.padding(bottom = 6.dp),
                )
            }

            Section("Paired phones") {
                val paired = ui.devices.filter { it.paired }
                if (paired.isEmpty()) Text("None yet. Tap a nearby phone on the main screen to pair.", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
                for (d in paired) {
                    Row(Modifier.fillMaxWidth().padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
                        DeviceAvatar(d.name, d.deviceId, 40.dp)
                        Column(Modifier.padding(start = 12.dp).weight(1f)) {
                            Text(d.name, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(if (d.online) "Nearby now" else "Not nearby", style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
                        }
                        TextButton(onClick = { unpairTarget = d }) { Text("Unpair", color = Palette.Danger) }
                    }
                }
                if (manual.isNotEmpty()) {
                    Spacer(Modifier.height(8.dp))
                    Text("Added by address", style = MaterialTheme.typography.labelMedium, color = Palette.TextDim)
                    for (m in manual) {
                        Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                            Text("${m.name}  ·  ${m.host}:${m.port}", style = MaterialTheme.typography.bodySmall, modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
                            TextButton(onClick = { vm.controller.forgetManual(m.deviceId) }) { Text("Forget", color = Palette.TextDim) }
                        }
                    }
                }
            }

            Section("Privacy") {
                Text(
                    "Files go straight from one phone to the other over your local network, encrypted with TLS. " +
                        "Hand tracking runs on this phone and no camera image ever leaves it. GrabDrop has no servers, no accounts and no analytics.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextDim,
                )
            }

            Section("About") {
                Info("Version", BuildConfig.VERSION_NAME)
                Text(
                    "Hand tracking uses Google MediaPipe (Apache 2.0), with its usage reporting removed.",
                    style = MaterialTheme.typography.bodySmall, color = Palette.TextFaint,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = 8.dp).clip(RoundedCornerShape(12.dp)).clickable { vm.open(Screen.Licenses) }.padding(vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("Open-source licenses", style = MaterialTheme.typography.titleSmall, modifier = Modifier.weight(1f))
                    Text("View", style = MaterialTheme.typography.labelLarge, color = Palette.Accent)
                }
            }
            Spacer(Modifier.height(24.dp))
        }
    }

    unpairTarget?.let { d ->
        AlertDialog(
            onDismissRequest = { unpairTarget = null },
            containerColor = Palette.Panel,
            title = { Text("Unpair ${d.name}?") },
            text = { Text("It won't be able to drop things here until you pair again.", color = Palette.TextDim) },
            confirmButton = { Button(onClick = { vm.controller.unpair(d.deviceId); unpairTarget = null }) { Text("Unpair") } },
            dismissButton = { TextButton(onClick = { unpairTarget = null }) { Text("Cancel") } },
        )
    }
}

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Spacer(Modifier.height(14.dp))
    Text(title.uppercase(), style = MaterialTheme.typography.labelSmall, color = Palette.TextFaint, modifier = Modifier.padding(start = 6.dp, bottom = 8.dp))
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(20.dp)).background(Palette.Panel).border(1.dp, Palette.Line, RoundedCornerShape(20.dp)).padding(16.dp),
        content = content,
    )
}

@Composable
private fun Info(label: String, value: String, mono: Boolean = false) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp)) {
        Text(label, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim, modifier = Modifier.weight(0.35f))
        Text(value, style = if (mono) MaterialTheme.typography.bodySmall.copy(fontFamily = Mono) else MaterialTheme.typography.bodySmall, modifier = Modifier.weight(0.65f))
    }
}

@Composable
private fun Choice(title: String, detail: String, selected: Boolean, onSelect: () -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable(onClick = onSelect).padding(vertical = 6.dp), verticalAlignment = Alignment.CenterVertically) {
        RadioButton(selected = selected, onClick = onSelect, colors = RadioButtonDefaults.colors(selectedColor = Palette.Accent))
        Column(Modifier.padding(start = 4.dp)) {
            Text(title, style = MaterialTheme.typography.titleSmall)
            Text(detail, style = MaterialTheme.typography.bodySmall, color = Palette.TextDim)
        }
    }
}

@Composable
private fun Toggle(title: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).clickable { onChange(!checked) }.padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f).padding(end = 12.dp))
        Switch(checked = checked, onCheckedChange = onChange, colors = SwitchDefaults.colors(checkedTrackColor = Palette.Accent))
    }
}
