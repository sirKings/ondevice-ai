package dev.ondevice.ai.sessions.sqldelight

import java.sql.SQLException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLException
