package com.fadil.obdhud.receiver

import android.app.admin.DeviceAdminReceiver
import android.content.ComponentName
import android.content.Context

/**
 * Quyền Quản trị thiết bị (chỉ dùng quyền force-lock để tắt màn hình OXPRO X360 tức thì khi người lái yêu cầu).
 */
class OxproDeviceAdminReceiver : DeviceAdminReceiver() {
    companion object {
        fun componentName(context: Context): ComponentName {
            return ComponentName(context.applicationContext, OxproDeviceAdminReceiver::class.java)
        }
    }
}
