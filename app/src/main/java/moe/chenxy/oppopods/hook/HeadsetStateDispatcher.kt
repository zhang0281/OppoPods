package moe.chenxy.oppopods.hook

import android.annotation.SuppressLint
import android.app.StatusBarManager
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothHeadset
import android.bluetooth.BluetoothProfile
import android.content.BroadcastReceiver
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import java.util.Optional
import moe.chenxy.oppopods.BuildConfig
import moe.chenxy.oppopods.config.ConfigManager
import moe.chenxy.oppopods.hook.leaudio.LeAudioVolumeLogic
import moe.chenxy.oppopods.pods.RfcommController
import moe.chenxy.oppopods.utils.SystemApisUtils.setIconVisibility
import moe.chenxy.oppopods.utils.miuiStrongToast.data.OppoPodsAction

@SuppressLint("MissingPermission", "StaticFieldLeak")
object HeadsetStateDispatcher : HookContext() {
    private const val TAG = "OppoPods"
    private const val LE_RFCOMM_SETTLE_DELAY_MS = 1800L
    private const val ADAPTER_SERVICE_CLASS = "com.android.bluetooth.btservice.AdapterService"
    private const val A2DP_SERVICE_CLASS = "com.android.bluetooth.a2dp.A2dpService"
    private const val LE_AUDIO_SERVICE_CLASS = "com.android.bluetooth.le_audio.LeAudioService"

    private val mainHandler = Handler(Looper.getMainLooper())
    private var appRequestReceiverRegistered = false
    private var adapterService: Any? = null
    private var pendingLeConnectRunnable: Runnable? = null

    override fun onHook() {
        runCatching {
            hookAfter(findMethod(ADAPTER_SERVICE_CLASS, "onCreate")) {
                adapterService = instance
                registerAppRequestReceiver(instance as? Context)
            }
        }.onFailure {
            Log.w(TAG, "AdapterService.onCreate hook skipped", it)
        }

        hookAfter(findMethodByParamCount(A2DP_SERVICE_CLASS, "handleConnectionStateChanged", 3)) {
            val currState = args[2] as Int
            val fromState = args[1] as Int
            val device = args[0] as BluetoothDevice?
            val handler = (runCatching { getObjectField(instance, "mHandler") as? Handler }.getOrNull()) ?: mainHandler
            if (device == null || currState == fromState) {
                return@hookAfter
            }
            captureAdapterFromProfile(instance)
            handler.post {
                val context = (instance as? ContextWrapper) ?: (adapterService as? Context) ?: return@post
                registerAppRequestReceiver(context)
                val oppoPod = isOppoPod(device, context)
                Log.d(TAG, "A2DP Connection State: $currState, isOppoPod $oppoPod")
                if (!oppoPod) return@post

                val brDevice = resolveClassicPodDevice(device, context)
                if (currState == BluetoothHeadset.STATE_CONNECTED) {
                    cancelPendingLeConnect()
                    setHeadsetIconVisibility(context, true)
                    connectRfcommIfNeeded(context, brDevice)
                } else if (currState == BluetoothHeadset.STATE_DISCONNECTING || currState == BluetoothHeadset.STATE_DISCONNECTED) {
                    if (isPodConnectedOnAnyAudioProfile(device, context)) {
                        Log.d(TAG, "A2DP state=$currState on ${device.address}, keeping pod session alive (LE Audio active)")
                        setHeadsetIconVisibility(context, true)
                        return@post
                    }
                    handlePodFullyDisconnected(context, brDevice)
                }
            }
        }

        runCatching {
            hookAfter(findMethod(LE_AUDIO_SERVICE_CLASS, "deviceConnected", BluetoothDevice::class.java)) {
                val device = args[0] as? BluetoothDevice ?: return@hookAfter
                captureAdapterFromProfile(instance)
                mainHandler.post {
                    val context = (instance as? Context) ?: (adapterService as? Context) ?: return@post
                    registerAppRequestReceiver(context)
                    if (!isOppoPod(device, context)) return@post

                    setHeadsetIconVisibility(context, true)
                    scheduleSettledLeRfcommConnect(context, device)
                }
            }
            hookAfter(
                findMethod(
                    LE_AUDIO_SERVICE_CLASS,
                    "deviceDisconnected",
                    BluetoothDevice::class.java,
                    Boolean::class.javaPrimitiveType!!,
                )
            ) {
                val device = args[0] as? BluetoothDevice ?: return@hookAfter
                captureAdapterFromProfile(instance)
                mainHandler.post {
                    val context = (instance as? Context) ?: (adapterService as? Context) ?: return@post
                    if (!isOppoPod(device, context)) return@post

                    if (isPodConnectedOnAnyAudioProfile(device, context)) {
                        Log.d(TAG, "LE Audio member ${device.address} disconnected, sibling audio still active")
                        return@post
                    }
                    val brDevice = resolveClassicPodDevice(device, context)
                    handlePodFullyDisconnected(context, brDevice)
                }
            }
            Log.i(TAG, "Installed LE Audio HeadsetStateDispatcher hooks")
        }.onFailure {
            Log.w(TAG, "LE Audio HeadsetStateDispatcher hooks unavailable", it)
        }
    }

