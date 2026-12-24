package me.magnum.melonds.multiplayer

import android.content.Context
import android.net.wifi.WifiManager
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import me.magnum.melonds.R
import me.magnum.melonds.ui.theme.SpaceGrotesk
import me.magnum.melonds.ui.theme.watermelon
import org.json.JSONArray
import org.json.JSONObject
import java.net.Inet4Address
import java.net.NetworkInterface

private data class LanGame(val address: String, val name: String, val players: Int, val maximum: Int)

private data class LanPlayer(val id: Int, val name: String, val status: Int, val ping: Int, val local: Boolean)

private fun JSONArray?.objects(): List<JSONObject> = if (this == null) emptyList() else (0 until length()).map { getJSONObject(it) }

private fun localAddresses(): List<String> = runCatching {
    NetworkInterface.getNetworkInterfaces().toList()
        .filter { it.isUp && !it.isLoopback && !it.isPointToPoint && !it.name.startsWith("rmnet") && !it.name.startsWith("p2p") }
        .flatMap { it.inetAddresses.toList() }
        .filter { it is Inet4Address && it.isSiteLocalAddress }
        .mapNotNull { it.hostAddress }
        .distinct()
}.getOrDefault(emptyList())

/** Local network multiplayer, compatible with the LAN mode of desktop melonDS. */
@Composable
fun MultiplayerLan(
    viewModel: MultiplayerViewModel,
    actions: MultiplayerActions,
    onDirect: () -> Unit,
    onProfile: () -> Unit,
) {
    val colors = watermelon
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val scope = rememberCoroutineScope()
    val status by viewModel.status.collectAsState()
    val profile by viewModel.profile.collectAsState()
    val roms by viewModel.roms.collectAsState()
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<Int?>(null) }
    var closing by remember { mutableStateOf(false) }
    var addresses by remember { mutableStateOf(emptyList<String>()) }
    val preferences = remember { context.getSharedPreferences("watermelon_multiplayer", Context.MODE_PRIVATE) }
    var target by rememberSaveable { mutableStateOf(preferences.getString("lan_host", null).orEmpty()) }
    val focus = remember { FocusRequester() }

    val mode = status.optInt("mode")
    val hosting = mode == MultiplayerSession.MODE_LAN_HOST
    val connected = hosting || mode == MultiplayerSession.MODE_LAN_CLIENT
    val games = remember(status) {
        status.optJSONArray("rooms").objects().map {
            LanGame(it.optString("ip"), it.optString("name"), it.optInt("players"), it.optInt("maximum"))
        }
    }
    val players = remember(status) {
        status.optJSONArray("players").objects().map {
            LanPlayer(it.optInt("id"), it.optString("name"), it.optInt("status"), it.optInt("ping"), it.optBoolean("local"))
        }
    }

    // look for games while the page is visible. broadcasts are filtered by many Wi-Fi drivers without a multicast lock
    LaunchedEffect(connected, busy) {
        if (connected || busy) return@LaunchedEffect
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            val lock = runCatching {
                (context.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager)
                    .createMulticastLock("watermelon-lan").apply {
                        setReferenceCounted(false)
                        acquire()
                    }
            }.getOrNull()
            try {
                MultiplayerSession.startLanDiscovery(context)
                awaitCancellation()
            } finally {
                withContext(NonCancellable) {
                    MultiplayerSession.stopLanDiscovery()
                    runCatching { lock?.release() }
                }
            }
        }
    }
    LaunchedEffect(Unit) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                addresses = withContext(Dispatchers.IO) { localAddresses() }
                delay(3000)
            }
        }
    }
    LaunchedEffect(connected) { runCatching { focus.requestFocus() } }

    fun open(host: String?) {
        if (busy) return
        busy = true
        error = null
        scope.launch {
            try {
                val result = MultiplayerSession.startLan(context, profile.nickname, host)
                error = when {
                    result == -2 -> R.string.multiplayer_finish_game
                    result != 0 -> if (host == null) R.string.mp_lan_hostfail else R.string.mp_lan_failed
                    else -> null
                }
                if (result == 0 && host != null) preferences.edit().putString("lan_host", host).apply()
                viewModel.poll()
            } catch (failure: Exception) {
                if (failure is CancellationException) throw failure
                android.util.Log.e("Multiplayer", "Could not start the LAN session", failure)
                error = if (host == null) R.string.mp_lan_hostfail else R.string.mp_lan_failed
            } finally {
                busy = false
            }
        }
    }

    fun leave() {
        closing = false
        scope.launch {
            if (MultiplayerSession.stop() == -2) error = R.string.multiplayer_finish_game
            viewModel.poll()
        }
    }

    BackHandler { if (connected) closing = true else actions.exit() }

    Column(Modifier.fillMaxSize()) {
        MultiplayerHeader(stringResource(R.string.mp_lan_title), onBack = { if (connected) closing = true else actions.exit() }) {
            Pressable(onClick = onProfile, modifier = Modifier.size(48.dp), shape = RoundedCornerShape(24.dp),
                background = colors.surface2, border = null, label = stringResource(R.string.mp_profile_cd, profile.nickname)) {
                MultiplayerAvatar(profile, 32.dp, Modifier.align(Alignment.Center))
            }
        }
        LazyColumn(Modifier.weight(1f).fillMaxWidth().padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            item {
                Column(Modifier.padding(top = 12.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    LanText(stringResource(when {
                        hosting -> R.string.mp_lan_hosting
                        connected -> R.string.mp_lan_joined
                        else -> R.string.mp_lan_intro
                    }))
                    if (addresses.isEmpty()) LanText(stringResource(R.string.mp_lan_nonet), warning = true)
                    else LanTitle(stringResource(R.string.mp_lan_yours, addresses.joinToString(" · ")))
                    error?.let { LanText(stringResource(it), warning = true) }
                    if (!connected && !busy && status.optString("error").isNotEmpty() && error == null)
                        LanText(stringResource(R.string.mp_lan_lost), warning = true)
                    if (busy) LanText(stringResource(R.string.mp_lan_connecting))
                }
            }
            if (connected) {
                item { LanTitle(stringResource(R.string.mp_lan_players)) }
                items(players.filter { it.status != 0 }, key = { "player${it.id}" }) { player ->
                    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        TileTitle(player.name, Modifier.weight(1f))
                        Mono(when {
                            player.status == 4 -> stringResource(R.string.mp_lan_lost)
                            player.local -> "✓"
                            else -> "${player.ping} ms"
                        }, size = 13.sp)
                    }
                }
                item { LanText(stringResource(R.string.mp_lan_tip)) }
                item { LanTitle(stringResource(R.string.mp_lan_choose)) }
                if (roms.isEmpty()) item { LanText(stringResource(R.string.mp_lan_norom)) }
                items(roms, key = { it.uri.toString() }) { rom ->
                    MenuTile({ actions.launchRom(rom) }, Modifier.fillMaxWidth().heightIn(min = 56.dp)
                        .let { if (rom === roms.first()) it.focusRequester(focus) else it }) {
                        GameArt(rom, rom.config.customName ?: rom.name, Modifier.size(40.dp).clip(RoundedCornerShape(6.dp)))
                        TileTitle(rom.config.customName ?: rom.name, Modifier.weight(1f).padding(start = 12.dp))
                    }
                }
            } else {
                item {
                    LanTile(stringResource(R.string.mp_lan_create), stringResource(R.string.mp_lan_create_sub),
                        !busy && addresses.isNotEmpty(), Modifier.focusRequester(focus)) { open(null) }
                }
                item { LanTitle(stringResource(R.string.mp_lan_found)) }
                if (games.isEmpty()) item { LanText(stringResource(R.string.mp_lan_empty)) }
                items(games, key = { "game${it.address}" }) { game ->
                    LanTile(game.name, "${game.address} · ${game.players}/${game.maximum}",
                        !busy && game.players < game.maximum) { open(game.address) }
                }
                item {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        LanTitle(stringResource(R.string.mp_lan_address))
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            WatermelonField(target, { target = it.trim().take(64) }, Modifier.weight(1f), KeyboardType.Uri)
                            PillButton(stringResource(R.string.mp_lan_connect), { open(target) }, enabled = !busy && target.isNotEmpty())
                        }
                    }
                }
                item {
                    LanTile(stringResource(R.string.mp_lan_direct), stringResource(R.string.mp_lan_direct_sub), !busy,
                        Modifier.padding(top = 16.dp, bottom = 16.dp), onDirect)
                }
            }
        }
    }
    if (closing) ConfirmOverlay(
        title = stringResource(if (hosting) R.string.mp_close_title else R.string.mp_leave_title),
        body = stringResource(if (hosting) R.string.mp_close_body else R.string.mp_lan_leave_body),
        actions = listOf(
            stringResource(if (hosting) R.string.mp_close_room else R.string.mp_leave) to { leave() },
            stringResource(R.string.mp_keep_open) to actions.exit,
            stringResource(R.string.mp_stay) to { closing = false },
        ),
        onDismiss = { closing = false },
    )
}

@Composable
private fun LanTitle(text: String) {
    Text(text, color = watermelon.text, fontFamily = SpaceGrotesk, fontWeight = FontWeight.SemiBold, fontSize = 18.sp,
        modifier = Modifier.padding(top = 8.dp))
}

@Composable
private fun LanText(text: String, warning: Boolean = false) {
    Text(text, color = if (warning) watermelon.goldText else watermelon.text2, fontSize = 14.sp, lineHeight = 19.sp)
}

@Composable
private fun LanTile(title: String, detail: String, enabled: Boolean, modifier: Modifier = Modifier, onClick: () -> Unit) {
    MenuTile(onClick, modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = enabled, dim = !enabled) {
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            TileTitle(title)
            Mono(detail, size = 11.sp, spacing = 0.sp, lines = 2)
        }
    }
}
