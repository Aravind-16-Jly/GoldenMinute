package com.goldenminute.app

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.os.VibrationEffect
import android.os.Vibrator
import android.speech.tts.TextToSpeech
import android.media.AudioAttributes
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.util.Locale
import java.util.UUID
import kotlin.math.sqrt

private val Navy = Color(0xFF080F1C)
private val Slate = Color(0xFF131D2D)
private val Teal = Color(0xFF64E7D6)
private val Red = Color(0xFFF43F5E)
private val Muted = Color(0xFFA5B4C8)
private val Green = Color(0xFF133839)

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContent {
            MaterialTheme(colorScheme = darkColorScheme(primary=Red, onPrimary=Color.White,
                secondary=Teal, onSecondary=Navy, background=Navy, surface=Slate,
                onSurface=Color(0xFFF1F5F9), onBackground=Color(0xFFF1F5F9),
                surfaceVariant=Green, onSurfaceVariant=Muted)) { EssentialHome(this) }
        }
    }
}

private fun allowed(c: Context, permission: String) = ContextCompat.checkSelfPermission(c, permission) == PackageManager.PERMISSION_GRANTED
private fun validPhone(phone: String) = phone.matches(Regex("\\+?[0-9]{7,15}"))
private fun ageMs(location: Location) = ((SystemClock.elapsedRealtimeNanos()-location.elapsedRealtimeNanos)/1_000_000L).coerceAtLeast(0L)
private fun freshFix(location: Location?) = location != null && ageMs(location) <= 30_000L
private fun locationText(location: Location?): String {
    if (location == null) return "Location not yet available."
    val age = ageMs(location)/1000
    val accuracy = if(location.hasAccuracy()) "±${location.accuracy.toInt()} m" else "unknown accuracy"
    val coords = String.format(Locale.US,"%.6f, %.6f",location.latitude,location.longitude)
    return "$coords • $accuracy\n${if(age>30) "Last known" else "Recent fix"} • ${age}s old\nhttps://maps.google.com/?q=${location.latitude},${location.longitude}"
}

@Composable private fun Panel(color: Color=Slate, content: @Composable ColumnScope.()->Unit) {
    Card(modifier=Modifier.fillMaxWidth(),shape=RoundedCornerShape(22.dp),colors=CardDefaults.cardColors(containerColor=color)) {
        Column(Modifier.padding(16.dp),verticalArrangement=Arrangement.spacedBy(10.dp),content=content)
    }
}

