package com.zaneschepke.wireguardautotunnel.util.extensions

import kotlin.time.Duration
import kotlinx.coroutines.FlowPreview
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.debounce
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map

/**
 * Passes `true` through immediately, but only passes `false` through after the upstream has held
 * `false` continuously for [timeout] with no intervening `true`.
 *
 * The very first value collected is always passed through immediately, regardless of its value. The
 * hold only protects against a previously-confirmed `true` flapping to `false` and back.
 */
fun Flow<Boolean>.debounceFalling(timeout: Duration): Flow<Boolean> = channelFlow {
    var isFirst = true
    collectLatest { value ->
        if (value || isFirst) {
            isFirst = false
            send(value)
        } else {
            delay(timeout)
            send(false)
        }
    }
}

/**
 * Passes a value through once it has held for [normal], or for [longer] while [useLonger] is true.
 * When [useLonger] turns false, the current value passes after [normal].
 */
@OptIn(FlowPreview::class)
fun <T> Flow<T>.settle(normal: Duration, longer: Duration, useLonger: Flow<Boolean>): Flow<T> =
    combine(this, useLonger) { value, isLonger -> value to isLonger }
        .debounce { (_, isLonger) -> if (isLonger) longer else normal }
        .map { it.first }
        .distinctUntilChanged()

/**
 * Passes a present value through immediately, but only passes its loss through once it has stayed
 * gone for [timeout]. A head unit that drops its Wi-Fi and rejoins seconds later would otherwise
 * restart the tunnel between attempts, which is what stopped it connecting in the first place. The
 * very first value always passes through, so startup is not delayed.
 */
fun <T> Flow<T?>.holdLastPresent(timeout: Duration): Flow<T?> = channelFlow {
    var isFirst = true
    collectLatest { value ->
        val first = isFirst
        isFirst = false
        if (value != null || first) {
            send(value)
        } else {
            delay(timeout)
            send(null)
        }
    }
}
