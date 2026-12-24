package io.github.romanvht.byedpi.autotune

import io.github.romanvht.byedpi.services.TestService

/** The ordinary test and the generator share one engine, so only one of them may run. */
object TestSessions {
    val isRunning: Boolean get() = TestService.isRunning || AutotuneService.isRunning
}
