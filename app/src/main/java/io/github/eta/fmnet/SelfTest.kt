package io.github.eta.fmnet

import io.github.eta.fmnet.Account
import io.github.eta.fmnet.SmbFs
import io.github.eta.fmnet.WebDavFs
import java.io.File

/**
 * End-to-end write capability probe against one account. Exercises exactly the code paths the
 * file-manager hooks use (mkdir / upload / rename / copy / download / delete).
 */
object SelfTest {

    fun run(account: Account): String {
        val log = StringBuilder()
        val fs = if (account.isWebDav) WebDavFs(account) else SmbFs(account)
        val base = "eta-selftest"
        val probe = "probe.txt"
        val renamed = "probe-renamed.txt"
        val copied = "probe-copy.txt"
        val payload = "eta fmnet write test ${System.currentTimeMillis()}".toByteArray()
        var tmp: File? = null
        var ok = true

        fun step(name: String, block: () -> Unit) {
            val t0 = System.currentTimeMillis()
            try {
                block()
                log.append("✓ ").append(name).append(" (").append(System.currentTimeMillis() - t0).append("ms)\n")
            } catch (t: Throwable) {
                ok = false
                log.append("✗ ").append(name).append("：").append(t.message ?: t.javaClass.simpleName).append("\n")
            }
        }

        step("建目录") { fs.mkdir(base) }
        step("上传") {
            fs.create("$base/$probe", true).use { it.write(payload) }
        }
        step("列目录") {
            val names = fs.list(base).map { it.name }
            if (probe !in names) throw IllegalStateException("列表里没有 $probe，实际：$names")
        }
        step("重命名") { fs.rename("$base/$probe", "$base/$renamed") }
        step("复制") {
            try {
                fs.copy("$base/$renamed", "$base/$copied")
            } catch (t: Throwable) {
                // fall back to stream copy for servers without server-side COPY
                fs.open("$base/$renamed").use { input ->
                    fs.create("$base/$copied", true).use { out -> input.copyTo(out) }
                }
            }
        }
        step("下载校验") {
            tmp = File.createTempFile("selftest", ".bin")
            fs.open("$base/$copied").use { input ->
                tmp!!.outputStream().use { input.copyTo(it) }
            }
            val got = tmp!!.readBytes()
            if (!got.contentEquals(payload)) throw IllegalStateException("内容不一致（${got.size} vs ${payload.size}）")
        }
        step("删除文件") {
            fs.delete("$base/$renamed", false)
            fs.delete("$base/$copied", false)
        }
        step("删除目录") { fs.delete(base, true) }
        step("清理") {
            tmp?.delete()
            fs.close()
        }

        return (if (ok) "写入自检通过" else "写入自检失败") + "\n" + log.toString().trimEnd()
    }
}
