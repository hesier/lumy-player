package com.hesier.lumy.ui.settings

import android.content.Context
import com.hesier.lumy.R
import com.hesier.lumy.data.ServerProxy

internal fun ServerProxy.summary(context: Context): String {
    val config = activeConfig ?: return context.getString(R.string.proxy_status_off)
    return context.getString(R.string.proxy_status_on, config.type.name, config.address.authority)
}
