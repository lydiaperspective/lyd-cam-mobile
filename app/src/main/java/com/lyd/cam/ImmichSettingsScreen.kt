package com.lyd.cam

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

@OptIn(ExperimentalMaterial3Api::class)
@Composable fun ImmichSettingsScreen(activity:MainActivity,store:GalleryStore,back:()->Unit) {
    val settings=remember{RemoteConnectionStore(activity.applicationContext)}
    val scope=rememberCoroutineScope()
    var connection by remember{mutableStateOf(settings.connection())}
    var url by remember{mutableStateOf(connection?.endpoint.orEmpty())}
    var key by remember{mutableStateOf("")}
    var http by remember{mutableStateOf(connection?.allowHttp?:false)}
    var busy by remember{mutableStateOf(false)}
    var message by remember{mutableStateOf("")}
    var failure by remember{mutableStateOf(false)}
    var confirm by remember{mutableStateOf<String?>(null)}
    fun save(){
        busy=true;message=""
        scope.launch{
            val result=withContext(Dispatchers.IO){runCatching{
                val endpoint=StorageRules.endpoint(url,http)
                val secret=key.trim().ifBlank{
                    check(connection?.endpoint==endpoint){"Enter an API key for this server"}
                    settings.secret()
                }
                RemoteSync.connect(activity.applicationContext,store,endpoint,secret,http)
            }}
            busy=false
            result.onSuccess{connection=it;url=it.endpoint;key="";failure=false;message="Connected to ${it.accountName} (Immich ${it.majorVersion}.x)"}
                .onFailure{failure=true;message=it.message?:"Connection failed"}
        }
    }
    fun preferences(enabled:Boolean,wifi:Boolean,charging:Boolean,imports:Boolean,cache:Int){
        settings.preferences(enabled,wifi,charging,imports,cache)
        connection=settings.connection()
        runCatching{BackupScheduler.configure(activity.applicationContext)}
            .onFailure{failure=true;message=it.message?:"Could not schedule backup"}
    }
    BackHandler{if(!busy)back()}
    Scaffold(topBar={TopAppBar(title={Text("Immich")},navigationIcon={IconButton({if(!busy)back()},enabled=!busy){Icon(Icons.Default.ArrowBack,"Back")}})}){padding->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(20.dp),verticalArrangement=Arrangement.spacedBy(12.dp)){
            Text("Storage provider",style=MaterialTheme.typography.titleLarge)
            Text("Back up galleries to your own Immich server. Choose which galleries to sync or move to remote storage from their gallery menu.")
            connection?.let{Text("Connected account: ${it.accountName}",color=MaterialTheme.colorScheme.primary)}
            OutlinedTextField(url,{url=it},Modifier.fillMaxWidth(),label={Text("Server address")},placeholder={Text("https://immich.example.com")},singleLine=true,enabled=!busy)
            OutlinedTextField(key,{key=it},Modifier.fillMaxWidth(),label={Text(if(connection!=null)"API key (blank keeps saved key)" else "API key")},visualTransformation=PasswordVisualTransformation(),singleLine=true,enabled=!busy)
            Text("Create a dedicated API key in Immich account settings with permission to read your account/server, upload, read and download assets, and create/read albums and add assets. No remote deletion permission is required.",style=MaterialTheme.typography.bodySmall)
            ProviderToggle("Allow unencrypted HTTP","Only for trusted private networks. The key and media are transmitted without TLS.",http,!busy){http=it}
            Button(onClick={if(connection!=null&&runCatching{StorageRules.endpoint(url,http)}.getOrNull()!=connection?.endpoint)confirm="change" else save()},
                enabled=!busy&&url.isNotBlank()&&(key.isNotBlank()||connection!=null),modifier=Modifier.fillMaxWidth()){Text("Test connection and save")}
            if(busy)LinearProgressIndicator(Modifier.fillMaxWidth())
            if(message.isNotBlank())Text(message,color=if(failure)MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
            connection?.let{c->
                HorizontalDivider()
                Text("Automatic backup",style=MaterialTheme.typography.titleLarge)
                ProviderToggle("Enable background backup","Only selected, unlocked galleries; originals remain on this device.",c.enabled,!busy){preferences(it,c.wifiOnly,c.chargingOnly,c.autoImports,c.cacheMiB)}
                ProviderToggle("Unmetered networks only","Typically Wi-Fi. Manual backup and restore can use any connection.",c.wifiOnly,!busy){preferences(c.enabled,it,c.chargingOnly,c.autoImports,c.cacheMiB)}
                ProviderToggle("Only while charging",null,c.chargingOnly,!busy){preferences(c.enabled,c.wifiOnly,it,c.autoImports,c.cacheMiB)}
                ProviderToggle("Automatically back up new SD imports","New import-date galleries will be enabled for automatic backup.",c.autoImports,!busy){preferences(c.enabled,c.wifiOnly,c.chargingOnly,it,c.cacheMiB)}
                HorizontalDivider()
                Text("Preview cache",style=MaterialTheme.typography.titleLarge)
                Text("Up to ${c.cacheMiB} MiB of remote image previews.")
                var cache by remember(c.cacheMiB){mutableFloatStateOf(c.cacheMiB.toFloat())}
                Slider(value=cache,onValueChange={cache=it},valueRange=32f..1024f,steps=30,enabled=!busy,
                    onValueChangeFinished={preferences(c.enabled,c.wifiOnly,c.chargingOnly,c.autoImports,cache.toInt())})
                OutlinedButton(onClick={scope.launch{withContext(Dispatchers.IO){RemoteMediaCache.clear(activity)};failure=false;message="Preview cache cleared"}},enabled=!busy){Text("Clear preview cache")}
                HorizontalDivider()
                OutlinedButton(onClick={confirm="disconnect"},enabled=!busy){Text("Disconnect Immich",color=MaterialTheme.colorScheme.error)}
                Text("Remote-only galleries must be restored before disconnecting or changing servers. This app never deletes Immich originals.",style=MaterialTheme.typography.bodySmall)
            }
        }
    }
    if(confirm!=null)AlertDialog(onDismissRequest={confirm=null},
        title={Text(if(confirm=="disconnect")"Disconnect Immich?" else "Change server?")},
        text={Text("If all originals are on this device, existing backup links will be cleared when the connection changes. Remote originals and albums will remain on the existing server. Restore any remote-only originals first.")},
        confirmButton={TextButton(onClick={
            val action=confirm;confirm=null
            if(action=="change")save() else{
                busy=true;scope.launch{
                    val result=withContext(Dispatchers.IO){runCatching{RemoteSync.disconnect(activity.applicationContext,store);RemoteMediaCache.clear(activity)}}
                    busy=false;result.onSuccess{connection=null;key="";url="";http=false;failure=false;message="Disconnected"}
                        .onFailure{failure=true;message=it.message?:"Could not disconnect"}
                }
            }
        }){Text("Continue")}},dismissButton={TextButton({confirm=null}){Text("Cancel")}})
}
@Composable private fun ProviderToggle(title:String,description:String?,checked:Boolean,enabled:Boolean,change:(Boolean)->Unit){
    Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically,horizontalArrangement=Arrangement.spacedBy(12.dp)){
        Column(Modifier.weight(1f)){Text(title);description?.let{Text(it,style=MaterialTheme.typography.bodySmall)}}
        Switch(checked,change,enabled=enabled)
    }
}
