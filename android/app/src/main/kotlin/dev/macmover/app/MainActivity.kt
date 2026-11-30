package dev.macmover.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.WindowInsetsSides
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.only
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.DialogProperties
import dev.macmover.relay.Relay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

class MainActivity : ComponentActivity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    enableEdgeToEdge()
    if (Build.VERSION.SDK_INT >= 33 &&
      checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
    ) requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
    val state = RelayState.get(this)
    setContent { MoverTheme { MoverScreen(state) } }
  }
}

@Composable
private fun MoverTheme(content: @Composable () -> Unit) {
  val dark = isSystemInDarkTheme()
  val context = LocalContext.current
  val scheme = when {
    Build.VERSION.SDK_INT >= 31 -> if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    dark -> darkColorScheme(primary = Color(0xFF9FB4FF), secondary = Color(0xFF7FD8C4))
    else -> lightColorScheme(primary = Color(0xFF3B57D9), secondary = Color(0xFF00897B))
  }
  MaterialTheme(colorScheme = scheme, content = content)
}

/** Bumps once a second and whenever the relay reports a change, so the screen re-reads its state. */
@Composable
private fun rememberTick(state: RelayState): Int {
  var tick by remember { mutableIntStateOf(0) }
  DisposableEffect(state) {
    val listener = Runnable { tick++ }
    state.addListener(listener)
    onDispose { state.removeListener(listener) }
  }
  LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
  return tick
}

@Composable
private fun MoverScreen(state: RelayState) {
  val tick = rememberTick(state)
  val context = LocalContext.current
  val running = state.running
  val addrs = remember(tick) { Net.labeled(context) }
  val transfers = remember(tick) { state.relay?.let { state.progress.snapshot(it.activeTransfers()) } ?: emptyList() }
  val devices = remember(tick) { state.allowlist.all() }
  val pending = remember(tick) { state.pending() }
  // Read the phone's folder off the main thread, every few seconds: the screen must not slow the relay.
  var phoneFiles by remember { mutableStateOf<List<dev.macmover.relay.PhoneFiles.Entry>?>(null) }
  LaunchedEffect(tick / 3) {
    if (DownloadsStore.supported()) {
      phoneFiles = withContext(Dispatchers.IO) { runCatching { DownloadsStore(context).list() }.getOrNull() }
    }
  }
  val phoneCheck = remember { state.phoneCheck() }

  // A Surface, not a Box with a background: it also sets the content colour, so text with no colour of its
  // own (the title) is light in dark mode instead of the default black.
  Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surfaceContainerLowest, contentColor = MaterialTheme.colorScheme.onSurface) {
    Column(
      Modifier.fillMaxSize()
        .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top + WindowInsetsSides.Horizontal))
        .verticalScroll(rememberScrollState())
        .padding(horizontal = 16.dp, vertical = 12.dp),
      verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
      Header()
      StatusCard(running, addrs) {
        val i = Intent(context, RelayService::class.java)
          .setAction(if (running) RelayService.ACTION_STOP else RelayService.ACTION_START)
        if (running) context.startService(i) else context.startForegroundService(i)
      }
      if (running) TransferCard(transfers)
      if (running) KeepAliveCard(tick)
      if (running) SetupCard(addrs)
      phoneFiles?.let { PhoneFilesCard(it) }
      MacsCard(devices, phoneCheck) {
        try { state.allowlist.remove(it.fingerprint()) } catch (e: Exception) { Toast.makeText(context, e.message, Toast.LENGTH_SHORT).show() }
        state.changed()
      }
      LogCard(tick, state)
      Spacer(Modifier.navigationBarsPadding().height(8.dp))
    }
  }
  pending.firstOrNull()?.let { p -> ApprovalDialog(p, onAnswer = { ok -> state.resolve(p.id, ok) }) }
}

