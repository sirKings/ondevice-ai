package dev.ondevice.ai.retrieval.sqldelight

import co.touchlab.sqliter.interop.SQLiteException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLiteException
