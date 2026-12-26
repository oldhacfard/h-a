package com.mono.javalauncher

import android.app.ActivityManager
import android.app.Application
import android.content.Context
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID
import kotlin.math.roundToInt

// ==========================================
// 1. ACTIVITY ENTRY POINT
// ==========================================
class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        setContent {
            MonoLauncherTheme {
                val vm: LauncherViewModel = viewModel()
                LauncherRoot(vm)
            }
        }
    }
}

// ==========================================
// 2. MONOCHROME OLED THEME
// ==========================================
object MonoColors {
    val PureBlack = Color(0xFF000000)
    val SurfaceElevated = Color(0xFF0E0E0E)
    val SurfaceCard = Color(0xFF161616)
    val BorderSubtle = Color(0xFF262626)
    val TextPrimary = Color(0xFFFFFFFF)
    val TextSecondary = Color(0xFF9A9A9A)
    val AccentWhite = Color(0xFFFFFFFF)
}

@Composable
fun MonoLauncherTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = darkColorScheme(
            primary = MonoColors.AccentWhite,
            onPrimary = MonoColors.PureBlack,
            background = MonoColors.PureBlack,
            onBackground = MonoColors.TextPrimary,
            surface = MonoColors.SurfaceElevated,
            onSurface = MonoColors.TextPrimary,
            surfaceVariant = MonoColors.SurfaceCard,
            onSurfaceVariant = MonoColors.TextSecondary,
            outline = MonoColors.BorderSubtle
        ),
        content = content
    )
}

// ==========================================
// 3. DATA MODELS & ENUMS
// ==========================================
data class OfflineAccount(
    val username: String,
    val uuid: String
) {
    companion object {
        fun create(username: String): OfflineAccount {
            // Exact Minecraft Java offline UUID v3 formula
            val uuid = UUID.nameUUIDFromBytes("OfflinePlayer:$username".toByteArray(Charsets.UTF_8)).toString()
            return OfflineAccount(username, uuid)
        }
    }
}

enum class RendererBackend(val id: String, val title: String, val desc: String, val soName: String) {
    MOBILE_GLUES("mobileglues", "MobileGlues", "OpenGL 4.x translation (Adreno & Mali)", "libmobileglues.so"),
    NG_GL4ES("gl4es", "NG-GL4ES", "Lightweight & fast GL 2.1/3.x wrapper", "libgl4es_114.so"),
    ZINK("zink", "Mesa Zink", "Vulkan-backed GL (Best for mods/shaders)", "libOSMesa_zink.so")
}

enum class PerformanceProfile(val title: String, val jvmFlags: String) {
    BATTERY("Battery", "-XX:+UseSerialGC -XX:MaxGCPauseMillis=100"),
    BALANCED("Balanced", "-XX:+UseG1GC -XX:+UnlockExperimentalVMOptions -XX:G1NewSizePercent=20"),
    ULTRA_FPS("Ultra FPS", "-XX:+UseG1GC -XX:+ParallelRefProcEnabled -XX:MaxGCPauseMillis=35 -XX:+AlwaysPreTouch")
}

data class McVersion(val id: String, val type: String, val url: String)

data class LauncherUiState(
    val accounts: List<OfflineAccount> = listOf(OfflineAccount.create("Steve")),
    val activeAccount: OfflineAccount = OfflineAccount.create("Steve"),
    val selectedVersion: String = "1.21.4",
    val versions: List<McVersion> = emptyList(),
    val showSnapshots: Boolean = false,
    val ramMb: Int = 2048,
    val maxSystemRamMb: Int = 4096,
    val resolutionScale: Float = 0.75f,
    val renderer: RendererBackend = RendererBackend.MOBILE_GLUES,
    val perfProfile: PerformanceProfile = PerformanceProfile.ULTRA_FPS,
    val customJvmArgs: String = "-Djava.awt.headless=false",
    val sustainPerformanceMode: Boolean = true,
    val isLaunching: Boolean = false,
    val launchProgress: Float = 0f,
    val launchStatus: String = "Ready",
    val consoleLogs: List<String> = emptyList(),
    val showLaunchConsole: Boolean = false
)

// ==========================================
// 4. VIEWMODEL & PERSISTENCE
// ==========================================
class LauncherViewModel(app: Application) : AndroidViewModel(app) {

    private val prefs = app.getSharedPreferences("mono_launcher_prefs", Context.MODE_PRIVATE)
    private val _state = MutableStateFlow(LauncherUiState())
    val state: StateFlow<LauncherUiState> = _state.asStateFlow()

    init {
        detectSystemRam()
        loadSavedSettingsAndAccounts()
        fetchMojangVersions()
    }

    private fun detectSystemRam() {
        val am = getApplication<Application>().getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val info = ActivityManager.MemoryInfo()
        am.getMemoryInfo(info)
        val totalMb = (info.totalMem / (1024 * 1024)).toInt()
        val safeMax = (totalMb * 0.65f).toInt().coerceAtLeast(1024)
        _state.update {
            it.copy(maxSystemRamMb = safeMax, ramMb = (safeMax / 2).coerceIn(1024, 4096))
        }
    }

    private fun loadSavedSettingsAndAccounts() {
        val savedAccountsJson = prefs.getString("offline_accounts", null)
        val loadedAccounts = mutableListOf<OfflineAccount>()
        if (!savedAccountsJson.isNullOrBlank()) {
            try {
                val arr = JSONArray(savedAccountsJson)
                for (i in 0 until arr.length()) {
                    val obj = arr.getJSONObject(i)
                    loadedAccounts.add(OfflineAccount(obj.getString("name"), obj.getString("uuid")))
                }
            } catch (_: Exception) {}
        }
        if (loadedAccounts.isEmpty()) {
            loadedAccounts.add(OfflineAccount.create("Player"))
        }

        val activeName = prefs.getString("active_account", loadedAccounts.first().username)
        val activeAcc = loadedAccounts.find { it.username == activeName } ?: loadedAccounts.first()
        val savedVer = prefs.getString("selected_version", "1.21.4") ?: "1.21.4"
        val savedRam = prefs.getInt("ram_mb", _state.value.ramMb).coerceIn(512, _state.value.maxSystemRamMb)
        val savedScale = prefs.getFloat("res_scale", 0.75f)
        val savedRendererId = prefs.getString("renderer", RendererBackend.MOBILE_GLUES.id)
        val savedProfileName = prefs.getString("perf_profile", PerformanceProfile.ULTRA_FPS.name)
        val savedCustomArgs = prefs.getString("jvm_args", "-Djava.awt.headless=false") ?: ""
        val savedSustain = prefs.getBoolean("sustain_mode", true)

        _state.update {
            it.copy(
                accounts = loadedAccounts,
                activeAccount = activeAcc,
                selectedVersion = savedVer,
                ramMb = savedRam,
                resolutionScale = savedScale,
                renderer = RendererBackend.entries.find { r -> r.id == savedRendererId } ?: RendererBackend.MOBILE_GLUES,
                perfProfile = PerformanceProfile.entries.find { p -> p.name == savedProfileName } ?: PerformanceProfile.ULTRA_FPS,
                customJvmArgs = savedCustomArgs,
                sustainPerformanceMode = savedSustain
            )
        }
    }

    private fun saveAccounts() {
        val arr = JSONArray()
        _state.value.accounts.forEach { acc ->
            arr.put(JSONObject().apply {
                put("name", acc.username)
                put("uuid", acc.uuid)
            })
        }
        prefs.edit()
            .putString("offline_accounts", arr.toString())
            .putString("active_account", _state.value.activeAccount.username)
            .apply()
    }

