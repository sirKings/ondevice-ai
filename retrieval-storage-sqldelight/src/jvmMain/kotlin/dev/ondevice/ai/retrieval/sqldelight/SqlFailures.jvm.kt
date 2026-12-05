package dev.ondevice.ai.retrieval.sqldelight

import java.sql.SQLException

internal actual fun isSqlFailure(failure: Exception): Boolean = failure is SQLException
