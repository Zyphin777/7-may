package com.example.offlineroutingapp

import android.Manifest
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.graphics.*
import android.location.Location
import android.net.wifi.p2p.WifiP2pManager
import android.os.Bundle
import android.os.IBinder
import android.os.Looper
import android.util.Log
import android.view.View
import android.widget.*
import androidx.appcompat.app.AppCompatActivity
import androidx.core.app.ActivityCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.example.offlineroutingapp.data.AppDatabase
import com.example.offlineroutingapp.data.entities.ChatEntity
import com.example.offlineroutingapp.discovery.NearbyDiscoveryManager
import com.example.offlineroutingapp.location.LocationStore
import com.example.offlineroutingapp.location.NearbyUser
import com.example.offlineroutingapp.nearby.NearbyConnectionsService
import com.google.android.gms.location.*
import com.google.android.material.button.MaterialButton
import kotlinx.coroutines.launch
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.TileSourceFactory
import org.osmdroid.util.GeoPoint
import org.osmdroid.views.MapView
import org.osmdroid.views.overlay.Marker
import java.io.File

class NearbyMapActivity : AppCompatActivity() {

    // ── Map ───────────────────────────────────────────────────────────────────
    private lateinit var mapView: MapView
    private val peerMarkers = mutableMapOf<String, Marker>()
    private var myMarker: Marker? = null

    // ── Location ──────────────────────────────────────────────────────────────
    private lateinit var fusedClient: FusedLocationProviderClient
    private var myLocation: Location? = null
    private var myNodeId: String? = null
    private var myDisplayName: String? = null

    private val locationRequest = LocationRequest.Builder(
        Priority.PRIORITY_HIGH_ACCURACY, 8_000L
    ).setMinUpdateIntervalMillis(5_000L).build()

    private val locationCallback = object : LocationCallback() {
        override fun onLocationResult(result: LocationResult) {
            val loc = result.lastLocation ?: return
            myLocation = loc
            updateMyMarker(loc)
            LocationStore.updateMyLocation(loc.latitude, loc.longitude)

            // Broadcast via WiFi Direct service discovery (no connection needed)
            val nodeId = myNodeId ?: return
            val name   = myDisplayName ?: return
            discoveryManager?.startBroadcastingMyself(nodeId, name, loc.latitude, loc.longitude)

            // Also broadcast to already-connected peers via WifiDirectService
            broadcastToConnectedPeers(loc)
        }
    }

    // ── WiFi Direct P2P (for DNS-SD discovery) ────────────────────────────────
    private lateinit var wifiP2pManager: WifiP2pManager
    private lateinit var wifiP2pChannel: WifiP2pManager.Channel
    private var discoveryManager: NearbyDiscoveryManager? = null

    // ── WifiDirectService (for connected peers) ───────────────────────────────
    private var wifiService: NearbyConnectionsService? = null
    private var serviceBound = false

    private val serviceConnection = object : ServiceConnection {
        override fun onServiceConnected(name: ComponentName?, binder: IBinder?) {
            wifiService = (binder as NearbyConnectionsService.LocalBinder).getService()
            serviceBound = true
            // Also receive locations from already-connected peers
            wifiService?.onLocationUpdateReceived = { nodeId, lat, lng, displayName, photoPath ->
                runOnUiThread {
                    handlePeerLocationUpdate(nodeId, lat, lng, displayName, photoPath)
                }
            }
        }
        override fun onServiceDisconnected(name: ComponentName?) {
            wifiService = null; serviceBound = false
        }
    }

    // ── Data ──────────────────────────────────────────────────────────────────
    private val nearbyUsers = mutableMapOf<String, NearbyUser>()
    private val database    by lazy { AppDatabase.getDatabase(this) }

    // ── UI ────────────────────────────────────────────────────────────────────
    private lateinit var bottomSheet:    LinearLayout
    private lateinit var tvPeerName:     TextView
    private lateinit var tvPeerDistance: TextView
    private lateinit var btnChat:        MaterialButton
    private lateinit var btnClose:       ImageButton
    private lateinit var tvOnlineCount:  TextView
    private var selectedNodeId: String? = null

    private val LOCATION_PERMISSION_REQUEST = 2001