@SuppressLint("MissingPermission")
@OptIn(ExperimentalMaterial3Api::class)
@Composable private fun EssentialHome(activity: MainActivity) {
    val c = LocalContext.current
    val prefs = remember { c.getSharedPreferences("golden_minute_prefs",Context.MODE_PRIVATE) }
    val mesh = remember { GoldenMesh(c.applicationContext) }
    val speech = remember { EmergencySpeech(c.applicationContext) }
    val sms = remember { EmergencySms(c.applicationContext) }
    val camera = remember { c.getSystemService(Context.CAMERA_SERVICE) as CameraManager }
    @Suppress("DEPRECATION") val vibrator = remember { c.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator }
    var contact by remember { mutableStateOf("") }
    var savedContacts by remember { mutableStateOf(
        (prefs.getString("trusted_contacts", prefs.getString("contact_phone", "")) ?: "")
            .split(',', '\n', ';').map { it.trim() }.filter(::validPhone).distinct().take(10)
    ) }
    var demo by remember { mutableStateOf(prefs.getBoolean("training_mode", true)) }
    var armed by remember { mutableStateOf(false) }
    var foreground by remember { mutableStateOf(true) }
    var page by remember { mutableStateOf("Home") }
    var countdown by remember { mutableStateOf(-1) }
    var cause by remember { mutableStateOf("") }
    var active by remember { mutableStateOf<RescueIncident?>(null) }
    var signals by remember { mutableStateOf(false) }
    var light by remember { mutableStateOf(false) }
    var vibration by remember { mutableStateOf(false) }
    var location by remember { mutableStateOf<Location?>(null) }
    var locationStatus by remember { mutableStateOf("Grant precise location and enable GPS.") }
    var permissionEpoch by remember { mutableStateOf(0) }
    var clock by remember { mutableStateOf(0L) }
    var notice by remember { mutableStateOf("") }
    var aidStep by remember { mutableStateOf(0) }
    var pendingIsDemo by remember { mutableStateOf(true) }
    var peerRecipients by remember { mutableStateOf<Set<String>>(emptySet()) }
    var locationFollowup by remember { mutableStateOf(false) }
    var incidentContacts by remember { mutableStateOf<List<String>>(emptyList()) }
    var silentIncident by remember { mutableStateOf(false) }
    var manualIncident by remember { mutableStateOf(false) }
    var callStatus by remember { mutableStateOf("") }
    var confirmCancelQueue by remember { mutableStateOf(false) }
    var autoRequestedPeers by remember { mutableStateOf<Set<String>>(emptySet()) }
    fun saveContacts(numbers: List<String>) {
        savedContacts = numbers
        prefs.edit().putString("trusted_contacts", numbers.joinToString(","))
            .putString("contact_phone", numbers.firstOrNull() ?: "").apply()
    }
    val allPermissions = remember { (requiredMeshPermissions().toList()+listOf(Manifest.permission.CAMERA,Manifest.permission.SEND_SMS,Manifest.permission.READ_PHONE_STATE)).distinct().toTypedArray() }
    val permissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { permissionEpoch++ }
    val smsPermissionLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        permissionEpoch++
        notice = if (granted) "SMS permission granted. You can now send a test SMS." else "SMS permission denied. Allow SMS in Android Settings > Apps > GoldenMinute > Permissions."
    }
    fun stopSignals() {
        signals=false
        runCatching { vibrator.cancel() }; vibration=false
        runCatching { camera.cameraIdList.forEach { id -> if(camera.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true) camera.setTorchMode(id,false) } }
        light=false; speech.stop()
    }
    fun startSignals() {
        if(signals) return
        signals=true
        light=runCatching { val id=camera.cameraIdList.first { camera.getCameraCharacteristics(it).get(CameraCharacteristics.FLASH_INFO_AVAILABLE)==true }; camera.setTorchMode(id,true); true }.getOrDefault(false)
        vibration=runCatching { if(!vibrator.hasVibrator()) false else { if(Build.VERSION.SDK_INT>=26) vibrator.vibrate(VibrationEffect.createWaveform(longArrayOf(0,600,600),0)) else { @Suppress("DEPRECATION") vibrator.vibrate(longArrayOf(0,600,600),0) }; true } }.getOrDefault(false)
    }
    fun trigger(reason: String, test: Boolean=demo, manual: Boolean=false, silent: Boolean=false) {
        if(countdown>=0 || active!=null) return
        cause=reason; pendingIsDemo=test; manualIncident=manual; silentIncident=silent
        callStatus=""; countdown=3; page="Home"
        if (silent) { stopSignals(); mesh.stop() }
        else {
            startSignals()
            speech.speak(if(test) "Training alert. Are you safe?" else "Emergency alert. Cancel if you are safe.")
        }
    }
    fun cancel() { countdown=-1; stopSignals(); silentIncident=false; manualIncident=false }
    // Explicit emergency calling remains available even when training mode is on.
    // The system dialer, not this third-party app, places the emergency call.
    fun open112() {
        runCatching { activity.startActivity(Intent(Intent.ACTION_DIAL,Uri.parse("tel:112"))) }
            .onSuccess { callStatus="112 dialer opened — press Call to connect." }
            .onFailure { callStatus="Unable to open dialer. Use the phone's emergency calling screen."; notice=callStatus }
    }
    fun startMesh() { if(meshPermissionsGranted(c)) mesh.start() else permissionLauncher.launch(allPermissions) }
    fun endIncident() { active=null; mesh.stop(); autoRequestedPeers=emptySet(); peerRecipients=emptySet(); stopSignals(); silentIncident=false; manualIncident=false; callStatus=""; aidStep=0; page="Home" }
    DisposableEffect(Unit) { onDispose { stopSignals(); speech.close(); mesh.stop() } }
    DisposableEffect(permissionEpoch) { sms.observeSignal(); onDispose { sms.close() } }
    // Fast retries while the activity process is alive, plus persisted Android JobScheduler fallback.
    LaunchedEffect(Unit) {
        while(true) {
            withContext(Dispatchers.IO) { runCatching { sms.tick() } }
            sms.refresh()
            delay(3000L)
        }
    }
    DisposableEffect(activity) {
        val observer=LifecycleEventObserver { _,event ->
            if(event==Lifecycle.Event.ON_START) { foreground=true; permissionEpoch++; if(active?.fresh()==true && !silentIncident && meshPermissionsGranted(c) && !mesh.running) mesh.start() }
            if(event==Lifecycle.Event.ON_STOP) {
                foreground=false; armed=false; countdown=-1; stopSignals()
                // Keep an active, verified SOS transfer alive while the system dialer is visible.
                // Android may still suspend/kill this process; no background delivery guarantee.
                if(active?.fresh()!=true || silentIncident) mesh.stop()
            }
        }
        activity.lifecycle.addObserver(observer)
        onDispose { activity.lifecycle.removeObserver(observer) }
    }
    DisposableEffect(armed,active!=null,countdown>=0) {
        if(armed || active!=null || countdown>=0) activity.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        onDispose { activity.window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) }
    }
    // Real location updates, not a cached-coordinate-only lookup. Only while visible.
    DisposableEffect(foreground,permissionEpoch) {
        val lm=c.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        val listener=object:LocationListener {
            override fun onLocationChanged(fix:Location) {
                val old=location
                if(old==null || ageMs(old)>10000L || (ageMs(fix)<=ageMs(old) && (!old.hasAccuracy() || (fix.hasAccuracy() && fix.accuracy<=old.accuracy+10f)))) location=Location(fix)
                locationStatus="Location updates active."
            }
            override fun onProviderEnabled(provider:String) { locationStatus="Provider enabled; waiting for fix." }
            override fun onProviderDisabled(provider:String) { locationStatus="A location provider is disabled." }
            @Deprecated("Legacy callback") override fun onStatusChanged(provider:String?,status:Int,extras:Bundle?) {}
        }
        if(foreground && (allowed(c,Manifest.permission.ACCESS_FINE_LOCATION)||allowed(c,Manifest.permission.ACCESS_COARSE_LOCATION))) {
            var count=0
            for(provider in listOf(LocationManager.GPS_PROVIDER,LocationManager.NETWORK_PROVIDER)) {
                if(provider==LocationManager.GPS_PROVIDER && !allowed(c,Manifest.permission.ACCESS_FINE_LOCATION)) continue
                runCatching { lm.requestLocationUpdates(provider,2000L,0f,listener,Looper.getMainLooper()); if(lm.isProviderEnabled(provider)) count++ }
            }
            locationStatus=if(count>0) "Waiting for fresh location…" else "Enable Location services."
        }
        onDispose { runCatching { lm.removeUpdates(listener) } }
    }
    LaunchedEffect(foreground) { while(foreground) { clock=SystemClock.elapsedRealtime(); delay(1000) } }
    // Experimental phone-motion heuristic. No medical or crash diagnosis.
    DisposableEffect(armed,foreground,demo) {
        val manager=c.getSystemService(Context.SENSOR_SERVICE) as SensorManager
        val sensor=manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        var fallAt=-10000L; var last=-60000L
        val listener=object:SensorEventListener {
            override fun onAccuracyChanged(sensor:Sensor?,accuracy:Int) {}
            override fun onSensorChanged(e:SensorEvent) {
                if(e.values.size<3) return
                val mag=sqrt(e.values.take(3).sumOf { (it*it).toDouble() })
                val now=SystemClock.elapsedRealtime()
                if(mag<3.0) fallAt=now
                if(now-last>30000L && (mag>40.0 || (now-fallAt in 0L..1200L && mag>23.0))) {
                    last=now; trigger("Possible fall or impact detected",demo)
                }
            }
        }
        if(armed && foreground && sensor!=null) manager.registerListener(listener,sensor,SensorManager.SENSOR_DELAY_GAME)
        if(armed && sensor==null) { armed=false; notice="Motion sensor unavailable. Use manual SOS." }
        onDispose { manager.unregisterListener(listener) }
    }
    // Exactly three displayed countdown seconds; cancellation stops the attention signals.
    LaunchedEffect(countdown) {
        if(countdown>0) { delay(1000); countdown-- }
        else if(countdown==0) {
            val fix=location
            val i=RescueIncident(UUID.randomUUID().toString(),System.currentTimeMillis(),cause,
                if(pendingIsDemo) "Demo location — no personal coordinates" else locationText(fix),pendingIsDemo)
            active=i; countdown=-1; autoRequestedPeers=emptySet(); peerRecipients=emptySet(); locationFollowup=freshFix(fix); incidentContacts=savedContacts.toList()
            if(i.demo) sms.demo(incidentContacts)
            else {
                // Keep the SOS concise; include an incident identifier and a timestamp if delayed.
                val whenText=java.text.SimpleDateFormat("dd MMM HH:mm'Z'",Locale.US).apply { timeZone=java.util.TimeZone.getTimeZone("UTC") }.format(java.util.Date(i.created))
                val reason=if(manualIncident) "Urgent help" else "Possible accident/fall"
                val map=if(fix!=null) String.format(Locale.US,"%s GPS https://maps.google.com/?q=%.5f,%.5f",if(freshFix(fix)) "Recent" else "Last known",fix.latitude,fix.longitude) else "Location pending"
                sms.send(incidentContacts,"GoldenMinute SOS ${i.id.take(8)} $whenText. $reason. $map. Please help.")
            }
            if(!silentIncident && meshPermissionsGranted(c)) runCatching {
                if(!mesh.running) mesh.start()
                if(mesh.connected.isNotEmpty()) { mesh.send(i); peerRecipients=mesh.connected.toSet() }
            }.onFailure { notice="Nearby rescue unavailable. SMS and calling are separate." }
            else if(!silentIncident && !meshPermissionsGranted(c)) notice="Nearby rescue needs permissions in Setup. SMS queue is independent."
            aidStep=0; page=if(manualIncident) "Home" else "First Aid"
            if(manualIncident && !silentIncident) {
                if(i.demo) callStatus="Training — would open 112 dialer in live mode."
                else open112()
            }
        }
    }
    // Automatically request a connection to discovered participating peers during a normal SOS.
    // Both devices still have to verify the matching code; never silently accept strangers.
    LaunchedEffect(active?.id,mesh.discovered.keys.toSet(),mesh.running,foreground) {
        if(active?.fresh()==true && !silentIncident && mesh.running && foreground) {
            for(id in mesh.discovered.keys.toList()) {
                if(id !in autoRequestedPeers && id !in mesh.connected && id !in mesh.pending) {
                    autoRequestedPeers=autoRequestedPeers+id
                    mesh.connect(id)
                }
            }
        }
    }
    // Submit one SOS to each newly connected set of mutually verified peers, with or without internet.
    LaunchedEffect(active?.id,mesh.connected.toSet(),mesh.running) {
        val i=active
        if(i!=null && !silentIncident && i.fresh() && mesh.running && mesh.connected.any { it !in peerRecipients }) {
            mesh.send(i); peerRecipients=peerRecipients+mesh.connected
        }
    }
    LaunchedEffect(active?.id) {
        if(active!=null) { delay(30 * 60 * 1000L); mesh.stop(); stopSignals() }
    }
    // One fresh-fix follow-up if the initial SMS had no recent GPS fix; never delay the first alert for GPS.
    LaunchedEffect(active?.id,location) {
        val i=active
        if(i!=null && !i.demo && !locationFollowup && freshFix(location) && i.fresh()) {
            locationFollowup=true
            val fix=location
            if(fix!=null) sms.send(incidentContacts,String.format(Locale.US,"GoldenMinute GPS update %s: https://maps.google.com/?q=%.5f,%.5f. Accuracy: %s.",i.id.take(8),fix.latitude,fix.longitude,if(fix.hasAccuracy()) "${fix.accuracy.toInt()}m" else "unknown"),kind="Location update")
        }
    }
    val currentIncoming=mesh.incoming.firstOrNull()
    LaunchedEffect(currentIncoming?.id) { if(!silentIncident) currentIncoming?.let { speech.speak(if(it.demo) "Training SOS received." else "A nearby GoldenMinute user requests help. Check the screen and contact emergency services if safe.") } }
    val steps=listOf(
        "Please help. If safe, approach the injured adult. Call one one two and follow the dispatcher. Tap their shoulder and ask if they can hear you. Check for normal breathing for no more than ten seconds.",
        "If the adult responds or is breathing normally, do not start CPR. Call emergency services. Avoid unnecessary movement after a possible spinal injury. Monitor breathing and follow the dispatcher.",
        "Call one one two and get an AED if available. If the adult is unresponsive and not breathing normally or only gasping, start chest compressions. Push in the center of the chest, about five to six centimeters deep, at one hundred to one hundred twenty per minute. Allow full recoil. If trained, give thirty compressions and two breaths; otherwise continue hands-only CPR. Follow the AED and dispatcher instructions until help takes over or normal breathing returns."
    )
    LaunchedEffect(page,aidStep,speech.ready,foreground,active?.id) { if(page=="First Aid" && foreground && speech.ready && !silentIncident) speech.speak((if(demo || active?.demo==true) "Training guidance. " else "")+steps[aidStep]) }
    LaunchedEffect(active?.id,aidStep,foreground,page,signals) { if(active!=null && !silentIncident && aidStep==0 && foreground && page=="First Aid" && signals) { while(true) { delay(30_000); if(!speech.speaking) speech.speak(if(active?.demo==true) "Training only. Please check the injured adult and read the screen." else "Help. A person may need medical assistance. Please check the screen and call one one two.") } } }
    Scaffold(containerColor=Navy, topBar={TopAppBar(title={Column{Text("GoldenMinute",fontSize=24.sp,fontWeight=FontWeight.Bold);Text("EVERY SECOND MATTERS",color=Teal,fontSize=11.sp,letterSpacing=1.sp)}},colors=TopAppBarDefaults.topAppBarColors(containerColor=Navy))},bottomBar={NavigationBar(containerColor=Slate){listOf("Home","Rescue","First Aid","Setup").forEach { name -> NavigationBarItem(selected=page==name,onClick={speech.stop();page=name},icon={Text(when(name){"Home"->"⌂";"Rescue"->"◎";"First Aid"->"+";else->"⚙"},fontSize=23.sp)},label={Text(name,fontSize=11.sp)},colors=NavigationBarItemDefaults.colors(selectedIconColor=Teal,selectedTextColor=Teal,indicatorColor=Green)) }}}) { padding ->
        Column(Modifier.fillMaxSize().padding(padding).verticalScroll(rememberScrollState()).padding(16.dp),verticalArrangement=Arrangement.spacedBy(12.dp)) {
            Text(if(demo) "TRAINING MODE — AUTO ALERTS SIMULATED" else "LIVE MODE • INDIA 112",color=if(demo)Teal else Red,fontSize=12.sp,fontWeight=FontWeight.Bold)
            if(active!=null) Panel(Green) { Text(if(active!!.demo) "TEST SOS ACTIVE" else "SOS ACTIVE",fontWeight=FontWeight.Bold,color=Teal);Text("Latest SMS: ${sms.status}",fontSize=13.sp); sms.results.forEach { (number,result) -> Text("$number: $result",fontSize=12.sp) }; if(callStatus.isNotBlank()) Text(callStatus,fontSize=13.sp);Text("Light: ${if(light)"on" else "off or unavailable"} • Vibration: ${if(vibration)"on" else "off or unavailable"}",fontSize=12.sp);Text(if(active!!.id in mesh.acknowledged) "Nearby peer acknowledged receipt" else "No nearby receipt confirmed",fontSize=12.sp);Row { TextButton(onClick={stopSignals()}){Text("Stop signals")};TextButton(onClick={endIncident()}){Text("End incident")} } }
            if(sms.pendingCount>0 || (active==null && sms.results.isNotEmpty() && page=="Home")) Panel(Green) {
                Text("Emergency SMS outbox",fontWeight=FontWeight.Bold,color=Teal)
                Text(sms.status,fontSize=13.sp)
                sms.results.forEach { (recipient,result) -> Text("$recipient: $result",fontSize=12.sp) }
                Text("Queued alerts retry when cellular SMS service becomes available (up to 24 hours). Ending the local SOS does not cancel waiting messages.",fontSize=12.sp,color=Muted)
                if(sms.pendingCount>0) OutlinedButton(onClick={confirmCancelQueue=true}){Text("Cancel waiting SMS")}
            }
            when(page) {
                "Home" -> {
                    Panel { Column(Modifier.fillMaxWidth(),horizontalAlignment=Alignment.CenterHorizontally,verticalArrangement=Arrangement.spacedBy(8.dp)) {
                        Text("Need emergency help?",fontSize=21.sp,fontWeight=FontWeight.Bold)
                        Box(Modifier.size(196.dp),contentAlignment=Alignment.Center) { Canvas(Modifier.fillMaxSize()){drawCircle(Red.copy(alpha=.07f));drawCircle(Red.copy(alpha=.4f),radius=size.minDimension*.46f,style=Stroke(2.dp.toPx()))};Button(onClick={trigger("Manual SOS — I need urgent help", manual=true)},enabled=active==null && countdown<0,modifier=Modifier.size(158.dp),shape=CircleShape){Column(horizontalAlignment=Alignment.CenterHorizontally){Text("SOS",fontSize=39.sp,fontWeight=FontWeight.Bold);Text("3 SECOND ALERT",fontSize=10.sp)}} }
                        Text("Alerts ${savedContacts.size} trusted contact(s) • opens 112 dialer",color=Muted,fontSize=12.sp)
                        if(savedContacts.isEmpty()) TextButton(onClick={page="Setup"}) { Text("Add emergency contacts") }
                    } }
                    Button(onClick={open112()},modifier=Modifier.fillMaxWidth().heightIn(min=52.dp)){Text("Call 112 — open real emergency dialer",fontWeight=FontWeight.Bold)}
                    OutlinedButton(onClick={trigger("Discreet SOS — I need urgent help",manual=true,silent=true)},enabled=active==null && countdown<0,modifier=Modifier.fillMaxWidth().heightIn(min=52.dp)){Text("Discreet SOS — contacts only")}
                    Text("Discreet mode: no flashlight, sound, vibration or automatic dialer. SMS only.",color=Muted,fontSize=12.sp)
                    Panel { Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Accident & fall monitoring",fontWeight=FontWeight.Bold);Text("Experimental • app must remain visible",color=Muted,fontSize=12.sp)};Switch(checked=armed,onCheckedChange={on->if(on && !demo && (savedContacts.isEmpty()||!allowed(c,Manifest.permission.SEND_SMS))) {notice="Save a trusted contact and grant SMS permission in Setup first.";page="Setup"} else {armed=on;if(on && meshPermissionsGranted(c) && !mesh.running)mesh.start()}})};OutlinedButton(onClick={trigger("Simulated fall or accident",true)},modifier=Modifier.fillMaxWidth(),enabled=active==null){Text("Simulate accident — test only")} }
                    Panel(Green) { Text("Nearby rescue",fontSize=20.sp,fontWeight=FontWeight.Bold,color=Teal);Text("${mesh.discovered.size} discovered • ${mesh.connected.size} verified connections",fontSize=13.sp);Text(mesh.status,fontSize=12.sp,color=Muted);Button(onClick={page="Rescue";startMesh()},modifier=Modifier.fillMaxWidth(),colors=ButtonDefaults.buttonColors(containerColor=Teal,contentColor=Navy)){Text("Find nearby responders")} }
                    Panel { Text("Live location",fontSize=20.sp,fontWeight=FontWeight.Bold);val tick=clock;Text(locationStatus,fontSize=12.sp,color=Muted);Text(locationText(location),fontSize=13.sp);if(tick>=0L) Text("GPS estimates are not exact.",fontSize=11.sp,color=Muted);OutlinedButton(onClick={permissionLauncher.launch(allPermissions)}){Text("Grant permissions")} }
                    OutlinedButton(onClick={aidStep=0;page="First Aid"},modifier=Modifier.fillMaxWidth()){Text("Voice CPR & accident assessment")}
                    if(signals) Text("Flashlight: ${if(light)"on" else "unavailable"} • Vibration: ${if(vibration)"on" else "unavailable"}",color=Teal,fontSize=12.sp)
                }
                "Rescue" -> {
                    Text("Nearby rescue",fontSize=30.sp,fontWeight=FontWeight.Bold)
                    Panel(Green) { Box(Modifier.fillMaxWidth().height(156.dp),contentAlignment=Alignment.Center){Canvas(Modifier.size(150.dp)){listOf(.2f,.34f,.47f).forEach{drawCircle(Teal.copy(alpha=.3f),radius=size.minDimension*it,style=Stroke(1.dp.toPx()))}};Column(horizontalAlignment=Alignment.CenterHorizontally){Text(mesh.connected.size.toString(),color=Teal,fontSize=44.sp,fontWeight=FontWeight.Bold);Text("VERIFIED PEERS",fontSize=10.sp)}};Text(mesh.status);Row{Button(onClick={startMesh()},enabled=!mesh.running){Text("Start")};TextButton(onClick={mesh.stop();peerRecipients=emptySet()}){Text("Stop")}};Text("Both phones must run GoldenMinute with Bluetooth and Wi-Fi on. Compare the code before accepting.",fontSize=12.sp,color=Muted) }
                    mesh.discovered.forEach { (id,name) -> Panel { Text(name,fontWeight=FontWeight.Bold);Text(if(id in mesh.connected)"Verified connection" else "Discovered",color=Muted);OutlinedButton(onClick={mesh.connect(id)},enabled=id !in mesh.connected && id !in mesh.pending){Text("Connect")} } }
                    if(active!=null && !silentIncident) OutlinedButton(onClick={active?.let{mesh.send(it)}},enabled=mesh.connected.isNotEmpty(),modifier=Modifier.fillMaxWidth()){Text("Retry SOS to verified peers")}
                    mesh.incoming.forEach { incident -> Panel { Text(if(incident.demo)"TEST SOS RECEIVED" else "NEARBY SOS RECEIVED",color=Teal,fontWeight=FontWeight.Bold);Text(incident.description);Text(incident.location,fontSize=13.sp);if(!incident.demo) Button(onClick={open112()}){Text("Open 112 dialer")};OutlinedButton(onClick={if(incident.demo || !demo)mesh.send(incident) else notice="Disable training mode to forward a real alert."},enabled=mesh.connected.isNotEmpty()){Text("Forward to verified peers")} } }
                }
                "First Aid" -> {
                    Text("Voice first aid",fontSize=30.sp,fontWeight=FontWeight.Bold)
                    Panel(Green) { Text(if(aidStep==0)"Check the injured adult" else if(aidStep==1)"Monitor breathing" else "Adult CPR guidance",fontSize=21.sp,fontWeight=FontWeight.Bold);Text(steps[aidStep],fontSize=16.sp);Text(speech.status,color=Muted,fontSize=12.sp);Row{OutlinedButton(onClick={speech.speak(steps[aidStep])}){Text("Repeat voice")};TextButton(onClick={speech.stop()}){Text("Stop voice")}} }
                    Button(onClick={open112()},modifier=Modifier.fillMaxWidth()){Text("Open 112 emergency dialer")}
                    if(aidStep==0) { Text("Is the adult unresponsive AND not breathing normally (or only gasping)?",fontWeight=FontWeight.Bold);Button(onClick={aidStep=2},modifier=Modifier.fillMaxWidth()){Text("Yes — CPR guidance")};OutlinedButton(onClick={aidStep=1},modifier=Modifier.fillMaxWidth()){Text("No — monitor and follow dispatcher")} } else OutlinedButton(onClick={aidStep=0},modifier=Modifier.fillMaxWidth()){Text("Return to assessment")}
                    Text("The phone cannot measure consciousness or breathing. If unsure, follow the emergency dispatcher. Adult guidance only.",color=Muted,fontSize=12.sp)
                }
                else -> {
                    Text("Emergency setup",fontSize=28.sp,fontWeight=FontWeight.Bold)
                    Panel {
                        Text("Emergency contacts (${savedContacts.size}/10)",fontSize=20.sp,fontWeight=FontWeight.Bold)
                        Text("Each saved number receives the SOS separately. Use trusted, consenting contacts.",color=Muted,fontSize=13.sp)
                        savedContacts.forEach { number ->
                            Row(Modifier.fillMaxWidth(),verticalAlignment=Alignment.CenterVertically) {
                                Text(number,Modifier.weight(1f),fontWeight=FontWeight.Medium)
                                TextButton(onClick={saveContacts(savedContacts.filterNot { it==number })},enabled=active==null && countdown<0){Text("Remove")}
                            }
                        }
                        OutlinedTextField(value=contact,onValueChange={contact=it},label={Text("Phone number (e.g. +91…)")},singleLine=true,keyboardOptions=KeyboardOptions(keyboardType=KeyboardType.Phone),modifier=Modifier.fillMaxWidth())
                        Button(onClick={
                            val p=contact.trim().replace(Regex("[ ()-]"), "")
                            when {
                                !validPhone(p) -> notice="Enter a valid phone number including country code if needed."
                                p in savedContacts -> notice="This number is already saved."
                                savedContacts.size>=10 -> notice="Maximum 10 contacts."
                                else -> { saveContacts(savedContacts+p); contact="" }
                            }
                        },enabled=active==null && countdown<0 && savedContacts.size<10,modifier=Modifier.fillMaxWidth()){Text("+ Add emergency contact")}
                        Text("Automatic SMS requires SMS permission and cellular service. Network failures are queued for up to 24 hours. Delivery is not guaranteed.",fontSize=12.sp,color=Muted)
                    }
                    Panel { Button(onClick={permissionLauncher.launch(allPermissions)},modifier=Modifier.fillMaxWidth()){Text("Grant emergency permissions")};val epoch=permissionEpoch;Text("SMS: ${if(allowed(c,Manifest.permission.SEND_SMS))"allowed" else "not allowed"}\nPrecise location: ${if(allowed(c,Manifest.permission.ACCESS_FINE_LOCATION))"allowed" else "not allowed"}\nNearby: ${if(meshPermissionsGranted(c))"allowed" else "not allowed"}\nCamera: ${if(allowed(c,Manifest.permission.CAMERA))"allowed" else "not allowed"}",fontSize=13.sp);if(epoch>=0)Text("Turn on Bluetooth, Wi-Fi and Location before monitoring.",fontSize=12.sp,color=Muted) }
                    Panel {
                        Text("SMS readiness test", fontSize=20.sp, fontWeight=FontWeight.Bold)
                        Text("Send a real, clearly labelled test message to the first saved contact. Ask for consent first. No emergency call or alarm is triggered. This test works even in Training Mode.", color=Muted, fontSize=13.sp)
                        OutlinedButton(onClick={smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)}, modifier=Modifier.fillMaxWidth()) { Text("Allow SMS permission") }
                        Button(onClick={
                            when {
                                savedContacts.isEmpty() -> notice="Add at least one trusted contact first."
                                !allowed(c,Manifest.permission.SEND_SMS) -> smsPermissionLauncher.launch(Manifest.permission.SEND_SMS)
                                else -> sms.send(listOf(savedContacts.first()), "GoldenMinute TEST ONLY - no emergency. Please confirm receipt.",kind="Test",retry=false)
                            }
                        }, enabled=active==null && countdown<0, modifier=Modifier.fillMaxWidth()) { Text("Send real test SMS to first contact") }
                        Text(sms.status, fontSize=13.sp)
                        sms.results.forEach { (number,result) -> Text("$number: $result",fontSize=12.sp) }
                        Text("If using two SIM cards, select a working default SMS SIM in your phone settings. Mobile data is not required, but cellular SMS service is.", color=Muted,fontSize=12.sp)
                    }
                    Panel { Row(verticalAlignment=Alignment.CenterVertically){Column(Modifier.weight(1f)){Text("Training mode",fontWeight=FontWeight.Bold);Text("Auto SOS simulated • explicit 112 button still opens real dialer",fontSize=12.sp,color=Muted)};Switch(checked=demo,enabled=countdown<0 && active==null,onCheckedChange={demo=it;prefs.edit().putBoolean("training_mode",it).apply();armed=false;stopSignals()})};Text("When disabled, auto SOS sends SMS to all saved contacts after 3 seconds. Manual SOS opens the emergency dialer. Motion detection can misfire. Use consenting contacts.",color=Muted,fontSize=12.sp) }
                }
            }
        }
    }
    if(countdown>=0) AlertDialog(onDismissRequest={},title={Text(if(pendingIsDemo)"Training alert" else "Possible emergency")},text={Column(horizontalAlignment=Alignment.CenterHorizontally){Text(cause);Text(countdown.coerceAtLeast(0).toString(),fontSize=64.sp,color=Red,fontWeight=FontWeight.Bold);Text(if(silentIncident) "Discreet alert to trusted contacts only. Cancel if safe." else if(manualIncident) "Alerts contacts and opens 112 dialer. Cancel if safe." else "Are you safe? Cancel now if you do not need help.")}},confirmButton={Button(onClick={countdown=0}){Text("Need help")}},dismissButton={TextButton(onClick={cancel()}){Text("I am safe — cancel")}})
    if(countdown<0) mesh.pending.entries.firstOrNull()?.let { (id,code)->AlertDialog(onDismissRequest={mesh.reject(id)},title={Text("Verify nearby responder")},text={Text("Compare code $code on both phones. Accept only a trusted connection.")},confirmButton={Button(onClick={mesh.accept(id)}){Text("Codes match")}},dismissButton={TextButton(onClick={mesh.reject(id)}){Text("Reject")}}) }
    if(confirmCancelQueue) AlertDialog(onDismissRequest={confirmCancelQueue=false},title={Text("Cancel waiting SMS?")},text={Text("Unsent queued alerts will not be retried. Messages already submitted to Android cannot be recalled.")},confirmButton={Button(onClick={sms.cancelWaiting();confirmCancelQueue=false}){Text("Cancel waiting alerts")}},dismissButton={TextButton(onClick={confirmCancelQueue=false}){Text("Keep retrying")}})
    if(notice.isNotBlank()) AlertDialog(onDismissRequest={notice=""},title={Text("GoldenMinute")},text={Text(notice)},confirmButton={TextButton(onClick={notice=""}){Text("OK")}})
}

class EmergencySpeech(context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private var engine: TextToSpeech? = null
    private var closed = false
    private var utterance = ""
    var ready by mutableStateOf(false)
        private set
    var speaking by mutableStateOf(false)
        private set
    var error by mutableStateOf("")
        private set
    val status: String get() = if (error.isNotBlank()) error else if (ready) "Offline voice ready" else "Preparing offline voice..."
    init {
        try {
            engine = TextToSpeech(context) { result ->
                main.post {
                    if (!closed) {
                        val t = engine
                        if (result == TextToSpeech.SUCCESS && t != null) {
                            try {
                                val voices = t.voices.orEmpty().filter { !it.isNetworkConnectionRequired && it.locale.language in setOf("en", "te", "hi") && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
                                val voice = voices.firstOrNull { it.locale.language == "en" && it.locale.country == "IN" } ?: voices.firstOrNull { it.locale.language == "en" } ?: voices.firstOrNull()
                                if (voice != null && t.setVoice(voice) == TextToSpeech.SUCCESS) {
                                    t.setSpeechRate(0.92f)
                                    t.setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY).setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build())
                                    t.setOnUtteranceProgressListener(object : android.speech.tts.UtteranceProgressListener() {
                                        override fun onStart(utteranceId: String?) { main.post { if (!closed && utteranceId == utterance) speaking = true } }
                                        override fun onDone(utteranceId: String?) { main.post { if (!closed && utteranceId == utterance) speaking = false } }
                                        override fun onError(utteranceId: String?) { main.post { if (!closed && utteranceId == utterance) { speaking = false; error = "Voice playback failed. Read the instructions on screen." } } }
                                    })
                                    ready = true
                                } else error = "Install an offline English, Telugu or Hindi voice in Android text-to-speech settings. Written guidance is available."
                            } catch (_: Exception) { error = "Offline voice unavailable. Read the written instructions." }
                        } else error = "Text-to-speech unavailable. Read the written instructions."
                    }
                }
            }
        } catch (_: Exception) { error = "Text-to-speech unavailable." }
    }
    fun speakLocalized(text: String, language: String) {
        val t = engine ?: return
        val voices = runCatching { t.voices.orEmpty() }.getOrDefault(emptySet())
        val voice = voices.firstOrNull { it.locale.language == language && !it.isNetworkConnectionRequired && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) }
        if (voice == null || t.setVoice(voice) != TextToSpeech.SUCCESS) { stop(); error = "Offline voice for this language unavailable. Install it in Android TTS settings."; return }
        speak(text, preserveVoice = true)
    }
    fun speak(text: String, preserveVoice: Boolean = false) {
        if (!preserveVoice) {
            val t = engine ?: return
            val v = runCatching { t.voices.orEmpty().firstOrNull { it.locale.language == "en" && !it.isNetworkConnectionRequired && !it.features.orEmpty().contains(TextToSpeech.Engine.KEY_FEATURE_NOT_INSTALLED) } }.getOrNull()
            if (v == null || t.setVoice(v) != TextToSpeech.SUCCESS) { stop(); error = "Offline English voice unavailable."; return }
        }
        if (!ready || closed) return
        utterance = UUID.randomUUID().toString()
        error = ""
        speaking = true
        if (engine?.speak(text, TextToSpeech.QUEUE_FLUSH, null, utterance) != TextToSpeech.SUCCESS) {
            speaking = false
            error = "Could not play voice. Read the instructions on screen."
        }
    }
    fun speakHelp() = speak("Help! A person nearby may need emergency medical assistance. Please come if it is safe, and call one one two. Help! Please call emergency services.")
    fun stop() { utterance = ""; engine?.stop(); speaking = false }
    fun close() { closed = true; stop(); engine?.shutdown(); engine = null }
}