    private fun scheduleSettledLeRfcommConnect(context: Context, triggerDevice: BluetoothDevice) {
        cancelPendingLeConnect()
        val runnable = Runnable {
            pendingLeConnectRunnable = null
            if (!isPodConnectedOnAnyAudioProfile(triggerDevice, context)) return@Runnable
            val brDevice = resolveClassicPodDevice(triggerDevice, context)
            if (brDevice.type == BluetoothDevice.DEVICE_TYPE_LE) {
                Log.w(TAG, "Skip RFCOMM connect for LE-only address ${brDevice.address}: no Classic/Dual sibling resolved")
                return@Runnable
            }
            connectRfcommIfNeeded(context, brDevice)
        }
        pendingLeConnectRunnable = runnable
        // Wait until both earbuds finish BLE GATT/VCP/CSIP setup (+1500ms settle) before paging BR/EDR RFCOMM.
        mainHandler.postDelayed(runnable, LE_RFCOMM_SETTLE_DELAY_MS)
    }

    private fun cancelPendingLeConnect() {
        pendingLeConnectRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingLeConnectRunnable = null
    }

    private fun connectRfcommIfNeeded(context: Context, brDevice: BluetoothDevice) {
        val snapshot = RfcommController.currentStatusSnapshot()
        if (snapshot.address?.equals(brDevice.address, ignoreCase = true) == true &&
            (snapshot.connected || snapshot.connecting)
        ) {
            return
        }
        RfcommController.connectPod(context, brDevice, prefs)
    }

    private fun handlePodFullyDisconnected(context: Context, brDevice: BluetoothDevice) {
        cancelPendingLeConnect()
        if (!hasAnyConnectedOppoAudioDevice(context)) {
            setHeadsetIconVisibility(context, false)
        }
        val snapshot = RfcommController.currentStatusSnapshot()
        if (snapshot.connected || snapshot.connecting || snapshot.reconnectPending || snapshot.address != null) {
            if (snapshot.address == null || snapshot.address.equals(brDevice.address, ignoreCase = true)) {
                RfcommController.disconnectedPod(context, brDevice)
            }
        }
    }

    private fun setHeadsetIconVisibility(context: Context, visible: Boolean) {
        val statusBarManager = context.getSystemService("statusbar") as? StatusBarManager ?: return
        statusBarManager.setIconVisibility("wireless_headset", visible)
    }

    private fun registerAppRequestReceiver(context: Context?) {
        if (context == null || appRequestReceiverRegistered) return
        context.registerReceiver(object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (context == null) return
                when (intent?.action) {
                    OppoPodsAction.ACTION_PODS_UI_INIT,
                    OppoPodsAction.ACTION_REFRESH_STATUS -> {
                        context.sendBroadcast(Intent(OppoPodsAction.ACTION_MODULE_BLUETOOTH_SERVICE_ALIVE).apply {
                            setPackage(BuildConfig.APPLICATION_ID)
                            addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                        })
                    }
                    OppoPodsAction.ACTION_CONNECT_POD_REQUEST -> {
                        val device = intent.getParcelableExtra("device", BluetoothDevice::class.java) ?: return
                        val target = resolveClassicPodDevice(device, context)
                        Log.d(TAG, "connect request from app device=${device.name}/${device.address} -> ${target.address}")
                        RfcommController.connectPod(context, target, prefs, appRequested = true)
                    }
                    OppoPodsAction.ACTION_DISCONNECT_POD_REQUEST -> {
                        val device = intent.getParcelableExtra("device", BluetoothDevice::class.java) ?: return
                        val target = resolveClassicPodDevice(device, context)
                        Log.d(TAG, "disconnect request from app device=${device.name}/${device.address} -> ${target.address}")
                        RfcommController.disconnectedPod(context, target)
                    }
                }
            }
        }, IntentFilter().apply {
            addAction(OppoPodsAction.ACTION_PODS_UI_INIT)
            addAction(OppoPodsAction.ACTION_REFRESH_STATUS)
            addAction(OppoPodsAction.ACTION_CONNECT_POD_REQUEST)
            addAction(OppoPodsAction.ACTION_DISCONNECT_POD_REQUEST)
        }, Context.RECEIVER_EXPORTED)
        appRequestReceiverRegistered = true
    }

    private fun captureAdapterFromProfile(profileInstance: Any?) {
        if (adapterService != null || profileInstance == null) return
        adapterService = runCatching { getObjectField(profileInstance, "mAdapterService") }.getOrNull()
    }

    private fun a2dpService(): Any? = serviceFromAdapter("getA2dpService")
        ?: staticService(A2DP_SERVICE_CLASS, "getA2dpService")

    private fun leAudioService(): Any? = serviceFromAdapter("getLeAudioService")
        ?: staticService(LE_AUDIO_SERVICE_CLASS, "getLeAudioService")

    private fun serviceFromAdapter(getter: String): Any? =
        invokeQuiet(adapterService, getter).let { if (it is Optional<*>) it.orElse(null) else it }

    private fun staticService(className: String, getter: String): Any? = runCatching {
        findClass(className).getDeclaredMethod(getter).apply { isAccessible = true }.invoke(null)
    }.getOrNull()

    private fun invokeQuiet(target: Any?, methodName: String, vararg args: Any?): Any? {
        if (target == null) return null
        return runCatching {
            var current: Class<*>? = target.javaClass
            while (current != null) {
                val match = current.declaredMethods.firstOrNull { method ->
                    method.name == methodName && method.parameterTypes.size == args.size &&
                        method.parameterTypes.indices.all { idx ->
                            val expected = method.parameterTypes[idx]
                            val actual = args[idx]
                            if (actual == null) !expected.isPrimitive
                            else expected.isInstance(actual) ||
                                (expected == Int::class.javaPrimitiveType && actual is Int) ||
                                (expected == Boolean::class.javaPrimitiveType && actual is Boolean)
                        }
                }
                if (match != null) {
                    match.isAccessible = true
                    return@runCatching match.invoke(target, *args)
                }
                current = current.superclass
            }
            null
        }.getOrNull()
    }

    private fun loadPersistedLeGroups(context: Context?): Pair<Map<String, Set<String>>, String?> {
        val sp = context?.getSharedPreferences("oppopods_le_audio_buds", Context.MODE_PRIVATE)
            ?: return emptyMap<String, Set<String>>() to null
        val groups = LeAudioVolumeLogic.deserializeGroups(sp.getStringSet("groups", emptySet()))
        val classic = LeAudioVolumeLogic.normalizeAddress(sp.getString("classic", null))
        return groups to classic
    }

    private fun asDeviceList(raw: Any?): List<BluetoothDevice> = when (raw) {
        is Array<*> -> raw.filterIsInstance<BluetoothDevice>()
        is Collection<*> -> raw.filterIsInstance<BluetoothDevice>()
        else -> emptyList()
    }

    private fun resolvePodSiblings(device: BluetoothDevice, context: Context?): List<BluetoothDevice> {
        val adapter = adapterService
        val lea = leAudioService()
        val br = invokeQuiet(adapter, "findBrDevice", device.address) as? BluetoothDevice
        val mappedLe = asDeviceList(invokeQuiet(adapter, "findLeAudioDevices", (br ?: device).address))
        val gid = invokeQuiet(lea, "getGroupId", device) as? Int ?: -1
        val leaMembers = if (gid >= 0) {
            asDeviceList(invokeQuiet(lea, "getGroupDevices", gid))
        } else {
            emptyList()
        }
        val (knownGroups, _) = loadPersistedLeGroups(context)
        val normAddr = LeAudioVolumeLogic.normalizeAddress(device.address)
        val persistedMembers = knownGroups[normAddr].orEmpty().mapNotNull { addr ->
            invokeQuiet(adapter, "getRemoteDevice", addr) as? BluetoothDevice
        }
        return (listOfNotNull(br, device) + leaMembers + mappedLe + persistedMembers)
            .distinctBy { LeAudioVolumeLogic.normalizeAddress(it.address) ?: it.address }
    }

    private fun resolveClassicPodDevice(device: BluetoothDevice, context: Context?): BluetoothDevice {
        val siblings = resolvePodSiblings(device, context)
        val (_, savedClassic) = loadPersistedLeGroups(context)
        val selected = ConfigManager.current().leAudio.deviceAddresses
            .mapNotNull(LeAudioVolumeLogic::normalizeAddress)
            .toSet()

        siblings.firstOrNull { sibling ->
            sibling.type != BluetoothDevice.DEVICE_TYPE_LE &&
                LeAudioVolumeLogic.normalizeAddress(sibling.address).let { it != null && (it == savedClassic || it in selected) }
        }?.let { return it }

        siblings.firstOrNull { it.type != BluetoothDevice.DEVICE_TYPE_LE }?.let { return it }

        if (savedClassic != null) {
            val bonded = asDeviceList(invokeQuiet(adapterService, "getBondedDevices"))
            bonded.firstOrNull {
                it.type != BluetoothDevice.DEVICE_TYPE_LE &&
                    LeAudioVolumeLogic.normalizeAddress(it.address) == savedClassic
            }?.let { return it }
        }
        return device
    }

    private fun isPodConnectedOnAnyAudioProfile(device: BluetoothDevice, context: Context?): Boolean {
        val siblings = resolvePodSiblings(device, context)
        val a2dp = a2dpService()
        val lea = leAudioService()
        val a2dpConnected = siblings.any {
            invokeQuiet(a2dp, "getConnectionState", it) == BluetoothProfile.STATE_CONNECTED
        }
        if (a2dpConnected) return true
        return siblings.any { sibling ->
            val state = invokeQuiet(lea, "getConnectionState", sibling) as? Int ?: 0
            state == BluetoothProfile.STATE_CONNECTED || state == BluetoothProfile.STATE_CONNECTING
        }
    }

    private fun hasAnyConnectedOppoAudioDevice(context: Context?): Boolean {
        if (asDeviceList(invokeQuiet(a2dpService(), "getConnectedDevices")).any { isOppoPod(it, context) }) {
            return true
        }
        return asDeviceList(invokeQuiet(leAudioService(), "getConnectedDevices")).any { isOppoPod(it, context) }
    }

    /**
     * Detect OPPO earphones across Classic and secondary LE Audio buds, falling back to sibling
     * Classic/Dual device names and user-configured OPPO LE Audio device addresses when a secondary
     * LE-only bud has no cached GAP name yet.
     */
    fun isOppoPod(device: BluetoothDevice, context: Context? = null): Boolean {
        if (hasOppoName(device)) return true
        val siblings = resolvePodSiblings(device, context)
        if (siblings.any(::hasOppoName)) return true
        val selected = ConfigManager.current().leAudio.deviceAddresses
        if (selected.isNotEmpty()) {
            val (knownGroups, _) = loadPersistedLeGroups(context)
            val siblingAddrs = siblings.map { it.address }
            if (LeAudioVolumeLogic.isTargetAddress(device.address, selected, knownGroups, siblingAddrs)) {
                return true
            }
        }
        return false
    }

    private fun hasOppoName(device: BluetoothDevice): Boolean {
        val name = runCatching { device.name ?: device.alias }.getOrNull() ?: return false
        return name.contains("oppo", ignoreCase = true)
    }
}
