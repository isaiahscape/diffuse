package com.depthware.lwp.diffuse.manager

import android.net.Uri
import com.depthware.lwp.diffuse.application.DiffuseApplication
import com.depthware.lwp.diffuse.v2.R

object SliceNotifier {
    private val settingsSliceUri by lazy {
        Uri.parse(DiffuseApplication.appContext().getString(R.string.wallpaper_settings_slice_uri))
    }

    fun notifyChange() {
        DiffuseApplication.appContext().contentResolver.notifyChange(settingsSliceUri, null)
    }
}
