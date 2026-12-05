package dev.ondevice.ai.sessions.sqldelight

import co.touchlab.sqliter.interop.SQLiteException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLiteException
