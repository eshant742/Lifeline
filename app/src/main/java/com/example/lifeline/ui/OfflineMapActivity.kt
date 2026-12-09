package com.example.lifeline.ui

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Bundle
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.example.lifeline.data.AppDatabase
import com.example.lifeline.data.MessageRepository
import com.example.lifeline.databinding.ActivityOfflineMapBinding
import com.example.lifeline.utils.LocationManager
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import org.osmdroid.config.Configuration
import org.osmdroid.tileprovider.tilesource.OnlineTileSourceBase
import org.osmdroid.util.GeoPoint
import org.osmdroid.util.MapTileIndex
import org.osmdroid.views.overlay.Marker
import java.io.File

/**
 * OfflineMapActivity — Displays SOS signals on an offline map.
 * Uses osmdroid for map rendering (works without internet with cached tiles).
 * Markers are color-coded: Red for TRAPPED, Green for SAFE.
 */
class OfflineMapActivity : AppCompatActivity() {

    private lateinit var binding: ActivityOfflineMapBinding
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var hasCenteredOnSignalOrGps = false

    // Esri World Street Map tile source (no API key required, avoids OSM's strict IP/UA blocks)
    private val esriWorldStreetMap = object : OnlineTileSourceBase(
        "EsriWorldStreetMap",
        0,
        18,
        256,
        "",
        arrayOf("https://server.arcgisonline.com/ArcGIS/rest/services/World_Street_Map/MapServer/tile/")
    ) {
        override fun getTileURLString(pMapTileIndex: Long): String {
            return "${getBaseUrl()}${MapTileIndex.getZoom(pMapTileIndex)}/" +
                "${MapTileIndex.getY(pMapTileIndex)}/" +
                "${MapTileIndex.getX(pMapTileIndex)}"
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        // Configure osmdroid with a unique User-Agent (OpenStreetMap blocks empty/generic ones)
        val osmPrefs = getSharedPreferences("${packageName}_preferences", MODE_PRIVATE)
        val osmConfig = Configuration.getInstance()
        osmConfig.load(applicationContext, osmPrefs)
        osmConfig.userAgentValue = "LifelineEmergencySOS/1.0"

        // Clear any previously cached "Access blocked" tiles once after setting the User-Agent
        if (!osmPrefs.getBoolean("osm_ua_fixed_v1", false)) {
            osmConfig.osmdroidTileCache?.deleteRecursively()
            osmPrefs.edit().putBoolean("osm_ua_fixed_v1", true).apply()
        }

        // Keep tile cache inside app-private storage so no storage permissions are needed
        val osmBaseDir = File(filesDir, "osmdroid").apply { mkdirs() }
        val osmTilesDir = File(osmBaseDir, "tiles").apply { mkdirs() }
        osmConfig.osmdroidBasePath = osmBaseDir
        osmConfig.osmdroidTileCache = osmTilesDir

        binding = ActivityOfflineMapBinding.inflate(layoutInflater)
        setContentView(binding.root)

        setupMap()
        loadMarkers()

        binding.btnBack.setOnClickListener {
            finish()
        }
    }

    private fun setupMap() {
        binding.mapView.apply {
            setTileSource(esriWorldStreetMap)
            setUseDataConnection(true)
            setMultiTouchControls(true)
        }

        if (!hasInternetConnection()) {
            Toast.makeText(
                this,
                "Offline mode: showing cached map tiles & SOS pins",
                Toast.LENGTH_LONG
            ).show()
        }

        // If launched with specific coordinates (from a signal card or current GPS), center on them
        val lat = intent.getDoubleExtra("latitude", 0.0)
        val lng = intent.getDoubleExtra("longitude", 0.0)
        val name = intent.getStringExtra("senderName")

        if (lat != 0.0 || lng != 0.0) {
            hasCenteredOnSignalOrGps = true
            val point = GeoPoint(lat, lng)
            binding.mapView.controller.setZoom(if (name != null) 17.0 else 15.0)
            binding.mapView.controller.setCenter(point)
            return
        }

        // Fallback to device's last known GPS/Network location instead of (0.0, 0.0) ocean
        val locationManager = LocationManager(this)
        val lastKnown = locationManager.getLastKnownLocationSync()
        if (lastKnown != null && (lastKnown.latitude != 0.0 || lastKnown.longitude != 0.0)) {
            hasCenteredOnSignalOrGps = true
            binding.mapView.controller.setZoom(15.0)
            binding.mapView.controller.setCenter(GeoPoint(lastKnown.latitude, lastKnown.longitude))
        } else {
            // World-level fallback until GPS or a signal provides coordinates
            binding.mapView.controller.setZoom(3.0)
            binding.mapView.controller.setCenter(GeoPoint(20.5937, 78.9629))
            locationManager.getLastKnownLocation { gpsLat, gpsLng ->
                if (!isFinishing && !isDestroyed && !hasCenteredOnSignalOrGps &&
                    (gpsLat != 0.0 || gpsLng != 0.0)
                ) {
                    hasCenteredOnSignalOrGps = true
                    binding.mapView.controller.setZoom(15.0)
                    binding.mapView.controller.setCenter(GeoPoint(gpsLat, gpsLng))
                    binding.mapView.invalidate()
                }
            }
        }
    }

    private fun hasInternetConnection(): Boolean {
        val cm = getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return false
        val network = cm.activeNetwork ?: return false
        val caps = cm.getNetworkCapabilities(network) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }

    private fun loadMarkers() {
        val db = AppDatabase.getDatabase(this)
        scope.launch {
            try {
                val rawMessages = withContext(Dispatchers.IO) {
                    db.messageDao().getAllMessages().first()
                }
                val personSignals = MessageRepository.summarizeSignalsByPerson(rawMessages)

                var firstSignalWithCoords: com.example.lifeline.data.MessageEntity? = null
                for (signal in personSignals) {
                    val message = signal.message
                    if (message.latitude != 0.0 || message.longitude != 0.0) {
                        if (firstSignalWithCoords == null) firstSignalWithCoords = message
                        val isTrapped = message.status == "TRAPPED" || message.status == "INJURED"
                        val titleSuffix = if (signal.signalCount > 1) " (${signal.signalCount} signals)" else ""
                        val snippet = buildString {
                            append("${message.status} (P${message.priority}): ${message.content}")
                            if (message.senderPhone.isNotEmpty()) append("\n📞 ${message.senderPhone}")
                            if (message.bloodType.isNotEmpty()) append("\n🩸 Blood: ${message.bloodType}")
                            if (message.allergies.isNotEmpty()) append("\n⚠️ Allergies: ${message.allergies}")
                            if (message.medicalConditions.isNotEmpty()) append("\n🏥 Conditions: ${message.medicalConditions}")
                            if (message.emergencyContact.isNotEmpty()) append("\n🆘 ICE: ${message.emergencyContact}")
                        }
                        addMarker(
                            message.latitude,
                            message.longitude,
                            "[${message.status}] ${message.senderName}$titleSuffix",
                            snippet,
                            isTrapped
                        )
                    }
                }

                // If no specific coordinates passed and we have messages, zoom to fit
                val lat = intent.getDoubleExtra("latitude", 0.0)
                val lng = intent.getDoubleExtra("longitude", 0.0)
                if (lat == 0.0 && lng == 0.0 && firstSignalWithCoords != null) {
                    hasCenteredOnSignalOrGps = true
                    binding.mapView.controller.setZoom(15.0)
                    binding.mapView.controller.setCenter(
                        GeoPoint(firstSignalWithCoords.latitude, firstSignalWithCoords.longitude)
                    )
                }

                binding.mapView.invalidate()
            } catch (e: Exception) {
                e.printStackTrace()
            }
        }
    }

    private fun addMarker(lat: Double, lng: Double, title: String, snippet: String, isTrapped: Boolean) {
        val marker = Marker(binding.mapView)
        marker.position = GeoPoint(lat, lng)
        marker.setAnchor(Marker.ANCHOR_CENTER, Marker.ANCHOR_BOTTOM)
        marker.title = title
        marker.snippet = snippet
        // osmdroid default marker (red pin). We differentiate via title prefix.
        binding.mapView.overlays.add(marker)
    }

    override fun onResume() {
        super.onResume()
        binding.mapView.onResume()
    }

    override fun onPause() {
        super.onPause()
        binding.mapView.onPause()
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}
