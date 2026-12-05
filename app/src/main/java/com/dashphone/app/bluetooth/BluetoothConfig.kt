package com.dashphone.app.bluetooth

import java.util.UUID

object BluetoothConfig {
    const val SERVICE_NAME: String = "Dashphone Remote Camera"
    val SERVICE_UUID: UUID = UUID.fromString("3dbb5dc0-66f0-4d10-9f3d-c6d35e4f7252")
    const val MAX_FRAME_BYTES: Int = 64 * 1024
}
