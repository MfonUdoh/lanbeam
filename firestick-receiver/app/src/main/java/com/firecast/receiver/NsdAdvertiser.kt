package com.firecast.receiver

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.net.wifi.WifiManager
import android.os.Build
import android.util.Log

class NsdAdvertiser(
    private val context: Context,
    private val port: Int,
) {
    companion object {
        private const val TAG = "FireCastNsd"
        const val SERVICE_TYPE = "_firecast._tcp."
    }

    private var nsdManager: NsdManager? = null
    private var registrationListener: NsdManager.RegistrationListener? = null
    private var multicastLock: WifiManager.MulticastLock? = null
    private var registered = false

    fun deviceDisplayName(): String {
        val model = Build.MODEL?.trim().orEmpty()
        return if (model.isNotEmpty()) {
            "FireCast ($model)"
        } else {
            "FireCast TV"
        }
    }

    fun start(onRegistered: (String) -> Unit = {}) {
        stop()
        try {
            val wifiManager = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            multicastLock = wifiManager?.createMulticastLock("FireCastMdnsLock")?.apply {
                setReferenceCounted(false)
                acquire()
            }
        } catch (e: Exception) {
            Log.w(TAG, "MulticastLock unavailable: ${e.message}")
        }

        val serviceInfo = NsdServiceInfo().apply {
            serviceName = deviceDisplayName()
            serviceType = SERVICE_TYPE
            port = this@NsdAdvertiser.port
        }

        val listener = object : NsdManager.RegistrationListener {
            override fun onServiceRegistered(info: NsdServiceInfo) {
                registered = true
                Log.i(TAG, "mDNS registered: ${info.serviceName} on port $port")
                onRegistered(info.serviceName)
            }

            override fun onRegistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                registered = false
                Log.e(TAG, "mDNS registration failed: code=$errorCode")
            }

            override fun onServiceUnregistered(info: NsdServiceInfo) {
                registered = false
                Log.i(TAG, "mDNS unregistered: ${info.serviceName}")
            }

            override fun onUnregistrationFailed(info: NsdServiceInfo, errorCode: Int) {
                Log.e(TAG, "mDNS unregistration failed: code=$errorCode")
            }
        }

        try {
            nsdManager = context.getSystemService(Context.NSD_SERVICE) as? NsdManager
            registrationListener = listener
            nsdManager?.registerService(serviceInfo, NsdManager.PROTOCOL_DNS_SD, listener)
        } catch (e: Exception) {
            Log.e(TAG, "Failed to start NSD registration", e)
        }
    }

    fun stop() {
        try {
            if (registered && registrationListener != null) {
                nsdManager?.unregisterService(registrationListener)
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error unregistering NSD: ${e.message}")
        } finally {
            registered = false
            registrationListener = null
        }

        try {
            if (multicastLock?.isHeld == true) {
                multicastLock?.release()
            }
        } catch (e: Exception) {
            Log.w(TAG, "Error releasing MulticastLock: ${e.message}")
        } finally {
            multicastLock = null
        }
    }
}
