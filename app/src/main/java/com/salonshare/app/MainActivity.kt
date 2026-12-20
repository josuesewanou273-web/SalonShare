
package com.salonshare.app

import android.Manifest
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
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
import android.widget.CheckBox
import android.widget.ImageView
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
import com.google.zxing.BarcodeFormat
import com.journeyapps.barcodescanner.BarcodeEncoder
import com.journeyapps.barcodescanner.ScanContract
import com.journeyapps.barcodescanner.ScanOptions
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import kotlin.concurrent.thread

class MainActivity : AppCompatActivity() {

    private enum class Role { NONE, HUB, SPOKE }

    private class Transfer(
        val outgoing: Boolean,
        val peer: String,
        var name: String
    ) {
        var percent = 0
        var state = 0
        var bytesTransferred = 0L
        var totalBytes = 0L
        var startedAt = System.currentTimeMillis()
        var speed = 0L
    }

    private data class ExplorerItem(
        val name: String,
        val uri: Uri? = null,
        val appPackage: String? = null,
        val description: String = "",
        val kind: String = "file"
    )

    private val serviceId = "com.salonshare.app.salon"
    private val strategy = Strategy.P2P_STAR
    private val myName = "${Build.MODEL} #${(10..99).random()}"

    private var salonToken: String? = null
    private var qrTargetToken: String? = null

    private lateinit var connections: ConnectionsClient
    private var role = Role.NONE

    private val peers = LinkedHashMap<String, String>()
    private val pendingNames = HashMap<String, String>()
    private val foundSalons = LinkedHashMap<String, String>()
    private val transfers = LinkedHashMap<Long, Transfer>()
    private val incoming = HashMap<Long, Payload>()
    private val receivedNames = HashMap<Long, String>()

    private lateinit var tvStatus: TextView
    private lateinit var tvPeers: TextView
    private lateinit var tvTransfers: TextView
    private lateinit var btnHost: Button
    private lateinit var btnJoin: Button
    private lateinit var btnScan: Button
    private lateinit var btnSend: Button
    private lateinit var btnStop: Button
    private lateinit var foundList: LinearLayout

    // EXPLORATEUR
    private lateinit var explorerList: LinearLayout
    private lateinit var tvExplorerCount: TextView
    private lateinit var tvExplorerEmpty: TextView
    private lateinit var tvSelectedCount: TextView
    private lateinit var btnSendSelected: Button

    private val selectedItems = LinkedHashMap<String, Uri>()
    private val desiredApps = mutableSetOf<String>()
    private val pendingApps = mutableSetOf<String>()

    private var currentExplorerItems = listOf<ExplorerItem>()
    private val explorerCache =
    mutableMapOf<String, List<ExplorerItem>>()
    private var explorerLoadId = 0
    private var explorerRenderId = 0
private var lastExplorerCategory = "images"

private fun saveExplorerCategory(category: String) {
    lastExplorerCategory = category
    getSharedPreferences("salonshare_settings", MODE_PRIVATE)
        .edit()
        .putString("last_explorer_category", category)
        .apply()
}

private fun restoreExplorerCategory() {
    val category = getSharedPreferences(
        "salonshare_settings",
        MODE_PRIVATE
    ).getString("last_explorer_category", "images") ?: "images"

    when (category) {
        "apps" -> loadInstalledApps()
        "images", "videos", "audio", "all" -> loadMediaCategory(category)
        else -> loadMediaCategory("images")
    }
}
    private var selectAllCheckBox: CheckBox? = null
    private var updatingSelectAll = false

    private var afterPermissions: (() -> Unit)? = null

