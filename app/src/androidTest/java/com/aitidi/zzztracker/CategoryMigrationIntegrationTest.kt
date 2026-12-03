package com.aitidi.zzztracker

import android.content.Context
import android.net.Uri
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.aitidi.zzztracker.data.db.AchievementEntity
import com.aitidi.zzztracker.data.db.AppDatabase
import com.aitidi.zzztracker.data.repo.*
import com.aitidi.zzztracker.viewmodel.loadCategorySelection
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class CategoryMigrationIntegrationTest {
    @Test
    fun catalogUpgradeAdds34AndRemovesRetiredAchievementWhilePreservingProgress() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        try {
            val dao = database.achievementDao()
            val repository = TrackerRepository(context, dao)
            repository.ensureSeeded()
            val catalog = dao.getAll()
            val retained = catalog.first { it.version == "v3.0" }
            val newIds = catalog.filter { it.version == "v3.4" }.map { it.id }
            assertTrue(newIds.isNotEmpty())
            val retired = AchievementEntity(
                id = "9d447213b6349364a86d6e2554a664ea740efd07",
                name = "伟大「连邦」计划",
                description = "「布连邦」账号等级达到45级。",
                version = "v3.0",
                category = "绳匠业务",
                progress = true,
            )
            dao.deleteByIds(newIds)
            dao.upsertAll(listOf(retained.copy(progress = true), retired))

            repository.ensureSeeded()

            val upgraded = dao.getAll()
            val expectedProgress = catalog.associate { it.id to (it.id == retained.id) }
            assertEquals(expectedProgress, upgraded.associate { it.id to it.progress })
        } finally {
            database.close()
        }
    }

    @Test
    fun upgradeAndOldBackupRoundTripPreserveEveryProgressFlag() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val json = Json { ignoreUnknownKeys = true }
        val index = json.decodeFromString<VersionIndex>(context.assets.open("data/index.json").bufferedReader().use { it.readText() })
        val old = index.versions.flatMap { version ->
            json.decodeFromString<VersionPayload>(context.assets.open(version.file).bufferedReader().use { it.readText() }).items
        }.mapIndexed { i, raw -> raw.toEntity().copy(category = raw.分类 ?: raw.category!!, progress = i % 3 == 0) }
        val expected = old.associate { it.id to it.progress }
        // Derived from the bundled catalog so new version packs don't break the test.
        val mergedCategoryCount = old.count { it.category in setOf("布亚斯特", "罗斯凯利法") }
        assertTrue(mergedCategoryCount > 0)
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val backup = File.createTempFile("category-migration-", ".json", context.cacheDir)
        try {
            val dao = database.achievementDao()
            dao.upsertAll(old)
            val repository = TrackerRepository(context, dao)
            // Export in the old database state: the persisted category still contains 布亚斯特.
            repository.exportProgressToUri(Uri.fromFile(backup))
            repeat(2) {
                repository.ensureSeeded()
                val migrated = dao.getAll()
                assertEquals(expected, migrated.associate { item -> item.id to item.progress })
                assertEquals(mergedCategoryCount, migrated.count { item -> item.category == "罗斯凯利法" })
                assertFalse(migrated.any { item -> item.category == "布亚斯特" })
            }
            repository.resetAllProgress()
            assertTrue(dao.getAll().none { it.progress })
            val imported = repository.importProgressFromUri(Uri.fromFile(backup))
            assertEquals(expected.size, imported.applied)
            assertEquals(expected.size, imported.source)
            assertEquals(expected, dao.getAll().associate { it.id to it.progress })
            assertEquals(mergedCategoryCount, dao.getAll().count { it.category == "罗斯凯利法" })
        } finally {
            database.close()
            backup.delete()
        }
    }

    @Test
    fun rejectedImportLeavesProgressUntouched() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val database = Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java).build()
        val file = File.createTempFile("invalid-import-", ".json", context.cacheDir)
        try {
            val dao = database.achievementDao()
            val repository = TrackerRepository(context, dao)
            repository.ensureSeeded()
            val first = dao.getAll().first()
            dao.updateProgress(first.id, true)
            val before = dao.getAll().associate { it.id to it.progress }
            for (content in listOf("", "{}", "{\"items\": []}", "{\"items\": [{\"id\": \"missing\", \"progress\": true}]}")) {
                file.writeText(content)
                assertThrows(InvalidImportException::class.java) {
                    runBlocking { repository.readImportFromUri(Uri.fromFile(file)) }
                }
                assertEquals(before, dao.getAll().associate { it.id to it.progress })
            }
        } finally {
            database.close()
            file.delete()
        }
    }

    @Test
    fun savedLegacyFilterIsMigratedAndPersistedOnce() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val prefs = context.getSharedPreferences("category_migration_test", Context.MODE_PRIVATE)
        try {
            prefs.edit().putString("selectedCategories", "布亚斯特\u001F罗斯凯利法\u001F作战技巧").commit()
            val expected = setOf("罗斯凯利法", "作战技巧")
            assertEquals(expected, loadCategorySelection(prefs))
            assertEquals(expected, prefs.getString("selectedCategories", "")!!.split("\u001F").toSet())
            assertEquals(expected, loadCategorySelection(prefs))
        } finally {
            prefs.edit().clear().commit()
        }
    }
}
