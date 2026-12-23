package me.hyperpods.bridge.protocol

import android.annotation.SuppressLint
import android.bluetooth.BluetoothDevice
import android.bluetooth.BluetoothGatt
import android.bluetooth.BluetoothGattCallback
import android.bluetooth.BluetoothGattCharacteristic
import android.bluetooth.BluetoothGattDescriptor
import android.bluetooth.BluetoothManager
import android.bluetooth.BluetoothProfile
import android.bluetooth.le.BluetoothLeScanner
import android.bluetooth.le.ScanCallback
import android.bluetooth.le.ScanFilter
import android.bluetooth.le.ScanResult
import android.bluetooth.le.ScanSettings
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * Play sound on AirPods Pro 2 / AirPods 4 **charging case** speaker via Apple Find My BLE.
 *
 * Based on SEEMOO AirGuard (GPL) play-sound GATT protocols.
 *
 * Only the selected address or an RPA resolved by its paired IRK may be connected.
 * Find My offline public-key addresses are not IRK identities; proximity is not ownership.
 */
class FindMyCaseSound(context: Context) {

    private val app = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private val busy = AtomicBoolean(false)

    @Volatile private var gatt: BluetoothGatt? = null
    private var scanner: BluetoothLeScanner? = null
    private var scanCallback: ScanCallback? = null
    private val scannerActive get() = scanCallback != null
    @Volatile private var selectedProtocol: SoundProtocol? = null
    @Volatile private var lastWrite: ByteArray = ByteArray(0)
    @Volatile private var soundStarted = false
    @Volatile private var intentionalDisconnect = false
    @Volatile private var statusCallback: ((String) -> Unit)? = null
    @Volatile private var preferAddress: String? = null
    @Volatile private var activeChar: BluetoothGattCharacteristic? = null
    private var identity: BleObservationIdentity? = null
    private var connectionTimeout: Runnable? = null
    private var overallTimeout: Runnable? = null
    private var writeTimeout: Runnable? = null
    private var writePending = false
    private var acknowledgedWrites = 0
    private var writeIndex = 0
    private var payloads: List<ByteArray> = emptyList()

    /**
     * 会话代次。play/stop、扫描/GATT回调及延迟操作在本对象的 monitor 内准入和执行。
     * 扫描回调还校验实际注册身份，GATT回调校验物理连接，不能只检查 busy。
     * 外部状态回调在主线程锁外执行，捕获收件人与代次，不读取下一次 play 的回调。
     *
     * 原来这些匿名 Runnable 只靠 `busy` / `intentionalDisconnect` 判断，而 `play()` 会把
     * `intentionalDisconnect` 复位成 false：停止后 400ms 内重新开始，上一次的「换候选」
     * 任务会在**新会话**里照跑 —— 那时 candidates 还是空的，于是新会话开局就被判成
     * 「扫描到 0 个 Apple 设备」假失败。
     */
    @Volatile private var sessionGeneration = 0L
    // GATT 回调线程与主线程共用同一 monitor；取消与任务准入都在这个边界内。
    @Volatile private var stopRunnable: Runnable? = null
    @Volatile private var scanTimeout: Runnable? = null
    @Volatile private var discoveryTimeout: Runnable? = null
    @Volatile private var retriggerRunnable: Runnable? = null
    private val connectAttempt = AtomicInteger(0)
    private val triedAddresses = ConcurrentHashMap.newKeySet<String>()

    private val candidates = ConcurrentHashMap<String, Cand>()

    data class Cand(
        val device: BluetoothDevice,
        var rssi: Int,
        var mfgHex: String,
        var name: String,
        var typeByte: Int
    )

    enum class SoundProtocol { FINDMY, DULT, AIRTAG }

    fun isBusy(): Boolean = busy.get()

