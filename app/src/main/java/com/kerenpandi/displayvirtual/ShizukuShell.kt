package com.kerenpandi.displayvirtual

import rikka.shizuku.Shizuku
import java.io.BufferedReader
import java.io.InputStreamReader

object ShizukuShell {
    fun available(): Boolean = Shizuku.pingBinder()
    fun granted(): Boolean = available() && Shizuku.checkSelfPermission() == android.content.pm.PackageManager.PERMISSION_GRANTED
    fun run(command: String): String {
        check(granted()) { "Izin Shizuku belum diberikan." }
        val process = Shizuku.newProcess(arrayOf("sh", "-c", command), null, null)
        val output = BufferedReader(InputStreamReader(process.inputStream)).readText()
        val error = BufferedReader(InputStreamReader(process.errorStream)).readText()
        val code = process.waitFor()
        if (code != 0) throw IllegalStateException(error.ifBlank { "Perintah gagal ($code)." })
        return output.ifBlank { error }
    }
}
