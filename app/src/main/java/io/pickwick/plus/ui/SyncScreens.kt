package io.pickwick.plus.ui

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Handler
import android.os.Looper
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import io.pickwick.plus.data.BoardConfig
import io.pickwick.plus.data.ConfigReceiver
import io.pickwick.plus.data.ConfigSender
import io.pickwick.plus.data.SendResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.security.SecureRandom
import java.util.ArrayDeque

/**
 * "Send to TV" board sync, both ends. The phone finds the TV over NSD, the
 * user copies a 4-digit code off the TV screen, and [ConfigSender] pushes the
 * whole [BoardConfig] envelope in one shot. The code doubles as consent: you
 * can only type it if you're looking at the TV.
 */
private const val NSD_SERVICE_TYPE = "_pickwickplus._tcp."

/** NsdManager may uniquify ("Pickwick+ (2)") on collision — harmless, the
 *  phone matches on service type, not name. */
private const val NSD_SERVICE_NAME = "Pickwick+"

/** Two minutes: long enough to fetch the phone from another room, short
 *  enough that a forgotten screen isn't an open door on the LAN. */
private const val IMPORT_WINDOW_SECONDS = 120

// ---------------------------------------------------------------------------
// TV side

@Composable
fun ImportFromPhoneScreen(onDone: (imported: Boolean) -> Unit) {
    val context = LocalContext.current
    // The receiver caps wrong guesses at 5, so 4 digits of SecureRandom is
    // plenty; %04d keeps a leading-zero code four characters on screen and
    // on the wire.
    val code = remember { "%04d".format(SecureRandom().nextInt(10_000)) }
    var announceFailed by remember { mutableStateOf(false) }
    var secondsLeft by remember { mutableIntStateOf(IMPORT_WINDOW_SECONDS) }
    // The receiver's accept thread and NSD's binder threads both need to end
    // the screen; onDone must only ever run on the main thread.
    val mainHandler = remember { Handler(Looper.getMainLooper()) }
    val currentOnDone by rememberUpdatedState(onDone)

    DisposableEffect(Unit) {
        // applicationContext: the apply outlives any single recomposition, and
        // must not pin the activity from a background thread.
        val appContext = context.applicationContext
        val receiver = ConfigReceiver(code) { json ->
            // Applied here, on the accept thread, so a failed apply throws
            // through onConfig and the phone sees "invalid" — not a success
            // for a config that never landed.
            BoardConfig.apply(appContext, json)
            mainHandler.post { currentOnDone(true) }
        }
        // Logcat is adb-gated, and scripted device tests read the code from
        // it; anyone with adb owns the device anyway.
        android.util.Log.i("PickwickPlus", "import code: $code")

        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager
        val serviceInfo = NsdServiceInfo().apply {
            serviceName = NSD_SERVICE_NAME
            serviceType = NSD_SERVICE_TYPE
            port = receiver.port
        }
        val listener = object : NsdManager.RegistrationListener {
            // All callbacks arrive on binder threads; compose state may only
            // change on main.
            override fun onServiceRegistered(info: NsdServiceInfo) {}
            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                // Discovery is a convenience: without the announcement the
                // phone's list stays empty and the user cancels, but the
                // receiver keeps listening in case a phone connects anyway.
                mainHandler.post { announceFailed = true }
            }
            override fun onServiceUnregistered(info: NsdServiceInfo) {}
            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {}
        }
        nsdManager.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)

        onDispose {
            // runCatching guards the never-registered / already-unregistered
            // cases — unregisterService throws IllegalArgumentException for
            // both, and teardown must not care which race it lost.
            runCatching { nsdManager.unregisterService(listener) }
            receiver.close()
        }
    }

    LaunchedEffect(Unit) {
        while (secondsLeft > 0) {
            delay(1_000)
            secondsLeft--
        }
        currentOnDone(false)
    }

    BackHandler { onDone(false) }

    Surface(Modifier.fillMaxSize()) {
        Column(
            Modifier.fillMaxSize().padding(32.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                "Import from phone",
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold
            )
            Spacer(Modifier.height(24.dp))
            Text(
                code,
                style = MaterialTheme.typography.displayLarge,
                fontWeight = FontWeight.Bold,
                color = MaterialTheme.colorScheme.primary
            )
            Spacer(Modifier.height(24.dp))
            Text(
                "On your phone: the share icon at the top of the board, then enter this code",
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (announceFailed) {
                Spacer(Modifier.height(8.dp))
                Text(
                    "Couldn't announce on the network — the phone may not find this TV",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.error
                )
            }
            Spacer(Modifier.height(16.dp))
            Text(
                "This code works for another %d:%02d".format(
                    secondsLeft / 60, secondsLeft % 60
                ),
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(32.dp))
            OutlinedButton(
                onClick = { onDone(false) },
                modifier = Modifier.dpadFocusHighlight(RoundedCornerShape(20.dp))
            ) {
                Text("Cancel")
            }
        }
    }
}

// ---------------------------------------------------------------------------
// Phone side

/** A discovered-and-resolved TV: everything [ConfigSender.send] needs. */
private data class TvTarget(val name: String, val host: String, val port: Int)

@Composable
fun SendToTvScreen(onDone: () -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var targets by remember { mutableStateOf(listOf<TvTarget>()) }
    var selected by remember { mutableStateOf<TvTarget?>(null) }
    var code by remember { mutableStateOf("") }
    var sending by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<SendResult?>(null) }
    var discoveryFailed by remember { mutableStateOf(false) }
    // NSD's discovery and resolve callbacks arrive on binder threads; every
    // state change (and the resolve queue below) is marshalled to main so
    // one thread owns all of it.
    val mainHandler = remember { Handler(Looper.getMainLooper()) }

    DisposableEffect(Unit) {
        val nsdManager = context.getSystemService(Context.NSD_SERVICE) as NsdManager

        // The classic NSD trap: NsdManager runs ONE resolve at a time — a
        // second resolveService while one is in flight fails with
        // FAILURE_ALREADY_ACTIVE and that service is simply lost. Found
        // services queue here and resolve strictly serially. All queue state
        // is touched only on the main handler.
        val pending = ArrayDeque<NsdServiceInfo>()
        var resolving = false

        fun resolveNext() {
            if (resolving) return
            val next = pending.poll() ?: return
            resolving = true
            nsdManager.resolveService(next, object : NsdManager.ResolveListener {
                override fun onServiceResolved(info: NsdServiceInfo) {
                    mainHandler.post {
                        resolving = false
                        val host = info.host?.hostAddress
                        if (host != null) {
                            val target = TvTarget(info.serviceName, host, info.port)
                            targets = targets.filterNot { it.name == target.name } + target
                        }
                        resolveNext()
                    }
                }
                override fun onResolveFailed(info: NsdServiceInfo, errorCode: Int) {
                    // Dropped, not retried: if the TV is really there its
                    // announcement will be found (and queued) again.
                    mainHandler.post {
                        resolving = false
                        resolveNext()
                    }
                }
            })
        }

        val discoveryListener = object : NsdManager.DiscoveryListener {
            override fun onServiceFound(info: NsdServiceInfo) {
                // Reported type formatting varies by platform version (the
                // trailing dot comes and goes) — trim before comparing, or a
                // real TV gets filtered out on some devices.
                if (info.serviceType.trim('.') != NSD_SERVICE_TYPE.trim('.')) return
                mainHandler.post {
                    pending.add(info)
                    resolveNext()
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {
                mainHandler.post {
                    // Lost services arrive unresolved — the name is the only
                    // key both sides share.
                    targets = targets.filterNot { it.name == info.serviceName }
                    pending.removeIf { it.serviceName == info.serviceName }
                }
            }
            override fun onDiscoveryStarted(serviceType: String) {}
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                mainHandler.post { discoveryFailed = true }
            }
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
        }
        nsdManager.discoverServices(
            NSD_SERVICE_TYPE, NsdManager.PROTOCOL_DNS_SD, discoveryListener
        )

        onDispose {
            // Guarded: stopServiceDiscovery throws IllegalArgumentException
            // when start failed (the listener was never active).
            runCatching { nsdManager.stopServiceDiscovery(discoveryListener) }
        }
    }

    // The usual household has exactly one TV; make that case zero-tap.
    LaunchedEffect(targets) {
        if (selected == null && targets.size == 1) selected = targets.first()
    }

    BackHandler { onDone() }

    val send: (TvTarget) -> Unit = { target ->
        sending = true
        result = null
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                // Collected at send time, not screen-open time: the snapshot
                // must include anything edited while this screen sat open.
                val json = BoardConfig.collect(context.applicationContext)
                ConfigSender.send(target.host, target.port, code, json)
            }
            sending = false
            result = r
        }
    }

    Surface(Modifier.fillMaxSize()) {
        Column(Modifier.fillMaxSize()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 4.dp, end = 16.dp, top = 8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onDone) {
                    Icon(Icons.Default.ArrowBack, contentDescription = "Back")
                }
                Text(
                    "Send to TV",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f)
                )
            }
            when {
                result is SendResult.Ok -> Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center
                ) {
                    Text(
                        "Sent — the TV has your board now",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Spacer(Modifier.height(24.dp))
                    Button(onClick = onDone) { Text("Done") }
                }
                sending -> Box(Modifier.fillMaxSize(), Alignment.Center) {
                    CircularProgressIndicator()
                }
                selected != null -> {
                    val target = selected!!
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Text(
                            target.name,
                            style = MaterialTheme.typography.titleMedium
                        )
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Enter the code shown on the TV",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Spacer(Modifier.height(16.dp))
                        OutlinedTextField(
                            value = code,
                            onValueChange = { new ->
                                code = new.filter { it.isDigit() }.take(4)
                            },
                            singleLine = true,
                            keyboardOptions = KeyboardOptions(
                                keyboardType = KeyboardType.NumberPassword
                            ),
                            label = { Text("4-digit code") },
                            modifier = Modifier.width(200.dp)
                        )
                        // The failure stays on screen through the retry — the
                        // code field above is the retry.
                        when (val r = result) {
                            is SendResult.Rejected -> {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    if (r.error == "bad code") {
                                        "Wrong code — check the TV screen"
                                    } else {
                                        "The TV refused the transfer (${r.error})"
                                    },
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                            }
                            is SendResult.Failed -> {
                                Spacer(Modifier.height(8.dp))
                                Text(
                                    "Couldn't reach the TV",
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.error
                                )
                                Text(
                                    r.message,
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            else -> {}
                        }
                        Spacer(Modifier.height(24.dp))
                        Button(
                            onClick = { send(target) },
                            enabled = code.length == 4
                        ) {
                            Text("Send")
                        }
                    }
                }
                else -> Column(
                    Modifier.fillMaxSize().padding(32.dp),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Spacer(Modifier.height(48.dp))
                    CircularProgressIndicator(Modifier.size(32.dp))
                    Spacer(Modifier.height(16.dp))
                    Text(
                        "Looking for your TV…",
                        style = MaterialTheme.typography.bodyLarge
                    )
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "Open Pickwick+ on the TV and choose Import from phone",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (discoveryFailed) {
                        Spacer(Modifier.height(8.dp))
                        Text(
                            "Couldn't search this network",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error
                        )
                    }
                    Spacer(Modifier.height(16.dp))
                    LazyColumn(Modifier.fillMaxWidth()) {
                        items(targets, key = { it.name }) { target ->
                            OutlinedButton(
                                onClick = { selected = target },
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 4.dp)
                            ) {
                                Text(target.name)
                            }
                        }
                    }
                }
            }
        }
    }
}
