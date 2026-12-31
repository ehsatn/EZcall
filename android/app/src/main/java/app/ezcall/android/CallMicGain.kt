package app.ezcall.android

import android.media.AudioDeviceInfo
import android.media.AudioManager
import app.ezcall.android.DirectCallPaths.Port

/** Only a separately controllable physical mic may be attenuated. Never change the modem or mix gain. */
internal class CallMicGain(private val ports: Ports) {
    interface Ports {
        fun activeMic(): Int
        fun read(id: Int): Level
        fun write(id: Int, level: Int)
    }

    data class Level(val value: Int, val min: Int, val max: Int, val step: Int) {
        fun target(): Int? {
            // AudioGain units are millibels. Round toward greater attenuation.
            if (value !in min..max || step <= 0 || value.toLong() - min < 6000L) return null
            return (min + (value.toLong() - 6000L - min) / step * step).toInt()
        }
    }

    private data class Change(val id: Int, val before: Int, val target: Int)
    private var change: Change? = null
    val pending get() = change != null

    fun attenuate() {
        check(!pending)
        val id = ports.activeMic()
        val level = ports.read(id)
        val target = checkNotNull(level.target())
        change = Change(id, level.value, target)
        try {
            ports.write(id, target)
            check(verified())
        } catch (error: Exception) {
            restore()
            throw error
        }
    }

    fun verified(): Boolean {
        val applied = change ?: return false
        return runCatching {
            ports.activeMic() == applied.id && ports.read(applied.id).value == applied.target
        }.getOrDefault(false)
    }

    fun restore(): Boolean {
        val applied = change ?: return true
        return runCatching {
            if (runCatching { ports.read(applied.id).value }.getOrNull() != applied.before) {
                ports.write(applied.id, applied.before)
                check(ports.read(applied.id).value == applied.before)
            }
            change = null
            true
        }.getOrDefault(false)
    }

    /** Optional system APIs in the privileged helper. Reject absent, mixed or ambiguous routes. */
    class AndroidPorts(private val manager: AudioManager) : Ports {
        private fun Any.get(name: String) = checkNotNull(javaClass.getMethod(name).invoke(this))
        private fun Any.number(name: String) = get(name) as Int
        private fun Any.array(name: String) = (get(name) as Array<*>).map { checkNotNull(it) }

        private fun list(name: String, generation: IntArray = IntArray(1)): List<Any> {
            // AudioManager caches port configurations even after a successful gain write.
            val result = ArrayList<Any>()
            val system = Class.forName("android.media.AudioSystem")
            check(system.getMethod(name, ArrayList::class.java, IntArray::class.java)
                .invoke(null, result, generation) == 0) { name }
            return result
        }

        // The Samsung recorder probes need a fresh, uncached view after starting capture.
        fun modemOutputs(): List<AudioDeviceInfo> {
            val device = Class.forName("android.media.AudioDevicePort")
            val ctor = AudioDeviceInfo::class.java.getDeclaredConstructor(device).apply { isAccessible = true }
            return list("listAudioPorts").filter(device::isInstance).map { ctor.newInstance(it) }
                .filter { it.isSink && it.type == AudioDeviceInfo.TYPE_TELEPHONY && it.id > 0 }
        }

        // Inspect the graph independently of patches(), which requires a public TX device.
        // Keep identifiers inside this method and never use these observations to open a stream.
        fun a32Snapshot(): A32TxTrace.Snapshot {
            val publicTx = runCatching {
                manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).count { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            }.getOrNull()
            val generation = IntArray(1)
            val ports = runCatching { list("listAudioPorts", generation) }.getOrNull()
                ?: return A32TxTrace.Snapshot(publicTx)
            val device = Class.forName("android.media.AudioDevicePort")
            val devices = ports.filter(device::isInstance)
            val raw = runCatching {
                val ctor = AudioDeviceInfo::class.java.getDeclaredConstructor(device).apply { isAccessible = true }
                devices.map { ctor.newInstance(it) }.filter {
                    it.isSink && it.type == AudioDeviceInfo.TYPE_TELEPHONY && it.id > 0
                }.map { it.id }.toSet()
            }.getOrNull()
            val native = runCatching {
                val tx = Class.forName("android.media.AudioSystem").getField("DEVICE_OUT_TELEPHONY_TX").getInt(null)
                devices.filter { it.number("type") == tx }.map { it.number("id") }.filter { it > 0 }.toSet()
            }.getOrNull()
            val partial = A32TxTrace.Snapshot(publicTx, raw?.size, native?.size)
            if (raw == null && native == null) return partial
            return runCatching {
                val txIds = raw.orEmpty() + native.orEmpty()
                val byId = ports.associateBy { it.number("id") }
                val patchGeneration = IntArray(1)
                val patches = list("listAudioPatches", patchGeneration)
                check(generation[0] == patchGeneration[0])
                val mix = Class.forName("android.media.AudioMixPort")
                val txPatches = patches.filter { patch ->
                    patch.array("sinks").any { it.get("port").number("id") in txIds }
                }
                val sources = txPatches.flatMap { it.array("sources") }
                    .map { byId.getValue(it.get("port").number("id")) }
                partial.copy(activeTx = txPatches.size, mixToTx = sources.count(mix::isInstance),
                    deviceToTx = sources.count(device::isInstance))
            }.getOrDefault(partial)
        }

