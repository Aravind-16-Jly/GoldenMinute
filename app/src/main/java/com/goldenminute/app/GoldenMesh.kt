package com.goldenminute.app

import android.Manifest
import android.annotation.SuppressLint
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.google.android.gms.nearby.Nearby
import com.google.android.gms.nearby.connection.AdvertisingOptions
import com.google.android.gms.nearby.connection.ConnectionInfo
import com.google.android.gms.nearby.connection.ConnectionLifecycleCallback
import com.google.android.gms.nearby.connection.ConnectionResolution
import com.google.android.gms.nearby.connection.ConnectionsClient
import com.google.android.gms.nearby.connection.DiscoveredEndpointInfo
import com.google.android.gms.nearby.connection.DiscoveryOptions
import com.google.android.gms.nearby.connection.EndpointDiscoveryCallback
import com.google.android.gms.nearby.connection.Payload
import com.google.android.gms.nearby.connection.PayloadCallback
import com.google.android.gms.nearby.connection.PayloadTransferUpdate
import com.google.android.gms.nearby.connection.Strategy
import org.json.JSONObject
import java.util.UUID

fun requiredMeshPermissions(): Array<String> {
    val permissions = mutableListOf<String>()
    if (Build.VERSION.SDK_INT >= 23) {
        permissions.add(Manifest.permission.ACCESS_FINE_LOCATION)
        permissions.add(Manifest.permission.ACCESS_COARSE_LOCATION)
    }
    if (Build.VERSION.SDK_INT >= 31) {
        permissions.add(Manifest.permission.BLUETOOTH_SCAN)
        permissions.add(Manifest.permission.BLUETOOTH_CONNECT)
        permissions.add(Manifest.permission.BLUETOOTH_ADVERTISE)
    }
    if (Build.VERSION.SDK_INT >= 33) {
        permissions.add("android.permission.NEARBY_WIFI_DEVICES")
    }
    if (Build.VERSION.SDK_INT >= 37) {
        permissions.add("android.permission.ACCESS_LOCAL_NETWORK")
    }
    return permissions.toTypedArray()
}

fun meshPermissionsGranted(context: Context): Boolean {
    return requiredMeshPermissions().all { permission ->
        ContextCompat.checkSelfPermission(context, permission) == PackageManager.PERMISSION_GRANTED
    }
}

data class RescueIncident(
    val id: String,
    val created: Long,
    val description: String,
    val location: String,
    val demo: Boolean
) {
    fun json(): JSONObject = JSONObject()
        .put("id", id)
        .put("created", created)
        .put("description", description)
        .put("location", location)
        .put("demo", demo)

    fun message(): String = if (demo) {
        "GoldenMinute TEST ONLY — no emergency\nIncident ${id.take(8)}"
    } else {
        "GoldenMinute emergency request\n$description\n$location\nIncident ${id.take(8)}"
    }

    fun fresh(): Boolean = System.currentTimeMillis() - created in -120000L..1800000L

    companion object {
        fun parse(raw: String): RescueIncident? = runCatching {
            require(raw.length <= 12000)
            val json = JSONObject(raw)
            val id = json.getString("id")
            UUID.fromString(id)
            RescueIncident(
                id, json.getLong("created"),
                json.getString("description").take(1000),
                json.getString("location").take(1000),
                json.getBoolean("demo")
            )
        }.getOrNull()
    }
}

/** Foreground-only, mutually verified peer exchange. All forwarding is user initiated. */
@SuppressLint("MissingPermission")
class GoldenMesh(context: Context) {
    private val appContext = context.applicationContext
    private val client: ConnectionsClient = Nearby.getConnectionsClient(appContext)
    private val main = Handler(Looper.getMainLooper())
    private val serviceId = "com.goldenminute.app.GoldenMesh.v3"
    private val name = "GM-${UUID.randomUUID().toString().take(5)}"
    private var generation = 0
    private val requesting = mutableSetOf<String>()
    private val verifiedLocally = mutableSetOf<String>()
    private val sentTo = mutableSetOf<Pair<String, String>>()
    private val seen = mutableSetOf<String>()
    private val receivedFrom = mutableMapOf<String, MutableSet<String>>()

    var running: Boolean by mutableStateOf(false)
        private set
    var status: String by mutableStateOf("Start on both participating phones.")
        private set
    var discovered: Map<String, String> by mutableStateOf(emptyMap<String, String>())
        private set
    var pending: Map<String, String> by mutableStateOf(emptyMap<String, String>())
        private set
    var connected: Set<String> by mutableStateOf(emptySet<String>())
        private set
    var incoming: List<RescueIncident> by mutableStateOf(emptyList<RescueIncident>())
        private set
    var acknowledged: Set<String> by mutableStateOf(emptySet<String>())
        private set

    private fun ui(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post { block() }
    }

    private fun active(token: Int): Boolean = running && token == generation

    private fun reportError(error: Exception) {
        status = error.localizedMessage ?: "Nearby operation failed."
    }

    private fun lifecycle(token: Int): ConnectionLifecycleCallback {
        return object : ConnectionLifecycleCallback() {
            override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
                ui {
                    if (active(token)) {
                        discovered = discovered + (endpointId to info.endpointName.take(80))
                        pending = pending + (endpointId to info.authenticationDigits)
                        status = "Compare the verification code on both phones."
                    } else if (!running) {
                        client.rejectConnection(endpointId)
                    }
                }
            }

            override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
                ui {
                    if (active(token)) {
                        requesting.remove(endpointId)
                        pending = pending - endpointId
                        if (result.status.isSuccess && endpointId in verifiedLocally) {
                            connected = connected + endpointId
                            status = "Verified peer connected."
                        } else {
                            verifiedLocally.remove(endpointId)
                            if (result.status.isSuccess) client.disconnectFromEndpoint(endpointId)
                            status = "Connection not established or not verified: ${result.status.statusCode}"
                        }
                    }
                }
            }

            override fun onDisconnected(endpointId: String) {
                ui {
                    if (active(token)) {
                        connected = connected - endpointId
                        pending = pending - endpointId
                        discovered = discovered - endpointId
                        requesting.remove(endpointId)
                        verifiedLocally.remove(endpointId)
                        sentTo.removeAll { it.first == endpointId }
                        receivedFrom.values.forEach { it.remove(endpointId) }
                        status = "Peer disconnected."
                    }
                }
            }
        }
    }

    private fun discovery(token: Int): EndpointDiscoveryCallback {
        return object : EndpointDiscoveryCallback() {
            override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
                ui {
                    if (active(token) && info.serviceId == serviceId) {
                        discovered = discovered + (endpointId to info.endpointName.take(80))
                        status = "Peer discovered; tap Connect."
                    }
                }
            }

            override fun onEndpointLost(endpointId: String) {
                ui {
                    if (active(token) && endpointId !in connected && endpointId !in pending) {
                        discovered = discovered - endpointId
                    }
                }
            }
        }
    }

    fun start() {
        if (running) return
        val missing = requiredMeshPermissions().filter {
            ContextCompat.checkSelfPermission(appContext, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isNotEmpty()) {
            status = "Missing permissions: ${missing.joinToString { it.substringAfterLast('.') }}"
            return
        }
        val radiosReady = runCatching {
            val bluetooth = appContext.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager
            val wifi = appContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            bluetooth?.adapter?.isEnabled == true && wifi?.isWifiEnabled == true
        }.getOrDefault(false)
        if (!radiosReady) {
            status = "Turn on Bluetooth and Wi-Fi (internet is not required)."
            return
        }
        generation += 1
        val token = generation
        running = true
        status = "Starting offline advertising…"
        val advertisingOptions = AdvertisingOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        val discoveryOptions = DiscoveryOptions.Builder().setStrategy(Strategy.P2P_CLUSTER).build()
        fun fail(exception: Exception) {
            ui {
                if (active(token)) {
                    stop()
                    reportError(exception)
                }
            }
        }
        client.startAdvertising(name, serviceId, lifecycle(token), advertisingOptions)
            .addOnSuccessListener {
                if (active(token)) {
                    status = "Starting peer discovery…"
                    client.startDiscovery(serviceId, discovery(token), discoveryOptions)
                        .addOnSuccessListener {
                            if (active(token)) status = "Advertising and discovering • offline ready"
                        }
                        .addOnFailureListener { exception -> fail(exception) }
                } else if (!running) {
                    client.stopAdvertising()
                }
            }
            .addOnFailureListener { exception -> fail(exception) }
    }

    fun connect(id: String) {
        if (!running || id !in discovered || id in connected || id in pending || !requesting.add(id)) return
        val token = generation
        status = "Requesting connection…"
        client.requestConnection(name, id, lifecycle(token)).addOnFailureListener { exception ->
            if (active(token)) {
                requesting.remove(id)
                reportError(exception)
            }
        }
    }

    fun reject(id: String) {
        pending = pending - id
        requesting.remove(id)
        verifiedLocally.remove(id)
        client.rejectConnection(id)
        status = "Connection declined."
    }

    fun accept(id: String) {
        if (!running || id !in pending) return
        val token = generation
        pending = pending - id
        verifiedLocally.add(id)
        requesting.add(id)
        status = "Waiting for the other phone to verify…"
        val callback = object : PayloadCallback() {
            override fun onPayloadReceived(endpointId: String, payload: Payload) {
                if (payload.type != Payload.Type.BYTES) return
                val bytes = payload.asBytes() ?: return
                if (bytes.size > 16000) return
                ui {
                    if (active(token) && endpointId in connected) {
                        receive(endpointId, String(bytes, Charsets.UTF_8))
                    }
                }
            }

            override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
                ui {
                    if (active(token) && update.status == PayloadTransferUpdate.Status.FAILURE) {
                        status = "Transfer failed; no delivery confirmed."
                    }
                }
            }
        }
        client.acceptConnection(id, callback).addOnFailureListener { exception ->
            if (active(token)) {
                requesting.remove(id)
                verifiedLocally.remove(id)
                reportError(exception)
            }
        }
    }

    fun send(i: RescueIncident) {
        if (!i.fresh()) {
            status = "Incident expired (30 minutes). Create a new alert."
            return
        }
        if (!running || connected.isEmpty()) {
            status = "Connect a verified peer first."
            return
        }
        val previousSenders = receivedFrom[i.id].orEmpty()
        val peers = connected.filter { it !in previousSenders }
        if (peers.isEmpty()) {
            status = "No other connected peers to forward this incident to."
            return
        }
        seen.add(i.id)
        val packet = JSONObject().put("type", "SOS").put("incident", i.json())
            .toString().toByteArray(Charsets.UTF_8)
        if (packet.size > 16000) {
            status = "SOS packet is too large."
            return
        }
        val token = generation
        status = "Submitting SOS to ${peers.size} peer(s); waiting for acknowledgment."
        for (id in peers) {
            val key = Pair(id, i.id)
            sentTo.add(key)
            client.sendPayload(id, Payload.fromBytes(packet)).addOnFailureListener { exception ->
                if (active(token)) {
                    sentTo.remove(key)
                    reportError(exception)
                }
            }
        }
    }

    private fun receive(id: String, raw: String) {
        val packet = runCatching { JSONObject(raw) }.getOrNull() ?: return
        when (packet.optString("type")) {
            "SOS" -> {
                val body = packet.optJSONObject("incident") ?: return
                val incident = RescueIncident.parse(body.toString()) ?: return
                if (!incident.fresh()) return
                receivedFrom.getOrPut(incident.id) { mutableSetOf() }.add(id)
                if (seen.add(incident.id)) {
                    incoming = (listOf(incident) + incoming).take(30)
                    status = if (incident.demo) "Test SOS received" else "Emergency request received"
                }
                // Receipt only, not proof of medical assistance or persistent storage.
                val ack = JSONObject().put("type", "ACK").put("id", incident.id)
                    .toString().toByteArray(Charsets.UTF_8)
                val token = generation
                client.sendPayload(id, Payload.fromBytes(ack)).addOnFailureListener { exception ->
                    if (active(token)) status = "SOS received, but acknowledgment failed: ${exception.localizedMessage}"
                }
            }
            "ACK" -> {
                val incidentId = packet.optString("id")
                if (Pair(id, incidentId) in sentTo) {
                    acknowledged = acknowledged + incidentId
                    status = "Peer acknowledged receipt (not rescue confirmation)."
                }
            }
        }
    }

    fun stop() {
        generation += 1
        running = false
        runCatching { client.stopDiscovery() }
        runCatching { client.stopAdvertising() }
        runCatching { client.stopAllEndpoints() }
        discovered = emptyMap()
        pending = emptyMap()
        connected = emptySet()
        requesting.clear()
        verifiedLocally.clear()
        sentTo.clear()
        receivedFrom.clear()
        status = "Stopped • start to discover peers"
    }
}
