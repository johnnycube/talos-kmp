package io.github.johnnycube.taloskmp.client

import okhttp3.Call
import okhttp3.EventListener
import okhttp3.OkHttpClient
import java.net.InetSocketAddress
import java.net.Proxy

/**
 * Takes the endpoint's host out of the names of OkHttp's threads. OkHttp names a thread for as long as it works for a
 * host: "OkHttp https://<host>/..." for a call, "OkHttp <host>" and the like for the tasks of a connection. It has no
 * switch for that, and every thread name can be read by whatever reads the process: a crash report, a profiler, the
 * event log of a phone.
 *
 * So the library renames the thread wherever its own code runs on it: the first interceptor (a call), the start of a
 * connect ([NeutralConnects]), every read and write of a connection's socket ([EndableSocket]). OkHttp puts the thread's
 * earlier name back when the work is done. The one task that runs none of our code is found by [sweep], shortly after a
 * write of the connection. What is left are moments: between OkHttp's naming and our code, or the sweep. TLS, SNI and
 * the check of the server's name know nothing of this.
 */
internal object ThreadNames {
    const val CALL = "talos-kmp call"
    const val CONNECT = "talos-kmp connect"
    const val CONNECTION = "talos-kmp connection"

    /** What OkHttp puts first in the names of its tasks, made as OkHttp makes it: a shrinker may rename its class. */
    private val OKHTTP = OkHttpClient::class.java.name.removePrefix("okhttp3.").removeSuffix("Client")

    /**
     * Renames the current thread to [neutral] when its name has [host] as OkHttp writes it: after a space, or in a URL.
     * Any other thread keeps its name: a socket is also written from threads that are not OkHttp's. Returns whether it
     * had the host.
     */
    fun hide(host: String, neutral: String): Boolean {
        val thread = Thread.currentThread()
        val name = thread.name
        val shown = " $host" in name || "//$host" in name || "//[$host]" in name
        if (shown) thread.name = neutral
        return shown
    }

    /**
     * Renames every thread that is named as OkHttp names a task of a connection to [host], from outside. One task runs
     * none of our code: "<connection> onSettings", after the peer's SETTINGS frame. It takes no time, but its thread may
     * then wait for OkHttp's next timer, minutes away, and keeps the name of its last task while it does.
     */
    fun sweep(host: String) {
        val task = Regex("${Regex.escape(OKHTTP)} ${Regex.escape(host)}(\\[\\d+])?( \\w+)?")
        val root = generateSequence(Thread.currentThread().threadGroup) { it.parent }.last()
        // Threads may start meanwhile; what does not fit is left out, and the next sweep finds it.
        val threads = arrayOfNulls<Thread>(root.activeCount() + 16)
        root.enumerate(threads, true)
        for (thread in threads) if (thread != null && task.matches(thread.name)) thread.name = CONNECTION
    }
}

/** A connect runs in a task of its own, named after the host; this is the first of our code in it. */
internal object NeutralConnects : EventListener() {
    override fun connectStart(call: Call, inetSocketAddress: InetSocketAddress, proxy: Proxy) {
        ThreadNames.hide(call.request().url.host, ThreadNames.CONNECT)
    }
}