    private val permissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestMultiplePermissions()
        ) { result ->
            if (result.values.all { it }) {
                afterPermissions?.invoke()
            } else {
                toast("Permission refusée. Autorise l'accès demandé pour continuer.")
            }
            afterPermissions = null
        }

    private val qrScanner =
        registerForActivityResult(ScanContract()) { result ->
            val contents = result.contents

            if (contents == null) {
                toast("Scan annulé.")
                return@registerForActivityResult
            }

            if (!contents.startsWith("SALONSHARE:")) {
                toast("Ce QR code n'est pas un code SalonShare.")
                return@registerForActivityResult
            }

            val token = contents.removePrefix("SALONSHARE:").trim()

            if (token.length != 8) {
                toast("QR code invalide.")
                return@registerForActivityResult
            }

            ensurePermissions { startSpoke(token) }
        }

    private val pickFiles =
        registerForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            if (uris.isNotEmpty()) sendFiles(uris)
        }

    private val pickExplorerDocuments =
        registerForActivityResult(
            ActivityResultContracts.OpenMultipleDocuments()
        ) { uris ->
            if (uris.isNotEmpty()) {
                currentExplorerItems = uris.map {
                    ExplorerItem(
                        name = displayName(it),
                        uri = it,
                        description = "Document",
                        kind = "document"
                    )
                }
                renderExplorer()
            }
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
        btnScan = findViewById(R.id.btnScan)
        btnSend = findViewById(R.id.btnSend)
        btnStop = findViewById(R.id.btnStop)
        foundList = findViewById(R.id.foundList)

        explorerList = findViewById(R.id.explorerList)
        tvExplorerCount = findViewById(R.id.tvExplorerCount)
        tvExplorerEmpty = findViewById(R.id.tvExplorerEmpty)
        tvSelectedCount = findViewById(R.id.tvSelectedCount)
        btnSendSelected = findViewById(R.id.btnSendSelected)

        btnHost.setOnClickListener {
            ensurePermissions { startHub() }
        }

        btnJoin.setOnClickListener {
            ensurePermissions { startSpoke() }
        }

        btnScan.setOnClickListener {
            ensureCameraPermission {
                val options = ScanOptions().apply {
                    setDesiredBarcodeFormats(ScanOptions.QR_CODE)
                    setPrompt("Scanne le QR code du salon")
                    setBeepEnabled(false)
                    setOrientationLocked(false)
                }
                qrScanner.launch(options)
            }
        }

        btnSend.setOnClickListener {
            pickFiles.launch(arrayOf("*/*"))
        }

        btnStop.setOnClickListener {
            leave(false)
        }

        findViewById<Button>(R.id.btnCategoryImages).setOnClickListener {
            loadMediaCategory("images")
        }

        findViewById<Button>(R.id.btnCategoryVideos).setOnClickListener {
            loadMediaCategory("videos")
        }

        findViewById<Button>(R.id.btnCategoryAudio).setOnClickListener {
            loadMediaCategory("audio")
        }

        findViewById<Button>(R.id.btnCategoryDocuments).setOnClickListener {
            pickExplorerDocuments.launch(
                arrayOf(
                    "application/pdf",
                    "application/msword",
                    "application/vnd.openxmlformats-officedocument.wordprocessingml.document",
                    "application/vnd.ms-excel",
                    "application/vnd.openxmlformats-officedocument.spreadsheetml.sheet",
                    "text/plain",
                    "application/*"
                )
            )
        }

        findViewById<Button>(R.id.btnCategoryApps).setOnClickListener {
            loadInstalledApps()
        }

        findViewById<Button>(R.id.btnCategoryAll).setOnClickListener {
            loadAllMedia()
        }

        btnSendSelected.setOnClickListener {
            if (selectedItems.isEmpty()) {
                toast("Sélectionne d'abord des fichiers.")
            } else if (peers.isEmpty()) {
                toast("Connecte d'abord un téléphone.")
            } else {
                sendFiles(selectedItems.values.toList())
            }
        }

        updateSelectionCount()
updateUi()

restoreExplorerCategory()
    }

    override fun onDestroy() {
        connections.stopAdvertising()
        connections.stopDiscovery()
        connections.stopAllEndpoints()
        super.onDestroy()
    }

    // PERMISSIONS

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

        Build.VERSION.SDK_INT >= 29 ->
            arrayOf(Manifest.permission.ACCESS_FINE_LOCATION)

        else -> arrayOf(
            Manifest.permission.ACCESS_COARSE_LOCATION,
            Manifest.permission.WRITE_EXTERNAL_STORAGE
        )
    }

    private fun ensurePermissions(action: () -> Unit) {
        val missing = requiredPermissions().filter {
            ContextCompat.checkSelfPermission(
                this, it
            ) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            action()
        } else {
            afterPermissions = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private fun ensureCameraPermission(action: () -> Unit) {
        if (
            ContextCompat.checkSelfPermission(
                this,
                Manifest.permission.CAMERA
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            action()
        } else {
            afterPermissions = action
            permissionLauncher.launch(arrayOf(Manifest.permission.CAMERA))
        }
    }

    private fun ensureMediaPermission(category: String, action: () -> Unit) {
        val permissions = when {
            Build.VERSION.SDK_INT >= 33 -> when (category) {
                "images" -> arrayOf(Manifest.permission.READ_MEDIA_IMAGES)
                "videos" -> arrayOf(Manifest.permission.READ_MEDIA_VIDEO)
                "audio" -> arrayOf(Manifest.permission.READ_MEDIA_AUDIO)
                else -> arrayOf(
                    Manifest.permission.READ_MEDIA_IMAGES,
                    Manifest.permission.READ_MEDIA_VIDEO,
                    Manifest.permission.READ_MEDIA_AUDIO
                )
            }

            else -> arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

        val missing = permissions.filter {
            ContextCompat.checkSelfPermission(
                this, it
            ) != PackageManager.PERMISSION_GRANTED
        }

        if (missing.isEmpty()) {
            action()
        } else {
            afterPermissions = action
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    // EXPLORATEUR

    private fun loadMediaCategory(category: String) {
        ensureMediaPermission(category) {
            loadExplorerInBackground(category)
        }
    }

    private fun loadAllMedia() {
        ensureMediaPermission("all") {
            loadExplorerInBackground("all")
        }
    }

   private fun loadExplorerInBackground(category: String) {
    saveExplorerCategory(category)

    // Afficher immédiatement les fichiers déjà chargés
    val cachedItems = explorerCache[category]

    if (cachedItems != null) {
        explorerLoadId++
        currentExplorerItems = cachedItems
        renderExplorer()
        return
    }

    explorerLoadId++
    val requestId = explorerLoadId

    tvExplorerCount.text = "Chargement des fichiers..."
    tvExplorerEmpty.visibility = View.GONE
    explorerList.removeAllViews()

    thread {
        val items = queryMedia(category)

        runOnUiThread {
            if (requestId != explorerLoadId || isFinishing || isDestroyed) {
                return@runOnUiThread
            }

            explorerCache[category] = items
            currentExplorerItems = items
            renderExplorer()
        }
    }
}

    private fun queryMedia(category: String): List<ExplorerItem> {
        val items = mutableListOf<ExplorerItem>()

        try {
            if (category == "images" || category == "all") {
                queryCollection(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    items,
                    "image"
                )
            }

            if (category == "videos" || category == "all") {
                queryCollection(
                    MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                    items,
                    "video"
                )
            }

            if (category == "audio" || category == "all") {
                queryCollection(
                    MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                    items,
                    "audio"
                )
            }
        } catch (e: Exception) {
            runOnUiThread {
                toast("Erreur de lecture : ${e.message}")
            }
        }

        return items.distinctBy { it.uri.toString() }
    }

   
private fun queryCollection(
    collection: Uri,
    result: MutableList<ExplorerItem>,
    kind: String
) {
    val projection = arrayOf(
        MediaStore.MediaColumns._ID,
        MediaStore.MediaColumns.DISPLAY_NAME
    )

    contentResolver.query(
        collection,
        projection,
        null,
        null,
        "${MediaStore.MediaColumns.DATE_ADDED} DESC"
    )?.use { cursor ->

        val idIndex = cursor.getColumnIndex(MediaStore.MediaColumns._ID)
        val nameIndex =
            cursor.getColumnIndex(MediaStore.MediaColumns.DISPLAY_NAME)

        if (idIndex < 0) return

        while (cursor.moveToNext()) {
            val id = cursor.getLong(idIndex)

            val name = if (nameIndex >= 0) {
                cursor.getString(nameIndex) ?: "Fichier"
            } else {
                "Fichier"
            }

            val uri = Uri.withAppendedPath(collection, id.toString())

            val description = when (kind) {
                "image" -> "Photo"
                "video" -> "Vidéo"
                "audio" -> "Fichier audio"
                else -> "Fichier"
            }

            result.add(
                ExplorerItem(
                    name = name,
                    uri = uri,
                    description = description,
                    kind = kind
                )
            )
        }
    }
}

   private fun loadInstalledApps() {
    saveExplorerCategory("apps")

    val cachedItems = explorerCache["apps"]

    if (cachedItems != null) {
        explorerLoadId++
        currentExplorerItems = cachedItems
        renderExplorer()
        return
    }

    explorerLoadId++
    val requestId = explorerLoadId

    tvExplorerCount.text = "Chargement des applications..."
    tvExplorerEmpty.visibility = View.GONE
    explorerList.removeAllViews()

    thread {
        val items = mutableListOf<ExplorerItem>()

        try {
            @Suppress("DEPRECATION")
            val apps = packageManager.getInstalledApplications(
                PackageManager.GET_META_DATA
            )

            for (app in apps) {
                val launchIntent =
                    packageManager.getLaunchIntentForPackage(app.packageName)

                if (launchIntent != null && app.packageName != packageName) {
                    items.add(
                        ExplorerItem(
                            name = packageManager.getApplicationLabel(app).toString(),
                            appPackage = app.packageName,
                            description = "Application Android",
                            kind = "app"
                        )
                    )
                }
            }
        } catch (e: Exception) {
            runOnUiThread {
                toast("Impossible de lire les applications.")
            }
        }

        runOnUiThread {
            if (requestId != explorerLoadId || isFinishing || isDestroyed) {
                return@runOnUiThread
            }

            val sortedItems = items.sortedBy { it.name.lowercase() }
            explorerCache["apps"] = sortedItems
            currentExplorerItems = sortedItems
            renderExplorer()
        }
    }
}

    private fun renderExplorer() {
    explorerRenderId++
    val renderId = explorerRenderId
    val items = currentExplorerItems

    explorerList.removeAllViews()

    tvExplorerCount.text =
        "${items.size} élément(s) affiché(s)"

    tvExplorerEmpty.visibility =
        if (items.isEmpty()) View.VISIBLE else View.GONE

    val selectAll = CheckBox(this).apply {
        text = "Tout sélectionner"
        textSize = 15f
        setPadding(12, 12, 12, 12)
    }

    selectAllCheckBox = selectAll
    explorerList.addView(selectAll)

    selectAll.setOnCheckedChangeListener { button, checked ->
        if (button.isPressed && !updatingSelectAll) {
            items.forEach { item ->
                setExplorerItemSelected(item, checked)
            }
            updateSelectionCount()
            renderExplorer()
        }
    }

    fun renderBatch(start: Int) {
        if (renderId != explorerRenderId ||
            isFinishing || isDestroyed
        ) {
            return
        }

        val end = minOf(start + 25, items.size)

        for (index in start until end) {
            val item = items[index]

            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(10, 8, 10, 8)
            }

            val previewSize =
                (58 * resources.displayMetrics.density).toInt()

            val preview = ImageView(this).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                layoutParams = LinearLayout.LayoutParams(
                    previewSize,
                    previewSize
                )
                setBackgroundColor(0xFFEAEAEA.toInt())
            }

            showExplorerPreview(item, preview)

            val checkBox = CheckBox(this).apply {
                text = item.name
                textSize = 14f
                isChecked = isExplorerItemSelected(item)
            }

            val details = TextView(this).apply {
                text = item.description.ifBlank {
                    "Fichier disponible"
                }
                textSize = 12f
                setPadding(8, 2, 0, 0)
            }

            val textContainer = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                addView(checkBox)
                addView(details)
            }

            row.addView(preview)

            row.addView(
                textContainer,
                LinearLayout.LayoutParams(
                    0,
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    1f
                )
            )

            checkBox.setOnCheckedChangeListener { _, checked ->
                setExplorerItemSelected(item, checked, checkBox)
            }

            explorerList.addView(row)

            val divider = View(this).apply {
                setBackgroundColor(0xFFE0E0E0.toInt())
            }

            explorerList.addView(
                divider,
                LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    1
                )
            )
        }

        if (end < items.size) {
            explorerList.postDelayed({
                renderBatch(end)
            }, 16)
        } else {
            updateSelectionCount()
        }
    }

    if (items.isEmpty()) {
        updateSelectionCount()
    } else {
        renderBatch(0)
    }
}

    private fun isExplorerItemSelected(item: ExplorerItem): Boolean {
        if (item.appPackage != null) {
            return selectedItems.containsKey("app:${item.appPackage}") ||
                desiredApps.contains(item.appPackage)
        }

        return item.uri?.let {
            selectedItems.containsKey(it.toString())
        } == true
    }

    private fun setExplorerItemSelected(
        item: ExplorerItem,
        checked: Boolean,
        checkBox: CheckBox? = null
    ) {
        if (item.appPackage != null) {
            val appPackage = item.appPackage
            val key = "app:$appPackage"

            if (!checked) {
                desiredApps.remove(appPackage)
                selectedItems.remove(key)
                pendingApps.remove(appPackage)
                updateSelectionCount()
                return
            }

            desiredApps.add(appPackage)

            if (selectedItems.containsKey(key) ||
                pendingApps.contains(appPackage)
            ) {
                updateSelectionCount()
                return
            }

            pendingApps.add(appPackage)
            checkBox?.isEnabled = false
            checkBox?.text = "${item.name} (préparation...)"

            thread {
                val apkUri = createApplicationApk(appPackage)

                runOnUiThread {
                    pendingApps.remove(appPackage)

                    if (apkUri != null && desiredApps.contains(appPackage)) {
                        selectedItems[key] = apkUri
                    }

                    checkBox?.isEnabled = true
                    checkBox?.text = item.name

                    if (apkUri == null && desiredApps.contains(appPackage)) {
                        desiredApps.remove(appPackage)
                        checkBox?.isChecked = false
                        toast("Impossible de préparer ${item.name}.")
                    } else {
                        checkBox?.isChecked =
                            desiredApps.contains(appPackage)
                    }

                    updateSelectionCount()
                }
            }

            return
        }

        val uri = item.uri ?: return

        if (checked) {
            selectedItems[uri.toString()] = uri
        } else {
            selectedItems.remove(uri.toString())
        }

        updateSelectionCount()
    }

    private fun showExplorerPreview(
        item: ExplorerItem,
        image: ImageView
    ) {
        try {
            when (item.kind) {
                "app" -> {
                    val appPackage = item.appPackage
                    if (appPackage != null) {
                        image.setImageDrawable(
                            packageManager.getApplicationIcon(appPackage)
                        )
                        image.scaleType = ImageView.ScaleType.FIT_CENTER
                    }
                }

                "image", "video" -> {
                    val uri = item.uri ?: return

                    thread {
                        try {
                            val bitmap = if (Build.VERSION.SDK_INT >= 29) {
                                contentResolver.loadThumbnail(
                                    uri,
                                    android.util.Size(160, 160),
                                    null
                                )
                            } else {
                                val id = uri.lastPathSegment?.toLongOrNull()
                                if (id == null) {
                                    null
                                } else if (item.kind == "image") {
                                    @Suppress("DEPRECATION")
                                    MediaStore.Images.Thumbnails.getThumbnail(
                                        contentResolver,
                                        id,
                                        MediaStore.Images.Thumbnails.MINI_KIND,
                                        null
                                    )
                                } else {
                                    @Suppress("DEPRECATION")
                                    MediaStore.Video.Thumbnails.getThumbnail(
                                        contentResolver,
                                        id,
                                        MediaStore.Video.Thumbnails.MINI_KIND,
                                        null
                                    )
                                }
                            }

                            runOnUiThread {
                                if (bitmap != null && !isFinishing && !isDestroyed) {
                                    image.setImageBitmap(bitmap)
                                } else {
                                    image.setImageResource(
                                        if (item.kind == "video") {
                                            android.R.drawable.ic_media_play
                                        } else {
                                            android.R.drawable.ic_menu_gallery
                                        }
                                    )
                                }
                            }
                        } catch (_: Exception) {
                            runOnUiThread {
                                image.setImageResource(
                                    if (item.kind == "video") {
                                        android.R.drawable.ic_media_play
                                    } else {
                                        android.R.drawable.ic_menu_gallery
                                    }
                                )
                            }
                        }
                    }
                }

                "audio" -> {
                    image.setImageResource(android.R.drawable.ic_media_play)
                    image.scaleType = ImageView.ScaleType.FIT_CENTER
                }

                else -> {
                    val lowerName = item.name.lowercase()

                    val icon = when {
                        lowerName.endsWith(".pdf") ->
                            android.R.drawable.ic_menu_view

                        lowerName.endsWith(".doc") ||
                        lowerName.endsWith(".docx") ->
                            android.R.drawable.ic_menu_edit

                        lowerName.endsWith(".xls") ||
                        lowerName.endsWith(".xlsx") ->
                            android.R.drawable.ic_menu_sort_by_size

                        lowerName.endsWith(".ppt") ||
                        lowerName.endsWith(".pptx") ->
                            android.R.drawable.ic_menu_slideshow

                        lowerName.endsWith(".txt") ->
                            android.R.drawable.ic_menu_info_details

                        else -> android.R.drawable.ic_menu_save
                    }

                    image.setImageResource(icon)
                    image.scaleType = ImageView.ScaleType.FIT_CENTER
                }
            }
        } catch (_: Exception) {
            image.setImageResource(android.R.drawable.ic_menu_help)
        }
    }

    private fun updateSelectionCount() {
        tvSelectedCount.text =
            "${selectedItems.size} fichier(s) sélectionné(s)"

        btnSendSelected.isEnabled =
            selectedItems.isNotEmpty() && peers.isNotEmpty()

        val allSelected = currentExplorerItems.isNotEmpty() &&
            currentExplorerItems.all { isExplorerItemSelected(it) }

        selectAllCheckBox?.let {
            updatingSelectAll = true
            it.isChecked = allSelected
            updatingSelectAll = false
        }
    }

    private fun createApplicationApk(packageName: String?): Uri? {
        if (packageName == null || Build.VERSION.SDK_INT < 29) {
            return null
        }

        return try {
            val appInfo = packageManager.getApplicationInfo(packageName, 0)
            val source = File(appInfo.sourceDir)

            val label = packageManager.getApplicationLabel(appInfo)
                .toString()
                .replace(Regex("[^a-zA-Z0-9._-]"), "_")

            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, "$label.apk")
                put(
                    MediaStore.Downloads.MIME_TYPE,
                    "application/vnd.android.package-archive"
                )
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/SalonShare"
                )
                put(MediaStore.Downloads.IS_PENDING, 1)
            }

            val uri = contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                values
            ) ?: return null

            contentResolver.openOutputStream(uri)?.use { output ->
                source.inputStream().use { input ->
                    input.copyTo(output)
                }
            } ?: return null

            val done = ContentValues().apply {
                put(MediaStore.Downloads.IS_PENDING, 0)
            }

            contentResolver.update(uri, done, null, null)
            uri
        } catch (_: Exception) {
            null
        }
    }

    // CREATION ET RECHERCHE DES SALONS

    private fun startHub() {
        leave(true)

        role = Role.HUB
        val token = UUID.randomUUID().toString().replace("-", "").take(8)
        salonToken = token

        val advertisedName = "${myName.take(18)}|$token"
        val options = AdvertisingOptions.Builder()
            .setStrategy(strategy)
            .build()

        connections.startAdvertising(
            advertisedName,
            serviceId,
            lifecycleCallback,
            options
        ).addOnSuccessListener {
            setStatus("Salon ouvert. Partage ton QR code.")
            showQrCode(token)
        }.addOnFailureListener { e ->
            role = Role.NONE
            salonToken = null
            setStatus("Impossible d'ouvrir le salon : ${e.message}")
            updateUi()
        }

        updateUi()
    }

    private fun startSpoke(qrToken: String? = null) {
        leave(true)

        role = Role.SPOKE
        qrTargetToken = qrToken

        val options = DiscoveryOptions.Builder()
            .setStrategy(strategy)
            .build()

        connections.startDiscovery(
            serviceId,
            discoveryCallback,
            options
        ).addOnSuccessListener {
            if (qrToken == null) {
                setStatus("Recherche de salons à proximité...")
            } else {
                setStatus("Recherche du salon correspondant au QR code...")
            }
        }.addOnFailureListener { e ->
            role = Role.NONE
            qrTargetToken = null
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

        salonToken = null
        qrTargetToken = null
        role = Role.NONE

        renderFound()
        updateUi()

        if (!silent) setStatus("Salon quitté.")
    }

    // QR CODE

    private fun showQrCode(token: String) {
        try {
            val bitmap: Bitmap = BarcodeEncoder().encodeBitmap(
                "SALONSHARE:$token",
                BarcodeFormat.QR_CODE,
                700,
                700
            )

            val padding =
                (20 * resources.displayMetrics.density).toInt()

            val container = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(padding, padding, padding, padding)
                gravity = android.view.Gravity.CENTER
            }

            val description = TextView(this).apply {
                text = "Scanne ce QR code avec un autre téléphone pour rejoindre ton salon."
                textSize = 15f
                gravity = android.view.Gravity.CENTER
            }

            val image = ImageView(this).apply {
                setImageBitmap(bitmap)
                adjustViewBounds = true
                val size =
                    (240 * resources.displayMetrics.density).toInt()
                layoutParams = LinearLayout.LayoutParams(size, size)
                setPadding(0, padding, 0, padding)
            }

            val codeTitle = TextView(this).apply {
                text = "CODE DU SALON"
                textSize = 12f
                gravity = android.view.Gravity.CENTER
            }

            val code = TextView(this).apply {
                text = token
                textSize = 25f
                typeface = android.graphics.Typeface.DEFAULT_BOLD
                gravity = android.view.Gravity.CENTER
                setPadding(0, 8, 0, 8)
            }

            val hostName = TextView(this).apply {
                text = "Salon créé par $myName"
                textSize = 13f
                gravity = android.view.Gravity.CENTER
            }

            container.addView(description)
            container.addView(image)
            container.addView(codeTitle)
            container.addView(code)
            container.addView(hostName)

            AlertDialog.Builder(this)
                .setTitle("SalonShare")
                .setView(container)
                .setPositiveButton("Terminé", null)
                .setNeutralButton("Partager le code") { _, _ ->
                    val intent = Intent(Intent.ACTION_SEND).apply {
                        type = "text/plain"
                        putExtra(
                            Intent.EXTRA_TEXT,
                            "Rejoins mon salon SalonShare avec ce code : $token"
                        )
                    }

                    startActivity(
                        Intent.createChooser(intent, "Partager le code du salon")
                    )
                }
                .setNegativeButton("Fermer le salon") { _, _ ->
                    leave(false)
                }
                .show()

        } catch (e: Exception) {
            toast("Impossible de créer le QR code : ${e.message}")
        }
    }

    // DECOUVERTE

    private val discoveryCallback = object : EndpointDiscoveryCallback() {

        override fun onEndpointFound(
            endpointId: String,
            info: DiscoveredEndpointInfo
        ) {
            val target = qrTargetToken

            if (target != null) {
                val foundToken = info.endpointName.substringAfterLast("|")

                if (foundToken == target) {
                    qrTargetToken = null
                    connections.stopDiscovery()

                    setStatus("Salon trouvé. Connexion en cours...")

                    connections.requestConnection(
                        myName,
                        endpointId,
                        lifecycleCallback
                    ).addOnFailureListener { e ->
                        toast("Échec de la connexion : ${e.message}")
                    }
                }

                return
            }

            foundSalons[endpointId] =
                info.endpointName.substringBefore("|")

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
            val button = Button(this)
            button.text = "Rejoindre le salon de « $name »"

            button.setOnClickListener {
                connections.requestConnection(
                    myName,
                    endpointId,
                    lifecycleCallback
                ).addOnFailureListener { e ->
                    toast("Échec de la demande : ${e.message}")
                }
            }

            foundList.addView(button)
        }
    }

    // CONNEXIONS

    private val lifecycleCallback = object : ConnectionLifecycleCallback() {

        override fun onConnectionInitiated(
            endpointId: String,
            info: ConnectionInfo
        ) {
            val name = info.endpointName.substringBefore("|")
            pendingNames[endpointId] = name

            AlertDialog.Builder(this@MainActivity)
                .setTitle("Connexion avec $name")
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

        override fun onConnectionResult(
            endpointId: String,
            result: ConnectionResolution
        ) {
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

    // OUTILS DE FORMATAGE

    private fun formatBytes(bytes: Long): String {
        if (bytes < 1024) return "$bytes o"

        val kb = bytes / 1024.0
        if (kb < 1024) return String.format("%.1f Ko", kb)

        val mb = kb / 1024.0
        if (mb < 1024) return String.format("%.1f Mo", mb)

        val gb = mb / 1024.0
        return String.format("%.2f Go", gb)
    }

    private fun formatSpeed(bytesPerSecond: Long): String {
        return "${formatBytes(bytesPerSecond)}/s"
    }

    // ENVOI DES FICHIERS

    private fun displayName(uri: Uri): String {
        contentResolver.query(uri, null, null, null, null)?.use { cursor ->
            val index = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)

            if (index >= 0 && cursor.moveToFirst()) {
                return cursor.getString(index)
            }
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

            for ((endpointId, peerName) in peers.entries.toList()) {
                try {
                    val pfd = contentResolver.openFileDescriptor(uri, "r")
                        ?: continue

                    val filePayload = Payload.fromFile(pfd)

                    val transfer = Transfer(true, peerName, name)
                    transfers[filePayload.id] = transfer

                    val header = Payload.fromBytes(
                        "${filePayload.id}|$name".toByteArray(Charsets.UTF_8)
                    )

                    connections.sendPayload(endpointId, header)
                    connections.sendPayload(endpointId, filePayload)

                } catch (e: Exception) {
                    toast("Erreur d'envoi de $name : ${e.message}")
                }
            }
        }

        refreshTransfers()
    }

    // RECEPTION DES FICHIERS

    private val payloadCallback = object : PayloadCallback() {

        override fun onPayloadReceived(
            endpointId: String,
            payload: Payload
        ) {
            when (payload.type) {

                Payload.Type.BYTES -> {
                    val bytes = payload.asBytes() ?: return
                    val text = String(bytes, Charsets.UTF_8)
                    val separator = text.indexOf('|')

                    val id = if (separator > 0) {
                        text.substring(0, separator).toLongOrNull()
                    } else {
                        null
                    }

                    if (id != null) {
                        val name = text.substring(separator + 1)
                        receivedNames[id] = name
                        transfers[id]?.name = name
                    }
                }

                Payload.Type.FILE -> {
                    incoming[payload.id] = payload

                    transfers[payload.id] = Transfer(
                        false,
                        peers[endpointId] ?: endpointId,
                        receivedNames[payload.id] ?: "fichier"
                    )

                    refreshTransfers()
                }

                else -> {}
            }
        }

        override fun onPayloadTransferUpdate(
            endpointId: String,
            update: PayloadTransferUpdate
        ) {
            val transfer = transfers[update.payloadId]

            when (update.status) {

                PayloadTransferUpdate.Status.IN_PROGRESS -> {
                    if (transfer != null) {
                        transfer.bytesTransferred = update.bytesTransferred
                        transfer.totalBytes = update.totalBytes

                        if (update.totalBytes > 0) {
                            transfer.percent =
                                (update.bytesTransferred * 100 / update.totalBytes)
                                    .toInt()
                                    .coerceIn(0, 100)
                        }

                        val elapsed =
                            (System.currentTimeMillis() - transfer.startedAt)
                                .coerceAtLeast(1)

                        transfer.speed =
                            update.bytesTransferred * 1000 / elapsed
                    }
                }

                PayloadTransferUpdate.Status.SUCCESS -> {
                    if (transfer != null) {
                        transfer.percent = 100
                        transfer.state = 1
                        transfer.bytesTransferred = update.totalBytes
                        transfer.totalBytes = update.totalBytes
                    }

                    val payload = incoming.remove(update.payloadId)

                    if (payload != null) {
                        saveReceived(
                            payload,
                            receivedNames[update.payloadId]
                                ?: "recu_${update.payloadId}"
                        )
                    }
                }

                PayloadTransferUpdate.Status.FAILURE,
                PayloadTransferUpdate.Status.CANCELED -> {
                    if (transfer != null) transfer.state = 2
                    incoming.remove(update.payloadId)
                }

                else -> {}
            }

            refreshTransfers()
        }
    }

    private fun saveReceived(payload: Payload, name: String) {
        val pfd: ParcelFileDescriptor =
            payload.asFile()?.asParcelFileDescriptor() ?: return

        thread {
            try {
                ParcelFileDescriptor.AutoCloseInputStream(pfd).use { input ->

                    if (Build.VERSION.SDK_INT >= 29) {
                        val safeName = name.replace(
                            Regex("[\\\\/:*?\"<>|]"),
                            "_"
                        )

                        val values = ContentValues().apply {
                            put(MediaStore.Downloads.DISPLAY_NAME, safeName)
                            put(
                                MediaStore.Downloads.RELATIVE_PATH,
                                Environment.DIRECTORY_DOWNLOADS + "/SalonShare"
                            )
                            put(MediaStore.Downloads.IS_PENDING, 1)
                        }

                        val uri = contentResolver.insert(
                            MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                            values
                        ) ?: throw IllegalStateException(
                            "Impossible de créer le fichier"
                        )

                        contentResolver.openOutputStream(uri)!!.use { output ->
                            input.copyTo(output)
                        }

                        val done = ContentValues().apply {
                            put(MediaStore.Downloads.IS_PENDING, 0)
                        }

                        contentResolver.update(uri, done, null, null)

                    } else {
                        @Suppress("DEPRECATION")
                        val directory = File(
                            Environment.getExternalStoragePublicDirectory(
                                Environment.DIRECTORY_DOWNLOADS
                            ),
                            "SalonShare"
                        )

                        directory.mkdirs()

                        val safeName = name.replace(
                            Regex("[\\\\/:*?\"<>|]"),
                            "_"
                        )

                        FileOutputStream(File(directory, safeName)).use { output ->
                            input.copyTo(output)
                        }
                    }
                }

                runOnUiThread {
                    toast("Reçu : $name (Téléchargements/SalonShare)")
                }

            } catch (e: Exception) {
                runOnUiThread {
                    toast("Erreur d'enregistrement : ${e.message}")
                }
            }
        }
    }

    // INTERFACE

    private fun updateUi() {
        btnHost.isEnabled = role == Role.NONE
        btnJoin.isEnabled = role == Role.NONE
        btnScan.isEnabled = role == Role.NONE

        btnStop.visibility =
            if (role == Role.NONE) View.GONE else View.VISIBLE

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

        updateSelectionCount()
        refreshTransfers()
    }

    private fun refreshTransfers() {
        tvTransfers.text = if (transfers.isEmpty()) {
            "Aucun transfert pour le moment."
        } else {
            transfers.entries
                .toList()
                .asReversed()
                .take(30)
                .joinToString("\n\n") { (id, transfer) ->

                    val name = if (transfer.outgoing) {
                        transfer.name
                    } else {
                        receivedNames[id] ?: transfer.name
                    }

                    val direction = if (transfer.outgoing) {
                        "↑ ENVOI"
                    } else {
                        "↓ RÉCEPTION"
                    }

                    val status = when (transfer.state) {
                        1 -> "✓ TRANSFERT TERMINÉ"
                        2 -> "✕ ÉCHEC DU TRANSFERT"
                        else -> "● TRANSFERT EN COURS"
                    }

                    val progress = if (transfer.state == 1) {
                        "100 %"
                    } else {
                        "${transfer.percent} %"
                    }

                    val barLength = 15
                    val filled = (transfer.percent * barLength / 100)
                        .coerceIn(0, barLength)

                    val progressBar =
                        "▰".repeat(filled) + "▱".repeat(barLength - filled)

                    val size = if (transfer.totalBytes > 0) {
                        "${formatBytes(transfer.bytesTransferred)} / " +
                            formatBytes(transfer.totalBytes)
                    } else {
                        formatBytes(transfer.bytesTransferred)
                    }

                    val speed = if (transfer.state == 0) {
                        formatSpeed(transfer.speed)
                    } else {
                        ""
                    }

                    "$direction : $name\n" +
                        "Appareil : ${transfer.peer}\n" +
                        "$progressBar  $progress\n" +
                        "Taille : $size\n" +
                        if (transfer.state == 0) {
                            "Vitesse : $speed\n$status"
                        } else {
                            status
                        }
                }
        }
    }

    private fun setStatus(text: String) {
        tvStatus.text = text
    }

    private fun toast(text: String) {
        Toast.makeText(this, text, Toast.LENGTH_LONG).show()
    }
}