        // Type codes only. Do not retain Android port IDs, device addresses or product names.
        fun outputGraph(): Map<String, String> {
            val result = linkedMapOf<String, String>()
            result["public"] = runCatching {
                OutputSurvey.bounded(manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                    .map { "t${it.type.coerceIn(0, 255)}" }.distinct(), 220)
            }.getOrDefault("unavailable")
            val generation = IntArray(1)
            val ports = runCatching { list("listAudioPorts", generation) }.getOrNull()
            val device = Class.forName("android.media.AudioDevicePort")
            val mix = Class.forName("android.media.AudioMixPort")
            val raw = runCatching {
                checkNotNull(ports).filter(device::isInstance).mapNotNull { port ->
                    val type = port.number("type")
                    // Negative types identify input devices.
                    if (type <= 0) null else port.number("id") to "x${type.toString(16)}"
                }.toMap()
            }.getOrNull()
            result["raw"] = raw?.let { OutputSurvey.bounded(it.values.distinct(), 320) } ?: "unavailable"
            result["patches"] = runCatching {
                val byId = checkNotNull(ports).associateBy { it.number("id") }
                val patchGeneration = IntArray(1)
                val patches = list("listAudioPatches", patchGeneration)
                check(generation[0] == patchGeneration[0])
                val routes = patches.flatMap { patch ->
                    val sources = patch.array("sources").map {
                        val port = byId[it.get("port").number("id")]
                        when {
                            mix.isInstance(port) -> "mix"
                            device.isInstance(port) -> "device"
                            else -> "unknown"
                        }
                    }
                    patch.array("sinks").flatMap { sink ->
                        val id = sink.get("port").number("id")
                        val target = when {
                            mix.isInstance(byId[id]) -> "mix"
                            else -> raw?.get(id) ?: "unknown"
                        }
                        sources.map { "$it.$target" }
                    }
                }
                OutputSurvey.bounded(routes.distinct(), 400)
            }.getOrDefault("unavailable")
            return result
        }

        fun patches(): List<DirectCallPaths.Patch> {
            val phone = manager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS)
                .filter { it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            val rx = phone.single { it.isSource }.id
            val tx = phone.single { it.isSink }.id
            // AudioSystem patch endpoints can be bare AudioPort handles. Resolve the real
            // port type using the matching generation, never a cached or older port list.
            val portGeneration = IntArray(1)
            val patchGeneration = IntArray(1)
            val ports = list("listAudioPorts", portGeneration).associateBy { it.number("id") }
            val patches = list("listAudioPatches", patchGeneration)
            check(portGeneration[0] == patchGeneration[0]) { "generation" }
            val mix = Class.forName("android.media.AudioMixPort")
            val device = Class.forName("android.media.AudioDevicePort")
            fun endpoint(config: Any): Port {
                val id = config.get("port").number("id")
                val port = checkNotNull(ports[id]) { "unresolved" }
                if (mix.isInstance(port)) return Port.MIX
                // Never treat an unrecognized device as a mixer.
                check(device.isInstance(port)) { "port type" }
                return when (id) {
                    rx -> Port.RX
                    tx -> Port.TX
                    else -> Port.DEVICE
                }
            }
            return patches.map {
                DirectCallPaths.Patch(it.array("sources").map(::endpoint), it.array("sinks").map(::endpoint))
            }
        }

        override fun activeMic(): Int {
            val devices = manager.getDevices(AudioManager.GET_DEVICES_INPUTS or AudioManager.GET_DEVICES_OUTPUTS).associateBy { it.id }
            val tx = devices.values.single { it.isSink && it.type == AudioDeviceInfo.TYPE_TELEPHONY }
            val sources = list("listAudioPatches").filter { patch ->
                patch.array("sinks").any { it.get("port").number("id") == tx.id }
            }.flatMap { it.array("sources") }
            val source = sources.single().get("port").number("id")
            val mic = devices.getValue(source)
            check(mic.isSource && mic.type == AudioDeviceInfo.TYPE_BUILTIN_MIC)
            return source
        }

        private fun port(id: Int): Any {
            check(manager.getDevices(AudioManager.GET_DEVICES_INPUTS).any {
                it.id == id && it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC
            })
            return list("listAudioPorts").single { it.number("id") == id }
        }

        override fun read(id: Int): Level {
            val port = port(id)
            val gain = port.array("gains").single()
            val active = port.get("activeConfig").get("gain")
            check(gain.number("mode") and JOINT != 0 && active.number("mode") == JOINT)
            return Level((active.get("values") as IntArray).single(), gain.number("minValue"),
                gain.number("maxValue"), gain.number("stepValue"))
        }

        override fun write(id: Int, level: Int) {
            val port = port(id)
            val gain = port.array("gains").single()
            val mask = port.get("activeConfig").get("gain").number("channelMask")
            val int = Integer.TYPE
            val config = gain.javaClass.getMethod("buildConfig", int, int, IntArray::class.java, int)
                .invoke(gain, JOINT, mask, intArrayOf(level), 0)
            val set = AudioManager::class.java.getMethod("setAudioPortGain",
                Class.forName("android.media.AudioPort"), Class.forName("android.media.AudioGainConfig"))
            check(set.invoke(null, port, config) == 0)
        }

        private companion object { const val JOINT = 1 }
    }
}
