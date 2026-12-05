package dev.ondevice.ai.retrieval.sqldelight

import android.database.SQLException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLException
