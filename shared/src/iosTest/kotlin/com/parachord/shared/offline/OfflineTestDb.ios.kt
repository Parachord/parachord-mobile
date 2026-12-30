package com.parachord.shared.offline

import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.parachord.shared.db.ParachordDb
import com.parachord.shared.platform.randomUUID

internal actual fun createOfflineTestSqlDriver(): SqlDriver =
    NativeSqliteDriver(
        schema = ParachordDb.Schema,
        name = "offline-test-${randomUUID()}.db",
        onConfiguration = { config -> config.copy(inMemory = true) },
    )