    /** @return 扫描是否已经启动。失败时 [onStatus] 会收到原因，调用方不得再报成功。 */
    @SuppressLint("MissingPermission")
    fun play(bondedAddress: String? = null, onStatus: (String) -> Unit): Boolean {
        val started = synchronized(this) {
            // 只有获得会话的调用方可以接管进度；被拒调用方的通知不得持有状态锁。
            if (!busy.compareAndSet(false, true)) return@synchronized null
            statusCallback = onStatus
            sessionGeneration++
            try {
                startScanLocked(bondedAddress)
            } catch (t: Throwable) {
                Log.e(TAG, "play failed", t)
                finish("启动查找失败: ${t.message}")
                false
            }
        }
        if (started == null) onStatus("查找充电盒已在进行中")
        return started ?: false
    }

    /** Admission and effect share one boundary, so stop cannot slip between them. */
    private inline fun inSession(gen: Long, source: BluetoothGatt? = null, action: () -> Unit) {
        synchronized(this) {
            if (gen != sessionGeneration || !busy.get() || (source != null && source !== gatt)) return
            action()
        }
    }

    private fun sessionTask(gen: Long, source: BluetoothGatt? = null, action: () -> Unit) =
        Runnable { inSession(gen, source, action) }

    @SuppressLint("MissingPermission")
    private fun startScanLocked(bondedAddress: String?): Boolean {
        if (!hasBlePermissions()) {
            finish("缺少蓝牙扫描/连接权限，无法查找充电盒")
            return false
        }
        val adapter = (app.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        // isEnabled 在权限被撤销后会抛 SecurityException（不是返回 false），必须兜住。
        if (adapter == null || runCatching { adapter.isEnabled }.getOrDefault(false).not()) {
            finish("蓝牙未开启")
            return false
        }
        val scanner = adapter.bluetoothLeScanner
        if (scanner == null) {
            finish("无法启动 BLE 扫描")
            return false
        }

        // Full reset without clearing busy
        cancelTimers()
        stopScanOnly()
        closeGatt()
        intentionalDisconnect = false
        soundStarted = false
        selectedProtocol = null
        candidates.clear()
        triedAddresses.clear()
        connectAttempt.set(0)
        preferAddress = bondedAddress?.uppercase()?.replace('-', ':')
        activeChar = null
        identity?.destroy()
        identity = preferAddress?.let { LidIdentity.forBleObservation(app, it) }
        acknowledgedWrites = 0
        writeIndex = 0
        writePending = false
        if (BleObservationIdentity.normalizeAddress(preferAddress) == null) {
            finish("尚未选择要查找的耳机，无法确认充电盒归属")
            return false
        }

        post("① 开始查找充电盒（扫 Find My 广播，不先连耳机 MAC）…")

        val settingsBuilder = ScanSettings.Builder()
            .setScanMode(ScanSettings.SCAN_MODE_LOW_LATENCY)
            .setReportDelay(0)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            settingsBuilder.setCallbackType(ScanSettings.CALLBACK_TYPE_ALL_MATCHES)
            settingsBuilder.setMatchMode(ScanSettings.MATCH_MODE_AGGRESSIVE)
            settingsBuilder.setNumOfMatches(ScanSettings.MATCH_NUM_MAX_ADVERTISEMENT)
        }
        val settings = settingsBuilder.build()

        val gen = sessionGeneration
        overallTimeout = sessionTask(gen) { finish("查找已超时，未能完成本次操作") }
        main.postDelayed(overallTimeout!!, 60_000)
        val scanCb = newScanCallback(gen)
        this.scanner = scanner
        scanCallback = scanCb
        try {
            // Unfiltered — HyperOS often empties manufacturer-only filters
            scanner.startScan(null, settings, scanCb)
            post("② 扫描已启动（全量 BLE，约 20 秒）\n请把充电盒放近并开合盖一次")
            Log.e(TAG, "scan started unfiltered")
        } catch (t: Throwable) {
            Log.e(TAG, "scan fail", t)
            try {
                scanner.startScan(
                    listOf(
                        ScanFilter.Builder()
                            .setManufacturerData(0x004C, byteArrayOf(), byteArrayOf())
                            .build()
                    ),
                    settings,
                    scanCb
                )
                post("② 扫描已启动（Apple 过滤）")
            } catch (t2: Throwable) {
                finish("BLE 扫描失败: ${t2.message}\n请打开定位 + 附近设备权限")
                return false
            }
        }

        scanTimeout = sessionTask(gen) {
            stopScanOnly()
            if (soundStarted) return@sessionTask
            if (gatt != null) return@sessionTask // still discovering
            tryConnectBest("扫描结束")
        }
        main.postDelayed(scanTimeout!!, SCAN_TIMEOUT_MS)

        main.postDelayed(sessionTask(gen) {
            if (scannerActive && !soundStarted) {
                val n = candidates.size
                val top = candidates.values.sortedByDescending { score(it) }.take(3)
                post(
                    "② 扫描中… Apple 广播 $n 个\n" +
                        top.joinToString("\n") {
                            "  ${it.device.address} rssi=${it.rssi} type=0x${it.typeByte.toString(16)}"
                        }.ifEmpty { "  （还没有）" }
                )
            }
        }, 5_000)
        return true
    }

