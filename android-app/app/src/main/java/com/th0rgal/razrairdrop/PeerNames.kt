package com.th0rgal.razrairdrop

import android.content.Context
import android.content.SharedPreferences
import androidx.core.content.edit

/** Names of devices by their radio address, which is all that AWDL itself tells about them. */
object PeerNames {
    private const val MOST = 64

    private fun prefs(context: Context): SharedPreferences =
        context.applicationContext.getSharedPreferences("peer_names", Context.MODE_PRIVATE)

    fun get(context: Context, mac: String?): String =
        mac?.let { prefs(context).getString(it.lowercase(), null) }.orEmpty()

    fun put(context: Context, mac: String?, name: String) {
        if (mac.isNullOrBlank() || name.isBlank() || get(context, mac) == name) return
        val prefs = prefs(context)
        prefs.edit {
            // Apple devices change their address now and then; don't collect them forever.
            if (prefs.all.size >= MOST) clear()
            putString(mac.lowercase(), name)
        }
    }
}
