package io.github.romanvht.byedpi.autotune

import android.util.Log
import io.github.romanvht.byedpi.autotune.core.Strategy

/** Asks the parser of the bundled engine. Commands are never passed through a shell. */
internal object CommandValidator {
    private val available: Boolean by lazy {
        try {
            System.loadLibrary("byedpi")
            true
        } catch (e: UnsatisfiedLinkError) {
            Log.e("CommandValidator", "Engine library is unavailable", e)
            false
        }
    }

    fun accepts(strategy: Strategy): Boolean = available && nativeAccepts(strategy.tokens.toTypedArray())

    @JvmStatic
    private external fun nativeAccepts(args: Array<String>): Boolean
}
