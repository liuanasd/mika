package com.wangzan101.mika.core.run

import java.util.UUID

/** A task holds the device from dispatch through teardown, including manual takeover and pauses. */
class DeviceTaskAdmission {
    private var ticket: String? = null
    private var claimed = false

    @Synchronized fun reserve(): String? {
        if (ticket != null) return null
        return UUID.randomUUID().toString().also { ticket = it }
    }

    @Synchronized fun claim(reservedTicket: String? = null): String? {
        val next = reservedTicket ?: reserve() ?: return null
        if (ticket != next || claimed) return null
        claimed = true
        return next
    }

    @Synchronized fun releaseReservation(reservedTicket: String) {
        if (!claimed && ticket == reservedTicket) ticket = null
    }

    @Synchronized fun finish(claimedTicket: String) {
        if (claimed && ticket == claimedTicket) {
            claimed = false
            ticket = null
        }
    }

    @Synchronized fun isBusy(): Boolean = ticket != null

    companion object {
        const val BUSY_CODE = "DEVICE_BUSY"
        const val BUSY_MESSAGE = "设备上已有任务在运行或等待人工处理。请结束当前任务后重试。"
    }
}
