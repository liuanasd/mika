package com.wangzan101.mika.mcp

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.wangzan101.mika.MikaApp

/** A package replacement kills the previous relay socket. Restore only existing, enabled access. */
class RelayUpgradeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        (context.applicationContext as MikaApp).mcp.ensureRunning()
    }
}
