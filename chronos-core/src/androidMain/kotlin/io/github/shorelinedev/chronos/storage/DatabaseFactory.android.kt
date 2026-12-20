package io.github.shorelinedev.chronos.storage

import androidx.room3.Room
import androidx.sqlite.driver.bundled.BundledSQLiteDriver
import io.github.shorelinedev.chronos.PlatformSupport
import kotlinx.coroutines.Dispatchers

internal actual fun createRoomDatabase(support: PlatformSupport): ChronosDatabase {
    val context = support.context
    val dbFile = context.getDatabasePath("chronos_work.db")
    return Room.databaseBuilder<ChronosDatabase>(
        context = context,
        name = dbFile.absolutePath,
    ).setDriver(driver = BundledSQLiteDriver())
        .fallbackToDestructiveMigrationOnDowngrade(dropAllTables = true)
        .setQueryCoroutineContext(context = Dispatchers.IO)
        .build()
}
