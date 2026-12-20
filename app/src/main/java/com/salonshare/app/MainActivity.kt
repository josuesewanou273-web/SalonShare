package com.salonshare.app

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import android.provider.OpenableColumns
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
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
import java.io.File
import java.io.FileOutputStream
import kotlin.concurrent.thread

/**
 * SalonShare : un telephone cree un "salon" (le hub), les autres le rejoignent.
 * - Le hub peut envoyer des fichiers a TOUS les telephones en meme temps.
 * - Tous les telephones peuvent envoyer au hub en meme temps.
 * Technique : Nearby Connections, strategie P2P_STAR (1 hub, N telephones).
 */
class MainActivity : AppCompatActivity() {

    private enum class Role { NONE, HUB, SPOKE }

    private class Transfer(val outgoing: Boolean, val peer: String, var name: String) {
        var percent = 0
        var state = 0 // 0 = en cours, 1 = termine, 2 = echec
    }

    private val serviceId = "com.salonshare.app.salon"
    private val strategy = Strategy.P2P_STAR
    private val myName = "${Build.MODEL} #${(10..99).random()}"

    private lateinit var connections: ConnectionsClient
    private var role = Role.NONE

    private val peers = LinkedHashMap<String, String>()        // endpointId -> nom
    private val pendingNames = HashMap<String, String>()       // endpointId -> nom (avant acceptation)
    private val foundSalons = LinkedHashMap<String, String>()  // endpointId -> nom du salon
    private val transfers = LinkedHashMap<Long, Transfer>()    // payloadId -> transfert
    private val incoming = HashMap<Long, Payload>()            // fichiers en cours de reception
    private val receivedNames = HashMap<Long, String>()        // payloadId -> nom de fichier recu

    private lateinit var tvStatus: TextView
    private lateinit var tvPeers: TextView
    private lateinit var tvTransfers: TextView
    private lateinit var btnHost: Button
    private lateinit var btnJoin: Button
    private lateinit var btnSend: Button
    private lateinit var btnStop: Button
    private lateinit var foundList: LinearLayout

    private var afterPermissions: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            if (result.values.all { it }) {
                afterPermissions?.invoke()
            } else {
                toast("Permissions refusées : l'application ne peut pas fonctionner sans elles.")
            }
            afterPermissions = null
        }

    private val pickFiles =
        registerForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
            if (uris.isNotEmpty()) sendFiles(uris)
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        connections = Nearby.getConnectionsClient(this)

        tvStatus = findViewById(R.id.tvStatus)
        tvPeers = findViewById(R.id.tvPeers)
        tvTransfers = findViewById(R.id.tvTransfers)
        btnHost = findViewById(R.id.btnHost)
        btnJoin = findViewById(R.id.btnJoin)
        btnSend = findViewById(R.id.btnSend)
        btnStop = findViewById(R.id.btnStop)
        foundList = findViewById(R.id.foundList)

        btnHost.setOnClickListener { ensurePermissions { startHub() } }
        btnJoin.setOnClickListener { ensurePermissions { startSpoke() } }
        btnSend.setOnClickListener { pickFiles.launch(arrayOf("*/*")) }
        btnStop.setOnClickListener { leave(false) }

        updateUi()
    }

    override fun onDestroy() {
        connections.stopAdvertising()
        connections.stopDiscovery()
        connections.stopAllEndpoints()
        super.onDestroy()
    }

    // ------------------------------------------------------------------ Permissions

    private fun requiredPermissions(): Array<String> = when {
        Build.VERSION.SDK_INT >= 33 -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.NEARBY_WIFI_DEVICES
        )
        Build.VERSION.SDK_INT >= 31 -> arrayOf(
            Manifest.permission.BLUETOOTH_SCAN,
            Manifest.permission.BLUETOOTH_ADVERTISE,
            Manifest.permission.BLUETOOTH_CONNECT,
            Manifest.permission.ACCESS_FINE_LOCATION
        )
        Build.VERSION.SDK_INT >= 29 -> arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)
        else -> arrayOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            action()
        } else {
            afterPermissions = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // ------------------------------------------------------------------ Salon (hub / telephones)

    private fun startHub() {
        leave(true)
        role = Role.HUB
        val options = AdvertisingOptions.Builder().setStrategy(strategy).build()
        connections.startAdvertising(myName, serviceId, lifecycleCallback, options)
            .addOnSuccessListener {
                setStatus("Salon ouvert sous le nom « $myName ». Les autres téléphones peuvent le rejoindre.")
            }
            .addOnFailureListener { e ->
                role = Role.NONE
                setStatus("Impossible d'ouvrir le salon : ${e.message}")
                updateUi()
            }
        updateUi()
    }

    private fun startSpoke() {
        leave(true)
        role = Role.SPOKE
        val options = DiscoveryOptions.Builder().setStrategy(strategy).build()
        connections.startDiscovery(serviceId, discoveryCallback, options)
            .addOnSuccessListener { setStatus("Recherche de salons à proximité...") }
            .addOnFailureListener { e ->
                role = Role.NONE
                setStatus("Impossible de chercher des salons : ${e.message}")
                updateUi()
            }
        updateUi()
    }

    private fun leave(silent: Boolean) {
        connections.stopAdvertising()
        connections.stopDiscovery()
        connections.stopAllEndpoints()
        peers.clear()
        pendingNames.clear()
        foundSalons.clear()
        incoming.clear()
        role = Role.NONE
        renderFound()
        updateUi()
        if (!silent) setStatus("Salon quitté.")
    }

    private val discoveryCallback = object : EndpointDiscoveryCallback() {
        override fun onEndpointFound(endpointId: String, info: DiscoveredEndpointInfo) {
            foundSalons[endpointId] = info.endpointName
            renderFound()
        }

        override fun onEndpointLost(endpointId: String) {
            foundSalons.remove(endpointId)
            renderFound()
        }
    }

    private fun renderFound() {
        foundList.removeAllViews()
        for ((endpointId, name) in foundSalons) {
            val b = Button(this)
            b.text = "Rejoindre le salon de « $name »"
            b.setOnClickListener {
                connections.requestConnection(myName, endpointId, lifecycleCallback)
                    .addOnFailureListener { e -> toast("Échec de la demande : ${e.message}") }
            }
            foundList.addView(b)
        }
    }

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {
        override fun onConnectionInitiated(endpointId: String, info: ConnectionInfo) {
            pendingNames[endpointId] = info.endpointName
            AlertDialog.Builder(this@MainActivity)
                .setTitle("Connexion avec ${info.endpointName}")
                .setMessage(
                    "Vérifie que ce code est identique sur les deux téléphones :\n\n" +
                        info.authenticationDigits
                )
                .setCancelable(false)
                .setPositiveButton("Accepter") { _, _ ->
                    connections.acceptConnection(endpointId, payloadCallback)
                }
                .setNegativeButton("Refuser") { _, _ ->
                    connections.rejectConnection(endpointId)
                    pendingNames.remove(endpointId)
                }
                .show()
        }

        override fun onConnectionResult(endpointId: String, result: ConnectionResolution) {
            val name = pendingNames.remove(endpointId) ?: endpointId
            if (result.status.isSuccess) {
                peers[endpointId] = name
                if (role == Role.SPOKE) {
                    connections.stopDiscovery()
                    foundSalons.clear()
                    renderFound()
                    setStatus("Connecté au salon de « $name ».")
                } else {
                    setStatus("« $name » a rejoint le salon (${peers.size} téléphone(s)).")
                }
            } else {
                toast("Connexion impossible avec $name")
            }
            updateUi()
        }

        override fun onDisconnected(endpointId: String) {
            val name = peers.remove(endpointId) ?: endpointId
            toast("$name s'est déconnecté")
            updateUi()
        }
    }

    // ------------------------------------------------------------------ Envoi

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            val i = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (i >= 0 && c.moveToFirst()) return c.getString(i)
        }
        return "fichier_${System.currentTimeMillis()}"
    }

    private fun sendFiles(uris: List<Uri>) {
        if (peers.isEmpty()) {
            toast("Aucun téléphone connecté.")
            return
        }
        for (uri in uris) {
            val name = displayName(uri)
            // Un envoi separe par telephone : tous partent en parallele.
            for ((endpointId, peerName) in peers.entries.toList()) {
                try {
                    val pfd = contentResolver.openFileDescriptor(uri, "r") ?: continue
                    val filePayload = Payload.fromFile(pfd)
                    val header = Payload.fromBytes("${filePayload.id}|$name".toByteArray(Charsets.UTF_8))
                    connections.sendPayload(endpointId, header)
                    connections.sendPayload(endpointId, filePayload)
                    transfers[filePayload.id] = Transfer(true, peerName, name)
                } catch (e: Exception) {
                    toast("Erreur d'envoi de $name : ${e.message}")
                }
            }
        }
        refreshTransfers()
    }

    // ------------------------------------------------------------------ Reception

    private val payloadCallback = object : PayloadCallback() {
        override fun onPayloadReceived(endpointId: String, payload: Payload) {
            when (payload.type) {
                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    val text = String(bytes, Charsets.UTF_8)
                    val sep = text.indexOf('|')
                    val id = if (sep > 0) text.substring(0, sep).toLongOrNull() else null
                    if (id != null) receivedNames[id] = text.substring(sep + 1)
                }
                Payload.Type.FILE -> {
                    incoming[payload.id] = payload
                    transfers[payload.id] =
                        Transfer(false, peers[endpointId] ?: endpointId, "fichier")
                    refreshTransfers()
                }
                else -> {}
            }
        }

        override fun onPayloadTransferUpdate(endpointId: String, update: PayloadTransferUpdate) {
            val t = transfers[update.payloadId]
            when (update.status) {
                PayloadTransferUpdate.Status.IN_PROGRESS -> {
                    if (t != null && update.totalBytes > 0) {
                        t.percent = (update.bytesTransferred * 100 / update.totalBytes).toInt()
                    }
                }
                PayloadTransferUpdate.Status.SUCCESS -> {
                    if (t != null) {
                        t.percent = 100
                        t.state = 1
                    }
                    val payload = incoming.remove(update.payloadId)
                    if (payload != null) {
                        saveReceived(payload, receivedNames[update.payloadId] ?: "recu_${update.payloadId}")
                    }
                }
                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED -> {
                    if (t != null) t.state = 2
                    incoming.remove(update.payloadId)
                }
                else -> {}
            }
            refreshTransfers()
        }
    }

    /** Copie le fichier recu dans Telechargements/SalonShare avec son vrai nom. */
    private fun saveReceived(payload: Payload, name: String) {
        val pfd: ParcelFileDescriptor = payload.asFile()?.asParcelFileDescriptor() ?: return
        thread {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->
                    if (Build.VERSION.SDK_INT >= 29) {
                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, name)
                            put(
                                MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS + "/SalonShare"
                            )
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }
                        val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                            ?: throw IllegalStateException("Impossible de créer le fichier")
                        contentResolver.openOutputStream(uri)!!.use { out -> input.copyTo(out) }
                        val done = ContentValues().apply { put(MediaStore.Downloads.IS_PENDING, 0) }
                        contentResolver.update(uri, done, null, null)
                    } else {
                        @Suppress("DEPRECATION")
                        val dir = File(
                            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
                            "SalonShare"
                        )
                        dir.mkdirs()
                        FileOutputStream(File(dir, name)).use { out -> input.copyTo(out) }
                    }
                }
                runOnUiThread { toast("Reçu : $name (Téléchargements/SalonShare)") }
            } catch (e: Exception) {
                runOnUiThread { toast("Erreur d'enregistrement de $name : ${e.message}") }
            }
        }
    }

    // ------------------------------------------------------------------ Interface

    private fun updateUi() {
        btnHost.isEnabled = role == Role.NONE
        btnJoin.isEnabled = role == Role.NONE
        btnStop.visibility = if (role == Role.NONE) View.GONE else View.VISIBLE
        btnSend.isEnabled = peers.isNotEmpty()
        btnSend.text = if (role == Role.HUB) {
            "Envoyer des fichiers à TOUS les téléphones"
        } else {
            "Envoyer des fichiers au hub"
        }
        tvPeers.text = if (peers.isEmpty()) {
            "Aucun téléphone connecté"
        } else {
            peers.values.joinToString("\n") { "• $it" }
        }
        refreshTransfers()
    }

    private fun refreshTransfers() {
        tvTransfers.text = transfers.entries.reversed().take(30).joinToString("\n") { (id, t) ->
            val name = if (t.outgoing) t.name else (receivedNames[id] ?: t.name)
            val arrow = if (t.outgoing) "↑ $name → ${t.peer}" else "↓ $name ← ${t.peer}"
            val state = when (t.state) {
                1 -> "✔"
                2 -> "✖ échec"
                else -> "${t.percent} %"
            }
            "$arrow  $state"
        }
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