    fun addOfflineAccount(rawName: String): String? {
        val name = rawName.trim()
        if (!name.matches(Regex("^[a-zA-Z0-9_]{3,16}$"))) {
            return "Username must be 3-16 characters (letters, numbers, _)"
        }
        if (_state.value.accounts.any { it.username.equals(name, ignoreCase = true) }) {
            return "Account '$name' already exists"
        }
        val newAcc = OfflineAccount.create(name)
        _state.update {
            it.copy(accounts = it.accounts + newAcc, activeAccount = newAcc)
        }
        saveAccounts()
        return null
    }

    fun selectAccount(account: OfflineAccount) {
        _state.update { it.copy(activeAccount = account) }
        saveAccounts()
    }

    fun deleteAccount(account: OfflineAccount) {
        val remaining = _state.value.accounts.filterNot { it.username == account.username }
        if (remaining.isEmpty()) return // Keep at least 1 account
        val nextActive = if (_state.value.activeAccount == account) remaining.first() else _state.value.activeAccount
        _state.update { it.copy(accounts = remaining, activeAccount = nextActive) }
        saveAccounts()
    }

    fun fetchMojangVersions() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val conn = URL("https://piston-meta.mojang.com/mc/game/version_manifest_v2.json")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 6000
                val raw = conn.inputStream.bufferedReader().readText()
                val arr = JSONObject(raw).getJSONArray("versions")
                val list = buildList {
                    for (i in 0 until arr.length()) {
                        val o = arr.getJSONObject(i)
                        add(McVersion(o.getString("id"), o.getString("type"), o.getString("url")))
                    }
                }
                _state.update { it.copy(versions = list) }
            } catch (_: Exception) {
                _state.update {
                    it.copy(
                        versions = listOf(
                            McVersion("1.21.4", "release", ""),
                            McVersion("1.20.4", "release", ""),
                            McVersion("1.19.4", "release", ""),
                            McVersion("1.16.5", "release", ""),
                            McVersion("1.12.2", "release", ""),
                            McVersion("1.8.9", "release", "")
                        )
                    )
                }
            }
        }
    }

    fun selectVersion(id: String) {
        _state.update { it.copy(selectedVersion = id) }
        prefs.edit().putString("selected_version", id).apply()
    }

    fun setRam(mb: Int) {
        _state.update { it.copy(ramMb = mb) }
        prefs.edit().putInt("ram_mb", mb).apply()
    }

    fun setResolutionScale(scale: Float) {
        _state.update { it.copy(resolutionScale = scale) }
        prefs.edit().putFloat("res_scale", scale).apply()
    }

    fun setRenderer(r: RendererBackend) {
        _state.update { it.copy(renderer = r) }
        prefs.edit().putString("renderer", r.id).apply()
    }

    fun setPerfProfile(p: PerformanceProfile) {
        _state.update { it.copy(perfProfile = p) }
        prefs.edit().putString("perf_profile", p.name).apply()
    }

    fun setShowSnapshots(show: Boolean) = _state.update { it.copy(showSnapshots = show) }

    fun setSustainMode(enabled: Boolean) {
        _state.update { it.copy(sustainPerformanceMode = enabled) }
        prefs.edit().putBoolean("sustain_mode", enabled).apply()
    }

    fun setCustomJvmArgs(args: String) {
        _state.update { it.copy(customJvmArgs = args) }
        prefs.edit().putString("jvm_args", args).apply()
    }

    fun dismissConsole() = _state.update { it.copy(showLaunchConsole = false) }

    fun launchGame() {
        if (_state.value.isLaunching) return
        viewModelScope.launch {
            val s = _state.value
            val logs = mutableListOf<String>()
            fun log(msg: String) { logs.add(msg) }

            _state.update { it.copy(isLaunching = true, launchProgress = 0.1f, launchStatus = "Authenticating offline profile...") }
            log("[AUTH] Offline Account: ${s.activeAccount.username}")
            log("[AUTH] Offline UUID v3: ${s.activeAccount.uuid}")
            delay(300)

            _state.update { it.copy(launchProgress = 0.4f, launchStatus = "Building JVM args...") }
            val jvmCommand = buildString {
                append("-Xms512M -Xmx${s.ramMb}M ")
                append("${s.perfProfile.jvmFlags} ")
                append("-Dorg.lwjgl.opengl.libname=${s.renderer.soName} ")
                append("${s.customJvmArgs} ")
                append("net.minecraft.client.main.Main ")
                append("--username ${s.activeAccount.username} ")
                append("--uuid ${s.activeAccount.uuid} ")
                append("--accessToken 0 --userType legacy ")
                append("--version ${s.selectedVersion}")
            }
            log("[JVM] Renderer: ${s.renderer.title} (${s.renderer.soName})")
            log("[JVM] Scale: ${(s.resolutionScale * 100).roundToInt()}% | Sustain: ${s.sustainPerformanceMode}")
            log("[CMD] $jvmCommand")
            delay(350)

            _state.update { it.copy(launchProgress = 0.75f, launchStatus = "Checking ARM64 OpenJDK runtime...") }
            val jreLib = File(getApplication<Application>().filesDir, "runtimes/jre21/lib/libjli.so")
            delay(350)

            if (jreLib.exists()) {
                log("[RUNTIME] Found libjli.so at ${jreLib.absolutePath}")
                log("[RUNTIME] Ready to invoke JNI JLI_Launch().")
            } else {
                log("[INFO] Native OpenJDK not installed yet at:")
                log("       ${jreLib.absolutePath}")
                log("[NEXT] Place Pojav ARM64 JRE + ${s.renderer.soName} to boot 3D canvas.")
            }

            _state.update {
                it.copy(
                    isLaunching = false,
                    launchProgress = 0f,
                    launchStatus = "Ready",
                    consoleLogs = logs,
                    showLaunchConsole = true
                )
            }
        }
    }
}

// ==========================================
// 5. UI SCREENS & SMOOTH ANIMATIONS
// ==========================================
enum class NavTab(val label: String, val icon: ImageVector) {
    PLAY("Play", Icons.Rounded.PlayArrow),
    SETTINGS("Settings", Icons.Rounded.Settings)
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun LauncherRoot(vm: LauncherViewModel) {
    val state by vm.state.collectAsState()
    var activeTab by remember { mutableStateOf(NavTab.PLAY) }
    var showVersionPicker by remember { mutableStateOf(false) }
    var showAccountSheet by remember { mutableStateOf(false) }

    Scaffold(
        containerColor = MonoColors.PureBlack,
        bottomBar = { MonoBottomNav(activeTab = activeTab, onSelect = { activeTab = it }) }
    ) { padding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
        ) {
            AnimatedContent(
                targetState = activeTab,
                transitionSpec = {
                    (fadeIn(tween(240)) + slideInVertically(
                        animationSpec = spring(stiffness = Spring.StiffnessMediumLow),
                        initialOffsetY = { it / 16 }
                    )) togetherWith fadeOut(tween(150))
                },
                label = "tabTransition"
            ) { tab ->
                when (tab) {
                    NavTab.PLAY -> PlayScreen(
                        state = state,
                        onOpenAccounts = { showAccountSheet = true },
                        onOpenVersionPicker = { showVersionPicker = true },
                        onLaunch = { vm.launchGame() }
                    )
                    NavTab.SETTINGS -> SettingsScreen(state = state, vm = vm)
                }
            }
        }
    }

    if (showVersionPicker) {
        ModalBottomSheet(
            onDismissRequest = { showVersionPicker = false },
            containerColor = MonoColors.SurfaceElevated,
            contentColor = MonoColors.TextPrimary
        ) {
            VersionPickerSheet(
                state = state,
                onToggleSnapshots = vm::setShowSnapshots,
                onSelect = {
                    vm.selectVersion(it)
                    showVersionPicker = false
                }
            )
        }
    }

    if (showAccountSheet) {
        ModalBottomSheet(
            onDismissRequest = { showAccountSheet = false },
            containerColor = MonoColors.SurfaceElevated,
            contentColor = MonoColors.TextPrimary
        ) {
            OfflineAccountSheet(
                state = state,
                onSelectAccount = {
                    vm.selectAccount(it)
                    showAccountSheet = false
                },
                onAddAccount = vm::addOfflineAccount,
                onDeleteAccount = vm::deleteAccount
            )
        }
    }

    if (state.showLaunchConsole) {
        AlertDialog(
            onDismissRequest = vm::dismissConsole,
            containerColor = MonoColors.SurfaceElevated,
            titleContentColor = Color.White,
            textContentColor = MonoColors.TextSecondary,
            title = { Text("LAUNCH OUTPUT", fontWeight = FontWeight.Black, letterSpacing = 1.2.sp, fontSize = 16.sp) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(MonoColors.PureBlack)
                        .border(1.dp, MonoColors.BorderSubtle, RoundedCornerShape(12.dp))
                        .padding(12.dp)
                        .verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    state.consoleLogs.forEach { line ->
                        Text(line, fontFamily = FontFamily.Monospace, fontSize = 11.sp, color = Color.White)
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = vm::dismissConsole) {
                    Text("CLOSE", color = Color.White, fontWeight = FontWeight.Bold)
                }
            }
        )
    }
}

@Composable
private fun PlayScreen(
    state: LauncherUiState,
    onOpenAccounts: () -> Unit,
    onOpenVersionPicker: () -> Unit,
    onLaunch: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxSize()
            .padding(24.dp),
        verticalArrangement = Arrangement.SpaceBetween
    ) {
        // Header + Offline Account Chip
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column {
                Text("MONO // JAVA", color = MonoColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Black, letterSpacing = 2.sp)
                Text("OFFLINE & ARM64 READY", color = MonoColors.TextSecondary, fontSize = 11.sp, letterSpacing = 1.5.sp)
            }
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(MonoColors.SurfaceCard)
                    .border(1.dp, MonoColors.BorderSubtle, CircleShape)
                    .clickable { onOpenAccounts() }
                    .padding(horizontal = 14.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(Icons.Rounded.Person, contentDescription = null, tint = Color.White, modifier = Modifier.size(16.dp))
                Text(
                    state.activeAccount.username,
                    color = MonoColors.TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = null, tint = MonoColors.TextSecondary, modifier = Modifier.size(16.dp))
            }
        }

        // Active Profile Card
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(24.dp))
                .background(MonoColors.SurfaceElevated)
                .border(1.dp, MonoColors.BorderSubtle, RoundedCornerShape(24.dp))
                .padding(22.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text("ACTIVE PROFILE", color = MonoColors.TextSecondary, fontSize = 11.sp, letterSpacing = 1.5.sp)
                Text("OFFLINE MODE", color = Color.White, fontSize = 10.sp, fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text("Minecraft ${state.selectedVersion}", color = MonoColors.TextPrimary, fontSize = 24.sp, fontWeight = FontWeight.Bold)
                    Text(
                        "${state.renderer.title} • ${state.ramMb} MB RAM • ${(state.resolutionScale * 100).roundToInt()}% Res",
                        color = MonoColors.TextSecondary,
                        fontSize = 13.sp
                    )
                }

                IconButton(
                    onClick = onOpenVersionPicker,
                    modifier = Modifier
                        .clip(CircleShape)
                        .background(MonoColors.SurfaceCard)
                        .border(1.dp, MonoColors.BorderSubtle, CircleShape)
                ) {
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Change Version", tint = Color.White)
                }
            }

            HorizontalDivider(color = MonoColors.BorderSubtle)

            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                MetricPill("ACCOUNT", state.activeAccount.username)
                MetricPill("GC PROFILE", state.perfProfile.title)
                MetricPill("SCALE", "${(state.resolutionScale * 100).roundToInt()}%")
            }
        }

        // Morphing Spring Launch Button
        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
            AnimatedVisibility(visible = state.isLaunching) {
                Text(state.launchStatus, color = MonoColors.TextSecondary, fontSize = 12.sp, fontFamily = FontFamily.Monospace)
            }

            val interactionSource = remember { MutableInteractionSource() }
            val pressed by interactionSource.collectIsPressedAsState()
            val scale by animateFloatAsState(
                targetValue = if (pressed) 0.96f else 1f,
                animationSpec = spring(dampingRatio = Spring.DampingRatioMediumBouncy),
                label = "btnScale"
            )

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(62.dp)
                    .scale(scale)
                    .clip(RoundedCornerShape(20.dp))
                    .background(if (state.isLaunching) MonoColors.SurfaceCard else MonoColors.AccentWhite)
                    .border(1.dp, MonoColors.AccentWhite, RoundedCornerShape(20.dp))
                    .clickable(interactionSource = interactionSource, indication = null) { onLaunch() },
                contentAlignment = Alignment.Center
            ) {
                if (state.isLaunching) {
                    val animProg by animateFloatAsState(state.launchProgress, tween(300), label = "prog")
                    Box(
                        modifier = Modifier
                            .fillMaxHeight()
                            .fillMaxWidth(animProg)
                            .align(Alignment.CenterStart)
                            .background(MonoColors.AccentWhite.copy(alpha = 0.18f))
                    )
                    Text("PREPARING...", color = MonoColors.TextPrimary, fontWeight = FontWeight.Bold, letterSpacing = 2.sp)
                } else {
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        Icon(Icons.Rounded.PlayArrow, contentDescription = null, tint = MonoColors.PureBlack)
                        Text("PLAY OFFLINE", color = MonoColors.PureBlack, fontWeight = FontWeight.Black, letterSpacing = 1.8.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineAccountSheet(
    state: LauncherUiState,
    onSelectAccount: (OfflineAccount) -> Unit,
    onAddAccount: (String) -> String?,
    onDeleteAccount: (OfflineAccount) -> Unit
) {
    var usernameInput by remember { mutableStateOf("") }
    var errorMsg by remember { mutableStateOf<String?>(null) }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text("OFFLINE ACCOUNTS", fontWeight = FontWeight.Black, letterSpacing = 1.4.sp, fontSize = 16.sp)

        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                value = usernameInput,
                onValueChange = {
                    usernameInput = it
                    errorMsg = null
                },
                placeholder = { Text("Enter username (3-16 chars)") },
                singleLine = true,
                modifier = Modifier.weight(1f),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedBorderColor = Color.White,
                    unfocusedBorderColor = MonoColors.BorderSubtle,
                    focusedTextColor = Color.White,
                    unfocusedTextColor = Color.White
                )
            )
            Button(
                onClick = {
                    val err = onAddAccount(usernameInput)
                    if (err != null) errorMsg = err else usernameInput = ""
                },
                colors = ButtonDefaults.buttonColors(containerColor = Color.White, contentColor = Color.Black),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.height(54.dp)
            ) {
                Icon(Icons.Rounded.Add, contentDescription = "Add")
            }
        }

        if (errorMsg != null) {
            Text(errorMsg!!, color = Color(0xFFFF6B6B), fontSize = 12.sp)
        }

        LazyColumn(modifier = Modifier.heightIn(max = 300.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(state.accounts, key = { it.username }) { acc ->
                val isSelected = acc.username == state.activeAccount.username
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(14.dp))
                        .background(if (isSelected) Color.White else MonoColors.SurfaceCard)
                        .clickable { onSelectAccount(acc) }
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(acc.username, color = if (isSelected) Color.Black else Color.White, fontWeight = FontWeight.Bold)
                        Text(
                            "UUID: ${acc.uuid.take(18)}...",
                            color = if (isSelected) Color.Black.copy(0.6f) else MonoColors.TextSecondary,
                            fontSize = 11.sp,
                            fontFamily = FontFamily.Monospace
                        )
                    }
                    if (state.accounts.size > 1) {
                        IconButton(onClick = { onDeleteAccount(acc) }) {
                            Icon(
                                Icons.Rounded.Delete,
                                contentDescription = "Remove",
                                tint = if (isSelected) Color.Black else MonoColors.TextSecondary
                            )
                        }
                    } else if (isSelected) {
                        Icon(Icons.Rounded.Check, contentDescription = null, tint = Color.Black)
                    }
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun SettingsScreen(state: LauncherUiState, vm: LauncherViewModel) {
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = PaddingValues(24.dp),
        verticalArrangement = Arrangement.spacedBy(18.dp)
    ) {
        item {
            Text("OPTIMIZATION", color = MonoColors.TextPrimary, fontSize = 22.sp, fontWeight = FontWeight.Black, letterSpacing = 1.5.sp)
            Text("Configure graphics translation & JVM allocation", color = MonoColors.TextSecondary, fontSize = 13.sp)
        }

        item {
            MonoSectionCard("GRAPHICS RENDERER") {
                RendererBackend.entries.forEach { backend ->
                    val selected = state.renderer == backend
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .clip(RoundedCornerShape(14.dp))
                            .background(if (selected) MonoColors.AccentWhite else MonoColors.SurfaceCard)
                            .clickable { vm.setRenderer(backend) }
                            .padding(14.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(backend.title, color = if (selected) MonoColors.PureBlack else MonoColors.TextPrimary, fontWeight = FontWeight.Bold)
                            Text(
                                backend.desc,
                                color = if (selected) MonoColors.PureBlack.copy(alpha = 0.7f) else MonoColors.TextSecondary,
                                fontSize = 12.sp
                            )
                        }
                        if (selected) Icon(Icons.Rounded.Check, contentDescription = null, tint = MonoColors.PureBlack)
                    }
                    Spacer(Modifier.height(8.dp))
                }
            }
        }

        item {
            MonoSectionCard("MEMORY & DISPLAY") {
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("JVM Heap (Xmx)", color = MonoColors.TextPrimary, fontSize = 14.sp)
                    Text("${state.ramMb} MB", color = MonoColors.TextPrimary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
                Slider(
                    value = state.ramMb.toFloat(),
                    onValueChange = { vm.setRam((it / 128).roundToInt() * 128) },
                    valueRange = 512f..state.maxSystemRamMb.toFloat(),
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = MonoColors.BorderSubtle)
                )

                Spacer(Modifier.height(10.dp))

                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                    Text("Resolution Scale", color = MonoColors.TextPrimary, fontSize = 14.sp)
                    Text("${(state.resolutionScale * 100).roundToInt()}%", color = MonoColors.TextPrimary, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace)
                }
                Slider(
                    value = state.resolutionScale,
                    onValueChange = vm::setResolutionScale,
                    valueRange = 0.4f..1.0f,
                    colors = SliderDefaults.colors(thumbColor = Color.White, activeTrackColor = Color.White, inactiveTrackColor = MonoColors.BorderSubtle)
                )
            }
        }

        item {
            MonoSectionCard("JVM & THERMAL TUNING") {
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    PerformanceProfile.entries.forEach { profile ->
                        val active = state.perfProfile == profile
                        Box(
                            modifier = Modifier
                                .weight(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (active) Color.White else MonoColors.SurfaceCard)
                                .clickable { vm.setPerfProfile(profile) }
                                .padding(vertical = 10.dp),
                            contentAlignment = Alignment.Center
                        ) {
                            Text(profile.title, color = if (active) Color.Black else Color.White, fontSize = 12.sp, fontWeight = FontWeight.Bold)
                        }
                    }
                }

                Spacer(Modifier.height(14.dp))

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("Sustained Performance Mode", color = MonoColors.TextPrimary, fontSize = 14.sp)
                        Text("Prevents sudden CPU thermal throttling", color = MonoColors.TextSecondary, fontSize = 12.sp)
                    }
                    Switch(
                        checked = state.sustainPerformanceMode,
                        onCheckedChange = vm::setSustainMode,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = Color.White,
                            uncheckedThumbColor = Color.White,
                            uncheckedTrackColor = MonoColors.SurfaceCard
                        )
                    )
                }

                Spacer(Modifier.height(12.dp))

                OutlinedTextField(
                    value = state.customJvmArgs,
                    onValueChange = vm::setCustomJvmArgs,
                    label = { Text("Custom JVM Flags") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedBorderColor = Color.White,
                        unfocusedBorderColor = MonoColors.BorderSubtle,
                        focusedTextColor = Color.White,
                        unfocusedTextColor = Color.White
                    )
                )
            }
        }
    }
}

@Composable
private fun VersionPickerSheet(
    state: LauncherUiState,
    onToggleSnapshots: (Boolean) -> Unit,
    onSelect: (String) -> Unit
) {
    val filtered = remember(state.versions, state.showSnapshots) {
        state.versions.filter { state.showSnapshots || it.type == "release" }
    }
    Column(modifier = Modifier.fillMaxWidth().padding(horizontal = 20.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text("SELECT VERSION", fontWeight = FontWeight.Bold, letterSpacing = 1.2.sp)
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("Snapshots", fontSize = 12.sp, color = MonoColors.TextSecondary)
                Spacer(Modifier.width(8.dp))
                Switch(checked = state.showSnapshots, onCheckedChange = onToggleSnapshots)
            }
        }
        Spacer(Modifier.height(12.dp))
        LazyColumn(modifier = Modifier.heightIn(max = 420.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            items(filtered, key = { it.id }) { ver ->
                val isSel = ver.id == state.selectedVersion
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(12.dp))
                        .background(if (isSel) Color.White else MonoColors.SurfaceCard)
                        .clickable { onSelect(ver.id) }
                        .padding(14.dp),
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Text(ver.id, color = if (isSel) Color.Black else Color.White, fontWeight = FontWeight.Bold)
                    Text(ver.type.uppercase(), color = if (isSel) Color.Black.copy(0.6f) else MonoColors.TextSecondary, fontSize = 11.sp)
                }
            }
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun MonoSectionCard(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(20.dp))
            .background(MonoColors.SurfaceElevated)
            .border(1.dp, MonoColors.BorderSubtle, RoundedCornerShape(20.dp))
            .padding(18.dp)
    ) {
        Text(title, color = MonoColors.TextSecondary, fontSize = 11.sp, letterSpacing = 1.4.sp)
        Spacer(Modifier.height(12.dp))
        content()
    }
}

@Composable
private fun MetricPill(label: String, value: String) {
    Column {
        Text(label, color = MonoColors.TextSecondary, fontSize = 10.sp, letterSpacing = 1.sp)
        Text(value, color = MonoColors.TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
    }
}

@Composable
private fun MonoBottomNav(activeTab: NavTab, onSelect: (NavTab) -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .background(MonoColors.PureBlack)
            .border(1.dp, MonoColors.BorderSubtle)
            .padding(vertical = 10.dp, horizontal = 32.dp),
        horizontalArrangement = Arrangement.SpaceEvenly
    ) {
        NavTab.entries.forEach { tab ->
            val selected = tab == activeTab
            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(if (selected) MonoColors.AccentWhite else Color.Transparent)
                    .clickable { onSelect(tab) }
                    .padding(horizontal = 20.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                Icon(tab.icon, contentDescription = tab.label, tint = if (selected) Color.Black else Color.White)
                AnimatedVisibility(visible = selected) {
                    Text(tab.label, color = Color.Black, fontWeight = FontWeight.Bold, fontSize = 13.sp)
                }
            }
        }
    }
}