    // ─────────────────────────────────────────────────────────────────────────
    // Lifecycle
    // ─────────────────────────────────────────────────────────────────────────

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // OSMDroid config — must be before setContentView
        Configuration.getInstance().apply {
            load(applicationContext, getSharedPreferences("osm_prefs", Context.MODE_PRIVATE))
            userAgentValue              = packageName
            osmdroidTileCache           = File(cacheDir, "osmdroid")
            tileDownloadThreads         = 4
            tileFileSystemCacheMaxBytes = 100L * 1024 * 1024
        }

        setContentView(R.layout.activity_nearby_map)

        fusedClient    = LocationServices.getFusedLocationProviderClient(this)
        wifiP2pManager = getSystemService(Context.WIFI_P2P_SERVICE) as WifiP2pManager
        wifiP2pChannel = wifiP2pManager.initialize(this, mainLooper, null)

        initViews()
        initMap()
        loadMyProfile()
        bindWifiService()
        checkLocationPermissionAndStart()
    }

    override fun onResume() {
        super.onResume()
        mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        mapView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        mapView.onDetach()
        fusedClient.removeLocationUpdates(locationCallback)
        discoveryManager?.cleanup()
        if (serviceBound) { unbindService(serviceConnection); serviceBound = false }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Load my own profile so we can broadcast it
    // ─────────────────────────────────────────────────────────────────────────

    private fun loadMyProfile() {
        lifecycleScope.launch {
            val user = database.userDao().getUser() ?: return@launch
            myNodeId      = wifiService?.getNodeId() ?: user.userId
            myDisplayName = user.displayName
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // UI
    // ─────────────────────────────────────────────────────────────────────────

    private fun initViews() {
        bottomSheet    = findViewById(R.id.bottomSheetPeer)
        tvPeerName     = findViewById(R.id.tvPeerName)
        tvPeerDistance = findViewById(R.id.tvPeerDistance)
        btnChat        = findViewById(R.id.btnChatWithPeer)
        btnClose       = findViewById(R.id.btnClosePeerSheet)
        tvOnlineCount  = findViewById(R.id.tvOnlineCount)

        findViewById<ImageButton>(R.id.btnMapBack).setOnClickListener { finish() }
        btnClose.setOnClickListener { hideBottomSheet() }

        btnChat.setOnClickListener {
            val nodeId = selectedNodeId ?: return@setOnClickListener
            val user   = nearbyUsers[nodeId] ?: return@setOnClickListener
            lifecycleScope.launch {
                if (database.chatDao().getChatById(nodeId) == null) {
                    database.chatDao().insertChat(
                        ChatEntity(
                            chatId           = nodeId,
                            userName         = user.displayName,
                            userProfilePhoto = user.photoPath
                        )
                    )
                }
            }
            startActivity(Intent(this, ChatActivity::class.java).apply {
                putExtra(MainActivity.EXTRA_CHAT_ID,         nodeId)
                putExtra(MainActivity.EXTRA_USER_NAME,       user.displayName)
                putExtra(MainActivity.EXTRA_USER_PHOTO,      user.photoPath)
                putExtra(MainActivity.EXTRA_USE_ROUTED_MODE, false)
            })
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Map
    // ─────────────────────────────────────────────────────────────────────────

    private fun initMap() {
        mapView = findViewById(R.id.mapView)
        mapView.setTileSource(TileSourceFactory.MAPNIK)
        mapView.setMultiTouchControls(true)
        mapView.controller.setZoom(15.0)
        mapView.controller.setCenter(GeoPoint(30.0444, 31.2357))
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Permissions
    // ─────────────────────────────────────────────────────────────────────────

    private fun checkLocationPermissionAndStart() {
        val fine   = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION)
        if (fine == PackageManager.PERMISSION_GRANTED || coarse == PackageManager.PERMISSION_GRANTED) {
            startLocationAndDiscovery()
        } else {
            ActivityCompat.requestPermissions(
                this,
                arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION),
                LOCATION_PERMISSION_REQUEST
            )
        }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == LOCATION_PERMISSION_REQUEST &&
            grantResults.isNotEmpty() && grantResults[0] == PackageManager.PERMISSION_GRANTED) {
            startLocationAndDiscovery()
        } else {
            Toast.makeText(this, "Location permission required.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Start location updates + DNS-SD discovery together
    // ─────────────────────────────────────────────────────────────────────────

    private fun startLocationAndDiscovery() {
        startLocationUpdates()
        startNearbyDiscovery()
    }

    private fun startLocationUpdates() {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION)
        if (fine != PackageManager.PERMISSION_GRANTED) return
        try {
            fusedClient.requestLocationUpdates(locationRequest, locationCallback, Looper.getMainLooper())
            fusedClient.lastLocation.addOnSuccessListener { loc ->
                loc ?: return@addOnSuccessListener
                myLocation = loc
                mapView.controller.animateTo(GeoPoint(loc.latitude, loc.longitude))
                mapView.controller.setZoom(16.0)
                updateMyMarker(loc)
                // Start broadcasting immediately with last known location
                val nodeId = myNodeId ?: return@addOnSuccessListener
                val name   = myDisplayName ?: return@addOnSuccessListener
                discoveryManager?.startBroadcastingMyself(nodeId, name, loc.latitude, loc.longitude)
            }
        } catch (se: SecurityException) {
            Log.e(TAG, "Location permission denied: ${se.message}")
        }
    }

    /**
     * Set up DNS-SD discovery via NearbyDiscoveryManager.
     * This finds ALL nearby devices broadcasting the app's service,
     * regardless of whether they are WiFi Direct connected or not.
     */
    private fun startNearbyDiscovery() {
        discoveryManager = NearbyDiscoveryManager(wifiP2pManager, wifiP2pChannel)
        discoveryManager?.onPeerDiscovered = { nodeId, displayName, lat, lng, photoPath ->
            runOnUiThread {
                handlePeerLocationUpdate(nodeId, lat, lng, displayName, photoPath)
            }
        }

        discoveryManager?.onPeerLost = { nodeId ->
            runOnUiThread { removePeerMarker(nodeId) }
        }

        // Start scanning — works without any WiFi Direct connection
        discoveryManager?.startDiscovering()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Markers
    // ─────────────────────────────────────────────────────────────────────────

    private fun updateMyMarker(loc: Location) {
        lifecycleScope.launch {
            val user     = database.userDao().getUser()
            val bitmap   = buildAvatarBitmap(user?.displayName ?: "Me", user?.profilePhotoPath, isMe = true)
            val geoPoint = GeoPoint(loc.latitude, loc.longitude)

            if (myMarker == null) {
                myMarker = Marker(mapView).apply {
                    position = geoPoint
                    icon     = bitmapToDrawable(bitmap)
                    title    = "You"
                    setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                    setOnMarkerClickListener { _, _ -> hideBottomSheet(); true }
                }
                mapView.overlays.add(myMarker)
            } else {
                myMarker?.position = geoPoint
                myMarker?.icon     = bitmapToDrawable(bitmap)
            }
            mapView.invalidate()
        }
    }

    private fun handlePeerLocationUpdate(
        nodeId: String, lat: Double, lng: Double,
        displayName: String, photoPath: String?
    ) {
        // Don't add ourselves as a peer marker
        if (nodeId == myNodeId) return

        nearbyUsers[nodeId] = NearbyUser(nodeId, displayName, photoPath, lat, lng)
        LocationStore.updatePeer(nodeId, lat, lng)
        updateOnlineCount()

        val bitmap   = buildAvatarBitmap(displayName, photoPath, isMe = false)
        val geoPoint = GeoPoint(lat, lng)
        val existing = peerMarkers[nodeId]

        if (existing == null) {
            val marker = Marker(mapView).apply {
                position = geoPoint
                icon     = bitmapToDrawable(bitmap)
                title    = displayName
                setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_CENTER)
                setOnMarkerClickListener { _, _ -> showPeerBottomSheet(nodeId); true }
            }
            mapView.overlays.add(marker)
            peerMarkers[nodeId] = marker
        } else {
            existing.position = geoPoint
            existing.icon     = bitmapToDrawable(bitmap)
        }
        mapView.invalidate()
    }

    private fun removePeerMarker(nodeId: String) {
        peerMarkers[nodeId]?.let { marker ->
            mapView.overlays.remove(marker)
            mapView.invalidate()
        }
        peerMarkers.remove(nodeId)
        nearbyUsers.remove(nodeId)
        updateOnlineCount()
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Avatar builder
    // ─────────────────────────────────────────────────────────────────────────

    private fun buildAvatarBitmap(name: String, photoPath: String?, isMe: Boolean): Bitmap {
        val sizePx = (72 * resources.displayMetrics.density).toInt()
        val output = Bitmap.createBitmap(sizePx, sizePx, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(output)
        val paint  = Paint(Paint.ANTI_ALIAS_FLAG)
        val radius = sizePx / 2f

        paint.color = if (isMe) Color.parseColor("#673AB7") else pickColor(name)
        canvas.drawCircle(radius, radius, radius, paint)

        val photoBitmap = if (!photoPath.isNullOrEmpty()) {
            try { val f = File(photoPath); if (f.exists()) BitmapFactory.decodeFile(photoPath) else null }
            catch (_: Exception) { null }
        } else null

        if (photoBitmap != null) {
            val scaled = Bitmap.createScaledBitmap(photoBitmap, sizePx, sizePx, true)
            paint.xfermode = PorterDuffXfermode(PorterDuff.Mode.SRC_IN)
            canvas.drawBitmap(scaled, 0f, 0f, paint)
            paint.xfermode = null
        } else {
            val initials = name.split(" ").filter { it.isNotEmpty() }.take(2)
                .joinToString("") { it[0].uppercaseChar().toString() }
            paint.color     = Color.WHITE
            paint.textSize  = sizePx * 0.36f
            paint.typeface  = Typeface.DEFAULT_BOLD
            paint.textAlign = Paint.Align.CENTER
            canvas.drawText(initials, radius, radius - (paint.descent() + paint.ascent()) / 2, paint)
        }

        paint.color       = Color.WHITE
        paint.style       = Paint.Style.STROKE
        paint.strokeWidth = sizePx * 0.05f
        paint.xfermode    = null
        canvas.drawCircle(radius, radius, radius - paint.strokeWidth / 2, paint)
        paint.style = Paint.Style.FILL
        return output
    }

    private fun bitmapToDrawable(bitmap: Bitmap): android.graphics.drawable.BitmapDrawable =
        android.graphics.drawable.BitmapDrawable(resources, bitmap)

    private fun pickColor(name: String): Int {
        val colours = intArrayOf(
            Color.parseColor("#F44336"), Color.parseColor("#E91E63"),
            Color.parseColor("#9C27B0"), Color.parseColor("#2196F3"),
            Color.parseColor("#009688"), Color.parseColor("#FF5722"),
            Color.parseColor("#795548"), Color.parseColor("#607D8B")
        )
        return colours[Math.abs(name.hashCode()) % colours.size]
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Bottom sheet
    // ─────────────────────────────────────────────────────────────────────────

    private fun showPeerBottomSheet(nodeId: String) {
        val user = nearbyUsers[nodeId] ?: return
        selectedNodeId      = nodeId
        tvPeerName.text     = user.displayName
        tvPeerDistance.text = myLocation?.let { myLoc ->
            val res = FloatArray(1)
            Location.distanceBetween(myLoc.latitude, myLoc.longitude, user.latitude, user.longitude, res)
            formatDistance(res[0])
        } ?: "Unknown distance"
        bottomSheet.visibility = View.VISIBLE
        bottomSheet.animate().translationY(0f).setDuration(250).start()
    }

    private fun hideBottomSheet() {
        selectedNodeId = null
        bottomSheet.animate().translationY(400f).setDuration(200).withEndAction {
            bottomSheet.visibility = View.GONE
        }.start()
    }

    private fun formatDistance(metres: Float) = when {
        metres < 1000 -> "${metres.toInt()} m away"
        else          -> "${"%.1f".format(metres / 1000)} km away"
    }

    private fun updateOnlineCount() {
        val count = nearbyUsers.size
        tvOnlineCount.text = if (count == 0) "No users nearby"
        else "$count user${if (count > 1) "s" else ""} nearby"
    }

    // ─────────────────────────────────────────────────────────────────────────
    // Broadcast to already-connected peers
    // ─────────────────────────────────────────────────────────────────────────

    private fun broadcastToConnectedPeers(loc: Location) {
        lifecycleScope.launch {
            val user = database.userDao().getUser() ?: return@launch
            wifiService?.broadcastLocationUpdate(
                lat         = loc.latitude,
                lng         = loc.longitude,
                displayName = user.displayName,
                photoPath   = user.profilePhotoPath
            )
        }
    }

    private fun bindWifiService() {
        bindService(
            Intent(this, NearbyConnectionsService::class.java),
            serviceConnection,
            Context.BIND_AUTO_CREATE
        )
    }

    companion object {
        private const val TAG = "NearbyMapActivity"
    }
}
