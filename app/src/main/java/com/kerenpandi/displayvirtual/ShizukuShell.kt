package com.kerenpandi.displayvirtual

import android.content.pm.PackageManager
import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

object ShizukuShell {
    fun available(): Boolean = runCatching { Shizuku.pingBinder() }.getOrDefault(false)

    fun granted(): Boolean = runCatching {
        available() && Shizuku.checkSelfPermission() == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    fun run(command: String): String {
        check(granted()) { "Izin Shizuku belum diberikan." }
        // Shizuku 13 keeps newProcess private. Use reflection for this
        // prototype; a dedicated UserService is the production path.
        val method = Shizuku::class.java.getDeclaredMethod(
            "newProcess",
            Array<String>::class.java,
            Array<String>::class.java,
            String::class.java
        ).apply { isAccessible = true }

        val remote = method.invoke(null, arrayOf("sh", "-c", command), null, null)
            ?: error("Shizuku tidak mengembalikan proses shell.")

        fun stream(name: String) =
            remote.javaClass.getMethod(name).invoke(remote) as java.io.InputStream

        val output = BufferedReader(InputStreamReader(stream("getInputStream"))).use { it.readText() }
        val error = BufferedReader(InputStreamReader(stream("getErrorStream"))).use { it.readText() }
        val code = (remote.javaClass.getMethod("waitFor").invoke(remote) as Number).toInt()
        if (code != 0) throw IllegalStateException(error.ifBlank { "Perintah gagal ($code)." })
        return output.ifBlank { error }
    }
}
