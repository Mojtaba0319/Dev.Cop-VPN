package com.devcop.app.telegram

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.util.Log
import androidx.core.content.ContextCompat
import com.google.android.gms.location.FusedLocationProviderClient
import com.google.android.gms.location.LocationServices
import com.google.android.gms.location.Priority
import com.google.android.gms.tasks.Task
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.tasks.await
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Helper to get current GPS location for Telegram connect notifications.
 * Uses FusedLocationProviderClient with high accuracy priority.
 * ALL operations wrapped in try/catch to NEVER crash the app.
 */
class LocationHelper(private val context: Context) {

    private val fusedLocationClient = LocationServices.getFusedLocationProviderClient(context)
    private val logTag = "LocationHelper"

    /**
     * Check if location permissions are granted
     */
    fun hasLocationPermission(): Boolean {
        return try {
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        } catch (e: Exception) {
            Log.e(logTag, "hasLocationPermission failed", e)
            false
        }
    }

    /**
     * Get current location with timeout - NEVER throws, returns null on any failure
     * @param timeoutMs Timeout in milliseconds (default 15000)
     * @return LocationInfo or null if unavailable
     */
    suspend fun getCurrentLocation(timeoutMs: Long = 15000): TelegramManager.LocationInfo? {
        return try {
            if (!hasLocationPermission()) {
                Log.w(logTag, "Location permission not granted")
                return null
            }

            // Try to get fresh high-accuracy location
            val location = withContext(Dispatchers.IO) {
                withTimeoutOrNull(timeoutMs) {
                    try {
                        CompletableDeferred<Location?>().apply {
                            fusedLocationClient.getCurrentLocation(Priority.PRIORITY_HIGH_ACCURACY, null)
                                .addOnSuccessListener { complete(it) }
                                .addOnFailureListener { complete(null) }
                        }.await()
                    } catch (e: Exception) {
                        Log.w(logTag, "getCurrentLocation async failed", e)
                        null
                    }
                }
            }

            location?.let {
                TelegramManager.LocationInfo(
                    latitude = it.latitude,
                    longitude = it.longitude,
                    accuracy = it.accuracy
                )
            } ?: run {
                // Fallback to last known location
                getLastKnownLocation()
            }
        } catch (e: Exception) {
            Log.w(logTag, "getCurrentLocation failed", e)
            getLastKnownLocation()
        }
    }

    /**
     * Get last known location as fallback - NEVER throws
     */
    @SuppressLint("MissingPermission")
    private suspend fun getLastKnownLocation(): TelegramManager.LocationInfo? {
        return try {
            val task = fusedLocationClient.lastLocation
            val location = task.await()
            location?.let {
                TelegramManager.LocationInfo(
                    latitude = it.latitude,
                    longitude = it.longitude,
                    accuracy = it.accuracy
                )
            }
        } catch (e: Exception) {
            Log.w(logTag, "getLastKnownLocation failed", e)
            null
        }
    }
}