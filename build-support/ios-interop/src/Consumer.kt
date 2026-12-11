@file:OptIn(kotlinx.cinterop.ExperimentalForeignApi::class)

package consumer

import kotlinx.cinterop.COpaquePointer
import kotlinx.cinterop.StableRef
import kotlinx.cinterop.asStableRef
import kotlinx.cinterop.staticCFunction
import probe.odi_probe_start
import probe.odi_probe_utf8_count

// A plain Kotlin API, compiled independently from the C/Swift producer.
public fun probeUtf8Count(text: String): Int = odi_probe_utf8_count(text)

public fun probeAsync() {
    val callback = StableRef.create<(Int) -> Unit> { value ->
        check(value == 17)
        println("SWIFT_ASYNC_CALLBACK_PASS=$value")
    }
    odi_probe_start(
        callback.asCPointer(),
        staticCFunction { context: COpaquePointer?, value: Int ->
            checkNotNull(context).asStableRef<(Int) -> Unit>().let { ref ->
                ref.get()(value)
                ref.dispose()
            }
        },
    )
}

public fun main() {
    check(probeUtf8Count("Swift + Kotlin") == 14)
    println("SWIFT_SYNC_C_ABI_PASS")
    probeAsync()
    platform.posix.sleep(2u)
}