    @SuppressLint("MissingPermission")
    @Synchronized
    fun stop() {
        val wasRunning = busy.getAndSet(false)
        if (!wasRunning) return
        sessionGeneration++
        intentionalDisconnect = true
        val gg = gatt
        val cc = activeChar
        if (gg != null && cc != null && !writePending) {
            // FINDMY_STOP 是 fd44 专用帧。DULT / AirTag 会话写过去只会打到别的特征上
            // （原来就是这样，写结果还被空 catch 吞了），所以只在 FINDMY 会话里发。
            val frame = if (selectedProtocol == SoundProtocol.FINDMY) FINDMY_STOP else null
            if (frame != null) {
                try {
                    writeRaw(gg, cc, frame)
                } catch (t: Throwable) {
                    Log.e(TAG, "stop frame write failed", t)
                }
            } else {
                Log.i(TAG, "no stop frame for protocol=$selectedProtocol; the tone runs out on its own")
            }
        }
        // 发声状态必须清掉：不清的话 closeGatt() 之后的断开回调会走「⑤ 查找结束」分支，
        // 把 UI 上刚写好的「已停止」再改写成长篇结束语。
        soundStarted = false
        activeChar = null
        selectedProtocol = null
        lastWrite = ByteArray(0)
        cancelTimers()
        stopScanOnly()
        closeGatt()
        identity?.destroy()
        identity = null
        // 没在跑的时候不要谎报「已停止」（原来无条件 post）。
        if (wasRunning) post("已停止查找充电盒")
        statusCallback = null
    }

    /**
     * 查找充电盒要「扫」也要「连」。权限被撤销时 `adapter.isEnabled` / `startScan` 会直接抛
     * SecurityException（不是返回 false），异常会一路穿出 `play()` 到 Binder 线程。
     */
    private fun hasBlePermissions(): Boolean {
        val perms = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            listOf(
                android.Manifest.permission.BLUETOOTH_SCAN,
                android.Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        }
        return perms.all {
            app.checkSelfPermission(it) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }
    }

    private fun cancelTimers() {
        connectionTimeout?.let { main.removeCallbacks(it) }; connectionTimeout = null
        overallTimeout?.let { main.removeCallbacks(it) }; overallTimeout = null
        writeTimeout?.let { main.removeCallbacks(it) }; writeTimeout = null
        writePending = false
        scanTimeout?.let { main.removeCallbacks(it) }
        scanTimeout = null
        stopRunnable?.let { main.removeCallbacks(it) }
        stopRunnable = null
        retriggerRunnable?.let { main.removeCallbacks(it) }
        retriggerRunnable = null
        discoveryTimeout?.let { main.removeCallbacks(it) }
        discoveryTimeout = null
    }