@Composable
private fun Header() {
  Column(Modifier.padding(top = 8.dp, start = 4.dp)) {
    Text("Mac Mover", style = MaterialTheme.typography.headlineLarge, fontWeight = FontWeight.SemiBold)
    Text(
      "Moves files between your Macs through this phone",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
  }
}

@Composable
private fun SectionCard(
  modifier: Modifier = Modifier,
  container: Color = MaterialTheme.colorScheme.surfaceContainer,
  content: @Composable () -> Unit,
) {
  Card(
    modifier.fillMaxWidth().animateContentSize(),
    shape = RoundedCornerShape(28.dp),
    colors = CardDefaults.cardColors(containerColor = container),
  ) { Column(Modifier.padding(20.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) { content() } }
}

@Composable
private fun CardTitle(text: String, trailing: String? = null) {
  Row(verticalAlignment = Alignment.CenterVertically) {
    Text(text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
    if (trailing != null) Text(trailing, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

/** A status light. Static on purpose: an endless animation redraws every frame and costs CPU. */
@Composable
private fun StatusDot(on: Boolean) {
  val color = if (on) Color(0xFF34C759) else MaterialTheme.colorScheme.outline
  Box(Modifier.size(20.dp).clip(CircleShape).background(color.copy(alpha = 0.25f)), contentAlignment = Alignment.Center) {
    Box(Modifier.size(10.dp).clip(CircleShape).background(color))
  }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun StatusCard(running: Boolean, addrs: List<Net.Addr>, onToggle: () -> Unit) {
  val context = LocalContext.current
  SectionCard(container = if (running) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceContainer) {
    val onColor = if (running) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurface
    Row(verticalAlignment = Alignment.CenterVertically) {
      StatusDot(running)
      Spacer(Modifier.width(10.dp))
      Text(if (running) "Relay on" else "Relay off", style = MaterialTheme.typography.titleLarge, color = onColor, fontWeight = FontWeight.SemiBold)
    }
    Text(
      if (running) "Join both Macs to this phone's hotspot (or the same Wi-Fi) and use this address. The screen can be off."
      else "Start the relay, then turn on the hotspot.",
      style = MaterialTheme.typography.bodyMedium,
      color = onColor,
    )
    if (running) {
      if (addrs.isEmpty()) {
        Text("No Wi-Fi or hotspot address yet.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error)
      }
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        addrs.forEach { a ->
          Surface(
            shape = RoundedCornerShape(16.dp),
            color = MaterialTheme.colorScheme.surface,
            modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable { copy(context, a.ip) },
          ) {
            Column(Modifier.padding(horizontal = 14.dp, vertical = 10.dp)) {
              Text(a.kind.uppercase(), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.primary, letterSpacing = 1.sp)
              Text(a.ip, style = MaterialTheme.typography.titleMedium, fontFamily = FontFamily.Monospace)
            }
          }
        }
      }
    }
    if (running) {
      val on = MaterialTheme.colorScheme.onPrimaryContainer
      OutlinedButton(
        onToggle, Modifier.fillMaxWidth().height(52.dp),
        colors = ButtonDefaults.outlinedButtonColors(contentColor = on),
        border = BorderStroke(1.dp, on.copy(alpha = 0.6f)),
      ) { Text("Stop relay", style = MaterialTheme.typography.titleMedium) }
    } else {
      Button(onToggle, Modifier.fillMaxWidth().height(56.dp)) { Text("Start relay", style = MaterialTheme.typography.titleMedium) }
    }
  }
}

@Composable
private fun TransferCard(transfers: List<Progress.Snap>) {
  SectionCard {
    CardTitle("Transfer", if (transfers.size > 1) "${transfers.size} streams" else null)
    if (transfers.isEmpty()) {
      Text("No transfer running. Waiting for a Mac to send.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    transfers.forEachIndexed { i, t ->
      if (i > 0) HorizontalDivider()
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("${t.from}  →  ${t.to}", style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.Medium)
        if (t.label.isNotEmpty()) Text(t.label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        if (t.percent >= 0) {
          LinearProgressIndicator(progress = { t.percent / 100f }, modifier = Modifier.fillMaxWidth().height(8.dp).clip(CircleShape))
        } else {
          LinearProgressIndicator(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape))
        }
        Row(horizontalArrangement = Arrangement.SpaceBetween, modifier = Modifier.fillMaxWidth()) {
          Stat(if (t.percent >= 0) "${t.percent}%" else Relay.human(t.sent), if (t.percent >= 0) "${Relay.human(t.sent)} of ${Relay.human(t.total)}" else "sent")
          Stat("${Relay.human(t.rate.toLong())}/s", "speed")
          Stat(if (t.eta.isNotEmpty()) t.eta else Progress.clock(t.elapsedS.toDouble()), if (t.eta.isNotEmpty()) "left" else "elapsed")
        }
      }
    }
  }
}

@Composable
private fun Stat(value: String, label: String) {
  Column {
    Text(value, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
    Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

private fun isXiaomi() = Build.MANUFACTURER.equals("xiaomi", true) || Build.BRAND.equals("redmi", true) || Build.BRAND.equals("poco", true)

/** Android, and HyperOS more so, pauses background apps; ask once to be left alone. */
@SuppressLint("BatteryLife")
@Composable
private fun KeepAliveCard(tick: Int) {
  val context = LocalContext.current
  val pm = context.getSystemService(PowerManager::class.java)
  val exempt = remember(tick) { pm.isIgnoringBatteryOptimizations(context.packageName) }
  var autostartOpened by remember { mutableStateOf(false) }
  if (exempt && (!isXiaomi() || autostartOpened)) return
  SectionCard(container = MaterialTheme.colorScheme.tertiaryContainer) {
    CardTitle("Keep relaying with the screen off")
    Text(
      if (isXiaomi()) "HyperOS stops background apps to save battery. Allow Mac Mover to run in the background and to autostart, or a long copy can stop when the screen turns off."
      else "Allow Mac Mover to run in the background, or Android may pause a long copy when the screen turns off.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onTertiaryContainer,
    )
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
      if (!exempt) {
        FilledTonalButton({
          context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:" + context.packageName)))
        }) { Text("Allow background") }
      }
      if (isXiaomi()) {
        FilledTonalButton({ autostartOpened = true; openAutostart(context) }) { Text("Autostart") }
      }
    }
  }
}

private fun openAutostart(context: Context) {
  val miui = Intent().setComponent(ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"))
  val details = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + context.packageName))
  try { context.startActivity(miui) } catch (e: Exception) { context.startActivity(details) }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun SetupCard(addrs: List<Net.Addr>) {
  if (addrs.isEmpty()) return
  val context = LocalContext.current
  var chosen by remember { mutableStateOf(addrs.first().ip) }
  if (addrs.none { it.ip == chosen }) chosen = addrs.first().ip
  var byHand by remember { mutableStateOf(false) }
  var open by remember { mutableStateOf(false) }
  val port = RelayService.PORT
  val prompt = "Run `curl --noproxy '*' -fsS http://$chosen:$port/agent.md` and follow the runbook it prints."
  val fetch = "curl --noproxy '*' -fsSO http://$chosen:$port/mover.mjs"
  val pair = "node mover.mjs pair --relay $chosen"

  // Folded by default: a Mac with the repo runs /mover-receive and needs none of this. It is for a
  // bare Mac (no git, no repo access, no Node) or for someone without the repo.
  SectionCard {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Column(Modifier.weight(1f)) {
        Text("Set up a Mac without the repo", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        if (!open) Text("A Claude prompt that needs nothing installed", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
      TextButton({ open = !open }) { Text(if (open) "Hide" else "Show") }
    }
    AnimatedVisibility(open) { Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
    Text(
      "Paste this into Claude Code on the new Mac. It installs Node in the home folder (no admin), pairs and starts receiving.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (addrs.size > 1) {
      FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        addrs.forEach { a -> FilterChip(selected = a.ip == chosen, onClick = { chosen = a.ip }, label = { Text("${a.kind} ${a.ip}") }) }
      }
    }
    Code(prompt)
    Button({ copy(context, prompt) }, Modifier.fillMaxWidth()) { Text("Copy Claude prompt") }
    TextButton({ byHand = !byHand }) { Text(if (byHand) "Hide commands" else "Commands by hand") }
    AnimatedVisibility(byHand) {
      Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("On each Mac:", style = MaterialTheme.typography.labelLarge)
        Code("$fetch\n$pair")
        FilledTonalButton({ copy(context, "$fetch && $pair") }) { Text("Copy commands") }
        Text("Then", style = MaterialTheme.typography.labelLarge)
        Code("new Mac:  node mover.mjs recv --relay $chosen --parallel 4\nold Mac:  node mover.mjs send --relay $chosen -rlptgoH --partial SRC/ DEST/")
      }
    }
    } }
  }
}

@Composable
private fun Code(text: String) {
  Surface(shape = RoundedCornerShape(14.dp), color = MaterialTheme.colorScheme.surfaceContainerHighest, modifier = Modifier.fillMaxWidth()) {
    Text(text, Modifier.padding(12.dp), fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall)
  }
}

@Composable
private fun PhoneFilesCard(files: List<dev.macmover.relay.PhoneFiles.Entry>) {
  SectionCard {
    CardTitle("Phone files", if (files.isNotEmpty()) files.size.toString() else null)
    Text(
      "Download/Mac Mover. A paired Mac puts and gets files here with \"mover phone\"; to offer a file to your Macs, share it to Mac Mover.",
      style = MaterialTheme.typography.bodyMedium,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    files.sortedByDescending { it.modified }.take(8).forEach { f ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        Text(f.name, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f), maxLines = 1)
        Spacer(Modifier.width(12.dp))
        Text(sizeText(f.size), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
      }
    }
    if (files.size > 8) Text("and ${files.size - 8} more", style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
  }
}

private fun sizeText(n: Long): String = when {
  n >= 1_000_000_000 -> "%.1f GB".format(n / 1e9)
  n >= 1_000_000 -> "%.1f MB".format(n / 1e6)
  n >= 1_000 -> "%.0f KB".format(n / 1e3)
  else -> "$n B"
}

@Composable
private fun MacsCard(devices: List<Relay.Device>, phoneCheck: String, onRemove: (Relay.Device) -> Unit) {
  var removing by remember { mutableStateOf<Relay.Device?>(null) }
  SectionCard {
    CardTitle("Paired Macs", if (devices.isNotEmpty()) devices.size.toString() else null)
    Text(
      "This phone: check $phoneCheck. \"mover pair\" prints it on the Mac; they should match.",
      style = MaterialTheme.typography.bodySmall,
      fontFamily = FontFamily.Monospace,
      color = MaterialTheme.colorScheme.onSurfaceVariant,
    )
    if (devices.isEmpty()) {
      Text("None yet. A Mac asks with \"mover pair\" and you approve it here.", style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
    devices.forEach { d ->
      Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(40.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer), contentAlignment = Alignment.Center) {
          Text(d.name.take(1).uppercase(), style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSecondaryContainer)
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
          Text(d.name, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
          Text("check " + d.checkNumber(), style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        IconButton({ removing = d }) { Icon(Icons.Filled.Delete, contentDescription = "Remove ${d.name}") }
      }
    }
  }
  removing?.let { d ->
    AlertDialog(
      onDismissRequest = { removing = null },
      title = { Text("Remove ${d.name}?") },
      text = { Text("It will need to pair again before it can send or receive.") },
      confirmButton = { TextButton({ onRemove(d); removing = null }) { Text("Remove") } },
      dismissButton = { TextButton({ removing = null }) { Text("Cancel") } },
    )
  }
}

@Composable
private fun LogCard(tick: Int, state: RelayState) {
  var open by remember { mutableStateOf(false) }
  val lines = remember(tick, open) { if (open) state.logLines().takeLast(40) else emptyList() }
  SectionCard(container = MaterialTheme.colorScheme.surfaceContainerLow) {
    Row(verticalAlignment = Alignment.CenterVertically) {
      Text("Log", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f))
      TextButton({ open = !open }) { Text(if (open) "Hide" else "Show") }
    }
    if (open) Code(if (lines.isEmpty()) "(empty)" else lines.joinToString("\n"))
  }
}

@Composable
private fun ApprovalDialog(p: RelayState.Pending, onAnswer: (Boolean) -> Unit) {
  AlertDialog(
    onDismissRequest = {},
    properties = DialogProperties(dismissOnBackPress = false, dismissOnClickOutside = false),
    icon = { Icon(Icons.Filled.Lock, contentDescription = null) },
    title = { Text("Pair \"${p.name}\"?", textAlign = TextAlign.Center) },
    text = {
      Column(horizontalAlignment = Alignment.CenterHorizontally, modifier = Modifier.fillMaxWidth()) {
        Text("Approve only if the Mac shows this check number", style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(16.dp))
        Text(p.check, style = MaterialTheme.typography.displaySmall, fontFamily = FontFamily.Monospace, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary)
        Spacer(Modifier.height(12.dp))
        Text("Key " + p.fingerprint, style = MaterialTheme.typography.labelSmall, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)
      }
    },
    confirmButton = { Button({ onAnswer(true) }, colors = ButtonDefaults.buttonColors()) { Text("Approve") } },
    dismissButton = { TextButton({ onAnswer(false) }) { Text("Deny") } },
  )
}

private fun copy(context: Context, text: String) {
  context.getSystemService(ClipboardManager::class.java).setPrimaryClip(ClipData.newPlainText("mover", text))
  if (Build.VERSION.SDK_INT < 33) Toast.makeText(context, "Copied", Toast.LENGTH_SHORT).show()
}
