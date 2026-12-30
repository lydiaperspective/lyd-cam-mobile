package com.lyd.cam

import android.content.Intent
import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun SettingsScreen(activity:MainActivity,store:GalleryStore,back:()->Unit) {
    var providers by remember{mutableStateOf(false)}
    if(providers){ImmichSettingsScreen(activity,store){providers=false};return}
    val prefs=remember{activity.getSharedPreferences("settings",0)}
    var folder by remember{mutableStateOf(prefs.getString("captureFolder",null))}
    var error by remember{mutableStateOf("")}
    val pick=rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { uri ->
        if(uri!=null) runCatching {
            activity.contentResolver.takePersistableUriPermission(uri,Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            folder=uri.toString();prefs.edit().putString("captureFolder",folder).apply();error=""
        }.onFailure {error="Folder permission unavailable: ${it.message}"}
    }
    BackHandler(onBack=back)
    Scaffold(topBar={TopAppBar(title={Text("Settings")},navigationIcon={IconButton(back){Icon(Icons.Default.ArrowBack,"Back")}})}) { padding ->
        Column(Modifier.padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(14.dp)) {
            Text("Storage",style=MaterialTheme.typography.titleLarge)
            Text("Camera originals are retained in the app library. Choose an additional destination for copies of new captures.")
            Text(folder?.let {Uri.parse(it).lastPathSegment} ?: "App library only",style=MaterialTheme.typography.bodyMedium)
            Button(onClick={pick.launch(folder?.let(Uri::parse))}){Text("Choose output folder")}
            if(folder!=null) OutlinedButton(onClick={prefs.edit().remove("captureFolder").apply();folder=null}){Text("Use app library only")}
            if(error.isNotBlank()) Text(error,color=MaterialTheme.colorScheme.error)
            HorizontalDivider()
            Text("Integrations",style=MaterialTheme.typography.titleLarge)
            Text("Immich · "+(RemoteConnectionStore(activity).connection()?.accountName ?: "Not connected"))
            OutlinedButton(onClick={providers=true}){Text("Storage providers")}
            HorizontalDivider()
            Text("Privacy",style=MaterialTheme.typography.titleLarge)
            Text("Gallery locks restrict access within LYD Cam. They do not encrypt files or protect any exported copies. App-private originals are removed if you uninstall the app.")
            HorizontalDivider()
            Text("LYD Cam",style=MaterialTheme.typography.titleLarge)
            Text("Camera2  •  UVC  •  RAW import")
        }
    }
}
