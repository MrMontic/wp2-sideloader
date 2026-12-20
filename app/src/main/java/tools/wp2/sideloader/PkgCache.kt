package tools.wp2.sideloader

import java.io.File
import tools.wp2.sideloader.wire.hex
import tools.wp2.sideloader.wire.inspectPackage

/**
 * Local cache of installed `.wp2app` app packages on the phone (`filesDir/pkg_cache/`).
 * Enables instant slot-based app reordering on the watch WITHOUT reinstalling or modifying the App Loader!
 */
class PkgCache(private val root: File) {
    private fun fileFor(name: String): File = File(root, "${name.toByteArray(Charsets.UTF_8).hex()}.wp2app")

    @Synchronized
    fun save(name: String, bytes: ByteArray) {
        val ins = inspectPackage(bytes) ?: return
        if (!ins.header.isApp || !ins.crcValid) return
        root.mkdirs()
        val target = fileFor(name)
        val tmp = File(root, "${target.name}.tmp")
        tmp.writeBytes(bytes)
        tmp.renameTo(target)
    }

    @Synchronized
    fun loadVerified(name: String): ByteArray? {
        val f = fileFor(name)
        if (!f.isFile) return null
        val bytes = runCatching { f.readBytes() }.getOrNull() ?: return null
        val ins = inspectPackage(bytes) ?: return null
        return if (ins.header.isApp && ins.header.name == name && ins.crcValid) bytes else null
    }

    @Synchronized
    fun has(name: String): Boolean = fileFor(name).isFile

    @Synchronized
    fun cachedNames(): Set<String> {
        val files = root.listFiles() ?: return emptySet()
        val out = mutableSetOf<String>()
        for (f in files) {
            if (!f.isFile || !f.name.endsWith(".wp2app")) continue
            val bytes = runCatching { f.readBytes() }.getOrNull() ?: continue
            val ins = inspectPackage(bytes) ?: continue
            if (ins.header.isApp && ins.crcValid) out += ins.header.name
        }
        return out
    }

    @Synchronized
    fun count(): Int = root.listFiles()?.count { it.isFile && it.name.endsWith(".wp2app") } ?: 0

    @Synchronized
    fun clear() {
        root.listFiles()?.forEach { runCatching { it.delete() } }
    }
}
