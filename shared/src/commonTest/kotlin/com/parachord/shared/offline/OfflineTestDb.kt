package com.parachord.shared.offline

import app.cash.sqldelight.db.SqlDriver

internal expect fun createOfflineTestSqlDriver(): SqlDriver