    @SuppressLint("MissingPermission")
    private fun stopScanOnly() {
        val callback = scanCallback ?: return
        val registeredScanner = scanner
        scanCallback = null
        scanner = null
        try {
            registeredScanner?.stopScan(callback)
        } catch (_: Throwable) {
        }
    }

    @SuppressLint("MissingPermission")
    private fun closeGatt() {
        connectionTimeout?.let { main.removeCallbacks(it) }; connectionTimeout = null
        writeTimeout?.let { main.removeCallbacks(it) }; writeTimeout = null
        writePending = false
        // Revoke admission before platform cleanup; disconnect can echo a callback or throw.
        val closing = gatt ?: return
        gatt = null
        activeChar = null
        try {
            closing.disconnect()
        } catch (_: Throwable) {
        }
        try {
            closing.close()
        } catch (_: Throwable) {
        }
    }

    /** Higher = better case candidate. Prefer Find My type 0x12, strong RSSI. */
    private fun score(c: Cand): Int {
        var s = c.rssi + 100
        if (c.typeByte == 0x12) s += 40
        if (c.typeByte == 0x10) s += 10
        return s
    }

    private fun owns(address: String): Boolean {
        val target = preferAddress ?: return false
        return address.equals(target, true) || identity?.verifies(target, address) == true
    }

    private fun newScanCallback(gen: Long) = object : ScanCallback() {
        @SuppressLint("MissingPermission")
        override fun onScanResult(callbackType: Int, result: ScanResult?) = inSession(gen) {
            if (this !== scanCallback || result == null || soundStarted) return@inSession
            val mfg = result.scanRecord?.getManufacturerSpecificData(0x004C) ?: return@inSession
            if (mfg.isEmpty()) return@inSession
            val device = result.device ?: return@inSession
            val addr = device.address ?: return@inSession
            if (!owns(addr)) return@inSession
            val type = mfg[0].toInt() and 0xFF
            val hex = mfg.joinToString(" ") { "%02X".format(it) }
            val name = try {
                result.scanRecord?.deviceName ?: device.name ?: "?"
            } catch (_: Throwable) {
                "?"
            }
            val prev = candidates[addr]
            if (prev == null || result.rssi > prev.rssi) {
                candidates[addr] = Cand(device, result.rssi, hex, name.orEmpty(), type)
            }
            Log.d(TAG, "verified candidate rssi=${result.rssi} type=0x${type.toString(16)}")

            // Early connect only for strong Find My (0x12) — case offline/find ads
            if (gatt == null && type == 0x12 && result.rssi >= -72 &&
                !triedAddresses.contains(addr.uppercase())
            ) {
                stopScanOnly()
                scanTimeout?.let { main.removeCallbacks(it) }
                post("② 发现 Find My 设备 $addr (${result.rssi}dBm) → 连接")
                connect(device)
            }
        }

        override fun onBatchScanResults(results: MutableList<ScanResult>?) {
            results?.forEach { onScanResult(0, it) }
        }

        override fun onScanFailed(errorCode: Int) = inSession(gen) {
            if (this !== scanCallback) return@inSession
            Log.e(TAG, "scanFailed $errorCode")
            finish("BLE 扫描失败 code=$errorCode（可重启蓝牙后再试）")
        }
    }

    @SuppressLint("MissingPermission")
    private fun tryConnectBest(reason: String) {
        if (soundStarted || gatt != null) return
        val ordered = candidates.values
            .sortedByDescending { score(it) }
            .filter { owns(it.device.address) && !triedAddresses.contains(it.device.address.uppercase()) }
        if (ordered.isEmpty()) {
            finish(
                "未找到可响的充电盒广播，或无法确认广播属于所选耳机。\n" +
                    "已确认归属的候选 ${candidates.size} 个。\n" +
                    "• 盒盖开合一次，盒子贴紧手机\n" +
                    "• 确认 Pro 2 / AirPods 4 带扬声器\n" +
                    "• 系统「定位」打开 + HyperPods 定位/附近设备权限"
            )
            return
        }
        val best = ordered.first()
        post(
            "$reason → 尝试 ${best.device.address} rssi=${best.rssi} " +
                "type=0x${best.typeByte.toString(16)} (候选 ${ordered.size})"
        )
        connect(best.device)
    }

    @SuppressLint("MissingPermission")
    private fun connect(device: BluetoothDevice) {
        val addr = device.address.uppercase()
        if (!owns(addr)) { finish("无法确认充电盒归属，未发送指令"); return }
        if (!triedAddresses.add(addr)) {
            Log.e(TAG, "already tried $addr")
            tryConnectBest("换下一台")
            return
        }
        val n = connectAttempt.incrementAndGet()
        if (n > 6) {
            finish("已尝试 $n 次连接仍无法发声")
            return
        }
        // Close previous
        closeGatt()
        selectedProtocol = null
        post("③ GATT 连接 #$n → $addr …")
        try {
            val gattCb = newGattCallback(sessionGeneration)
            gatt = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                device.connectGatt(app, false, gattCb, BluetoothDevice.TRANSPORT_LE)
            } else {
                @Suppress("DEPRECATION")
                device.connectGatt(app, false, gattCb)
            }
            if (gatt == null) {
                post("③ connectGatt=null")
                tryConnectBest("连接失败")
            } else {
                val connectedGatt = gatt!!
                connectionTimeout = sessionTask(sessionGeneration, connectedGatt) {
                    onNoSoundService(connectedGatt, "连接超时")
                }
                main.postDelayed(connectionTimeout!!, 10_000)
            }
        } catch (t: Throwable) {
            post("③ 连接异常: ${t.message}")
            tryConnectBest("连接异常")
        }
    }

    private fun newGattCallback(gen: Long) = object : BluetoothGattCallback() {
        @SuppressLint("MissingPermission")
        override fun onConnectionStateChange(g: BluetoothGatt, status: Int, newState: Int) = inSession(gen, g) {
            Log.e(TAG, "gatt status=$status new=$newState")
            when {
                status == BluetoothGatt.GATT_SUCCESS &&
                    newState == BluetoothProfile.STATE_CONNECTED -> {
                    connectionTimeout?.let { main.removeCallbacks(it) }; connectionTimeout = null
                    post("③ 已连上 ${g.device?.address}，发现服务…")
                    try {
                        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
                            g.requestConnectionPriority(BluetoothGatt.CONNECTION_PRIORITY_HIGH)
                        }
                    } catch (_: Throwable) {
                    }
                    // 2026-11-11 continuousfix1：discoverServices() 是平台调用，蓝牙服务拒绝时
                    // 会抛 SecurityException 之类异常。旧写法让它穿出回调，跳过后面所有收尾，
                    // gatt/busy 永久占用，重新查找只会一直提示「已在进行中」。
                    val discoveryStarted = try {
                        g.discoverServices()
                    } catch (t: Throwable) {
                        Log.e(TAG, "discoverServices failed", t)
                        false
                    }
                    if (!discoveryStarted) {
                        onNoSoundService(g, "discoverServices 失败")
                        return@inSession
                    }
                    discoveryTimeout?.let { main.removeCallbacks(it) }
                    discoveryTimeout = sessionTask(gen, g) {
                        onNoSoundService(g, "服务发现超时")
                    }
                    main.postDelayed(discoveryTimeout!!, 10_000)
                }
                newState == BluetoothProfile.STATE_DISCONNECTED -> {
                    gatt = null
                    activeChar = null
                    discoveryTimeout?.let { main.removeCallbacks(it) }
                    discoveryTimeout = null
                    try {
                        g.close()
                    } catch (_: Throwable) {
                    }
                    // 会话已经由 stop()/finish() 结束（含我们主动 closeGatt）：断开回调只是回声，
                    // 再 finish 一次会把 UI 上的「已停止」改写成长篇结束语。
                    if (intentionalDisconnect) return@inSession
                    when {
                        // 走到这里 intentionalDisconnect 一定是 false（上面已早退）。
                        soundStarted -> finish("⑤ 连接断开，已完成 $acknowledgedWrites 次写入；实际发声未确认")
                        else -> {
                            // Try next candidate — do not abort whole session on first fail
                            main.postDelayed(sessionTask(gen) {
                                if (!soundStarted && busy.get()) {
                                    tryConnectBest("此地址无响应")
                                }
                            }, 300)
                        }
                    }
                }
            }
        }

        @SuppressLint("MissingPermission")
        override fun onServicesDiscovered(g: BluetoothGatt, status: Int) = inSession(gen, g) {
            discoveryTimeout?.let { main.removeCallbacks(it) }
            discoveryTimeout = null
            if (status != BluetoothGatt.GATT_SUCCESS) {
                onNoSoundService(g, "服务发现失败 $status")
                return@inSession
            }
            val names = g.services.map { it.uuid.toString().lowercase() }
            Log.e(TAG, "services: $names")
            val short = names.map { u ->
                when {
                    u.contains("fd44") -> "FindMy(fd44)"
                    u.contains("15190001") -> "DULT"
                    u.contains("7dfc9000") -> "AirTag"
                    else -> u.takeLast(12)
                }
            }
            post("④ 服务 ${names.size} 个: ${short.take(10).joinToString()}")

            for (p in listOf(SoundProtocol.FINDMY, SoundProtocol.DULT, SoundProtocol.AIRTAG)) {
                if (tryStart(g, p)) {
                    post("⑤ 使用 $p 发送查找指令（最多 ${SOUND_MS / 1000}s，实际发声未确认）…")
                    return@inSession
                }
            }
            onNoSoundService(
                g,
                "无发声服务(fd44/DULT/AirTag)\n摘要: ${short.take(6).joinToString()}"
            )
        }

        @SuppressLint("MissingPermission")
        override fun onDescriptorWrite(
            g: BluetoothGatt,
            descriptor: BluetoothGattDescriptor,
            status: Int
        ) = inSession(gen, g) {
            Log.e(TAG, "cccd write status=$status")
            // Blast path does not depend on CCCD completion
        }

        @SuppressLint("MissingPermission")
        override fun onCharacteristicWrite(
            g: BluetoothGatt,
            characteristic: BluetoothGattCharacteristic,
            status: Int
        ) = inSession(gen, g) {
            Log.e(
                TAG,
                "write status=$status val=${lastWrite.joinToString(" ") { "%02X".format(it) }}"
            )
            if (characteristic !== activeChar || !writePending) return@inSession
            writeTimeout?.let { main.removeCallbacks(it) }; writeTimeout = null
            writePending = false
            if (status != BluetoothGatt.GATT_SUCCESS) {
                finish("查找指令写入失败（GATT $status），实际发声未确认")
                return@inSession
            }
            acknowledgedWrites++
            val delay = if (writeIndex < payloads.size) 350L else RETRIGGER_MS
            main.postDelayed(sessionTask(gen, g) { sendNext(g, characteristic) }, delay)
        }
    }

    /** This peripheral has no play-sound GATT — disconnect and try next ad. */
    @SuppressLint("MissingPermission")
    private fun onNoSoundService(g: BluetoothGatt, reason: String) {
        if (g !== gatt) return
        Log.e(TAG, "no sound: $reason")
        post("④ $reason → 试下一个")
        discoveryTimeout?.let { main.removeCallbacks(it) }
        discoveryTimeout = null
        closeGatt()
        val gen = sessionGeneration
        main.postDelayed(sessionTask(gen) {
            if (!soundStarted && busy.get() && !intentionalDisconnect) {
                tryConnectBest("换候选")
            }
        }, 400)
    }

    @SuppressLint("MissingPermission")
    private fun tryStart(g: BluetoothGatt, protocol: SoundProtocol): Boolean {
        return when (protocol) {
            SoundProtocol.FINDMY -> {
                val svc = g.getService(FINDMY_SOUND_SERVICE) ?: return false
                val ch = svc.getCharacteristic(FINDMY_CHAR)?.takeIf(::isWritable) ?: return false
                selectedProtocol = SoundProtocol.FINDMY
                activeChar = ch
                soundStarted = true
                // Blast several opcode variants — write ACK ≠ case will chirp
                blastSoundPayloads(g, ch, FINDMY_PAYLOADS, "FINDMY")
                true
            }
            SoundProtocol.DULT -> {
                val svc = g.getService(DULT_SOUND_SERVICE) ?: return false
                val ch = svc.getCharacteristic(DULT_CHAR)?.takeIf(::isWritable) ?: return false
                selectedProtocol = SoundProtocol.DULT
                activeChar = ch
                soundStarted = true
                blastSoundPayloads(g, ch, DULT_PAYLOADS, "DULT")
                true
            }
            SoundProtocol.AIRTAG -> {
                val svc = g.getService(AIRTAG_SOUND_SERVICE) ?: return false
                val ch = svc.getCharacteristic(AIRTAG_CHAR)?.takeIf(::isWritable) ?: return false
                selectedProtocol = SoundProtocol.AIRTAG
                activeChar = ch
                soundStarted = true
                blastSoundPayloads(g, ch, AIRTAG_PAYLOADS, "AIRTAG")
                true
            }
        }
    }

    private fun isWritable(ch: BluetoothGattCharacteristic): Boolean {
        val p = ch.properties
        return (p and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0 ||
            (p and BluetoothGattCharacteristic.PROPERTY_WRITE_NO_RESPONSE) != 0
    }

    /** Serialize every GATT operation. Acceptance alone does not prove peripheral completion. */
    private fun blastSoundPayloads(g: BluetoothGatt, ch: BluetoothGattCharacteristic,
        payloads: List<ByteArray>, label: String) {
        this.payloads = payloads
        writeIndex = 0
        post("⑤ 已找到 $label 发声特征，正在发送查找指令；实际发声未确认")
        val gen = sessionGeneration
        main.postDelayed(sessionTask(gen, g) { sendNext(g, ch) }, 400)
        stopRunnable = sessionTask(gen, g) {
            finish("⑤ 查找结束，已完成 $acknowledgedWrites 次写入；请以充电盒实际声音为准")
        }
        main.postDelayed(stopRunnable!!, SOUND_MS)
    }

    private fun sendNext(g: BluetoothGatt, ch: BluetoothGattCharacteristic) {
        if (writePending || intentionalDisconnect || !owns(g.device.address)) return
        val payload = payloads[writeIndex++ % payloads.size]
        writePending = true
        val accepted = try { writeRaw(g, ch, payload) } catch (t: Exception) {
            Log.w(TAG, "sound write rejected: ${t.javaClass.simpleName}")
            false
        }
        if (!accepted) {
            writePending = false
            finish("查找指令发送失败，蓝牙未受理写入；实际发声未确认")
            return
        }
        if (writePending) {
            writeTimeout = sessionTask(sessionGeneration, g) {
                finish("查找指令已提交，但写入结果超时；实际发声未确认")
            }
            main.postDelayed(writeTimeout!!, 3_000)
        }
    }

    @SuppressLint("MissingPermission")
    private fun writeRaw(g: BluetoothGatt, ch: BluetoothGattCharacteristic, value: ByteArray): Boolean {
        lastWrite = value
        val writeType = if ((ch.properties and BluetoothGattCharacteristic.PROPERTY_WRITE) != 0)
            BluetoothGattCharacteristic.WRITE_TYPE_DEFAULT else BluetoothGattCharacteristic.WRITE_TYPE_NO_RESPONSE
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            g.writeCharacteristic(ch, value, writeType) == android.bluetooth.BluetoothStatusCodes.SUCCESS
        } else {
            @Suppress("DEPRECATION")
            ch.value = value
            ch.writeType = writeType
            @Suppress("DEPRECATION")
            g.writeCharacteristic(ch)
        }
    }

    private fun finish(msg: String) {
        intentionalDisconnect = true
        // 结束即作废：所有带旧代次的延迟任务（换候选 / 错峰写 / 重触发 / 5s 进度）都不许再跑。
        sessionGeneration++
        cancelTimers()
        stopScanOnly()
        closeGatt()
        activeChar = null
        identity?.destroy()
        identity = null
        soundStarted = false
        selectedProtocol = null
        lastWrite = ByteArray(0)
        busy.set(false)
        // Terminal status belongs to the ended generation, not the invalidated queued progress.
        post(msg)
        statusCallback = null
    }

    private fun post(msg: String) {
        Log.e(TAG, msg)
        val callback = statusCallback ?: return
        val gen = sessionGeneration
        main.post {
            if (gen != sessionGeneration) return@post
            try {
                callback(msg)
            } catch (_: Throwable) {
            }
        }
    }

    companion object {
        private const val TAG = "HyperPods/FindCase"
        private const val SCAN_TIMEOUT_MS = 20_000L
        private const val SOUND_MS = 18_000L
        private const val RETRIGGER_MS = 2_500L

        private val FINDMY_SOUND_SERVICE = UUID.fromString("0000fd44-0000-1000-8000-00805f9b34fb")
        private val FINDMY_CHAR =
            UUID.fromString("4F860003-943B-49EF-BED4-2F730304427A")
        private val FINDMY_STOP = byteArrayOf(0x01, 0x01, 0x03)

        /** AirGuard + experimental variants (endian / alt start codes). */
        private val FINDMY_PAYLOADS = listOf(
            byteArrayOf(0x01, 0x00, 0x03), // AirGuard start
            byteArrayOf(0x01, 0x00, 0x01),
            byteArrayOf(0x00, 0x00, 0x03),
            byteArrayOf(0x03, 0x00, 0x01),
            byteArrayOf(0x01, 0x03),
            byteArrayOf(0x03, 0x00),
            byteArrayOf(0xAF.toByte())
        )

        private val DULT_SOUND_SERVICE =
            UUID.fromString("15190001-12F4-C226-88ED-2AC5579F2A85")
        private val DULT_CHAR =
            UUID.fromString("8E0C0001-1D68-FB92-BF61-48377421680E")
        private val DULT_PAYLOADS = listOf(
            byteArrayOf(0x00, 0x03), // Sound_Start LE 0x0300
            byteArrayOf(0x03, 0x00), // BE
            byteArrayOf(0x00, 0x01),
            byteArrayOf(0x01, 0x00),
            byteArrayOf(0x01, 0x03)
        )

        private val AIRTAG_SOUND_SERVICE =
            UUID.fromString("7DFC9000-7D1C-4951-86AA-8D9728F8D66C")
        private val AIRTAG_CHAR =
            UUID.fromString("7DFC9001-7D1C-4951-86AA-8D9728F8D66C")
        private val AIRTAG_PAYLOADS = listOf(
            byteArrayOf(0xAF.toByte()),
            byteArrayOf(0x01),
            byteArrayOf(0x00),
            byteArrayOf(0x01, 0x00, 0x03)
        )

        private val CCCD =
            UUID.fromString("00002902-0000-1000-8000-00805f9b34fb")
    }
}
