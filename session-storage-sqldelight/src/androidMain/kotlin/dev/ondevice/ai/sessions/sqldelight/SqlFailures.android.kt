package dev.ondevice.ai.sessions.sqldelight

import android.database.SQLException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLException
