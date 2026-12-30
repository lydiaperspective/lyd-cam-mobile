package com.lyd.cam

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.compose.setContent
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner

class MainActivity : FragmentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        WindowCompat.setDecorFitsSystemWindows(window,false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val gallery=GalleryStore(applicationContext)
        if(RemoteConnectionStore(applicationContext).connection()!=null)runCatching{BackupScheduler.configure(applicationContext)}
        cacheDir.listFiles()?.filter{it.name.startsWith("remote-video-")&&System.currentTimeMillis()-it.lastModified()>24*60*60_000L}?.forEach{it.delete()}
        setContent {
            MaterialTheme(colorScheme=darkColorScheme(
                primary=Color(0xFFBDEBDE),onPrimary=Color(0xFF14382E),secondary=Color(0xFFB2CCC3),
                background=Color(0xFF101415),surface=Color(0xFF171D1D),surfaceVariant=Color(0xFF293332),
                onSurface=Color(0xFFE2ECE8),onBackground=Color(0xFFE2ECE8))) {
                var page by remember { mutableStateOf("camera") }
                var startImport by remember { mutableStateOf(false) }
                val controller=remember { WindowInsetsControllerCompat(window,window.decorView) }
                SideEffect {
                    if(page=="camera") {
                        controller.systemBarsBehavior=WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                        controller.hide(WindowInsetsCompat.Type.systemBars())
                    } else controller.show(WindowInsetsCompat.Type.systemBars())
                }
                Surface(Modifier.fillMaxSize(),color=MaterialTheme.colorScheme.background) {
                    when(page) {
                        "camera" -> CameraScreen(this,gallery,openGallery={ import -> startImport=import;page="gallery" },openSettings={page="settings"})
                        "settings" -> SettingsScreen(this,gallery){page="camera"}
                        else -> GalleryScreen(this,gallery,startImport){page="camera"}
                    }
                }
            }
        }
    }
}
