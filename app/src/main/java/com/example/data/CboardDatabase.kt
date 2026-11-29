package com.example.data

import android.content.Context
import androidx.room.Dao
import androidx.room.Database
import androidx.room.Entity
import androidx.room.Index
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.PrimaryKey
import androidx.room.Query
import androidx.room.Room
import androidx.room.RoomDatabase
import kotlinx.coroutines.flow.Flow

@Entity(
    tableName = "key_vault_contacts",
    indices = [Index(value = ["pairTag"], unique = true)]
)
data class KeyVaultContactEntity(
    @PrimaryKey val id: String,
    val pairTag: String,
    val encryptedAlias: String,
    val encryptedPublicKey: String,
    val fingerprint: String,
    val verifiedViaQr: Boolean,
    val isSandboxPeer: Boolean = false,
    val createdAt: Long,
    val lastUsedAt: Long
)

@Entity(
    tableName = "personal_dictionary",
    indices = [Index(value = ["wordHash", "languageCode"], unique = true)]
)
data class PersonalDictionaryEntity(
    @PrimaryKey(autoGenerate = true) val id: Long = 0,
    val wordHash: String,
    val encryptedWord: String,
    val languageCode: String,
    val frequency: Int,
    val updatedAt: Long
)

@Dao
interface KeyVaultDao {
    @Query("SELECT * FROM key_vault_contacts ORDER BY lastUsedAt DESC")
    fun observeContacts(): Flow<List<KeyVaultContactEntity>>

    @Query("SELECT * FROM key_vault_contacts ORDER BY lastUsedAt DESC")
    suspend fun getAllOnce(): List<KeyVaultContactEntity>

    @Query("SELECT * FROM key_vault_contacts WHERE pairTag = :pairTag LIMIT 1")
    suspend fun getByPairTag(pairTag: String): KeyVaultContactEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertContact(contact: KeyVaultContactEntity)

    @Query("UPDATE key_vault_contacts SET lastUsedAt = :timestamp WHERE id = :id")
    suspend fun touchContact(id: String, timestamp: Long)

    @Query("DELETE FROM key_vault_contacts WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM key_vault_contacts")
    suspend fun clearAll()
}

@Dao
interface PersonalDictionaryDao {
    @Query("SELECT * FROM personal_dictionary ORDER BY frequency DESC, updatedAt DESC")
    fun observeAll(): Flow<List<PersonalDictionaryEntity>>

    @Query("SELECT * FROM personal_dictionary ORDER BY frequency DESC, updatedAt DESC")
    suspend fun getAllOnce(): List<PersonalDictionaryEntity>

    @Query("SELECT * FROM personal_dictionary WHERE wordHash = :wordHash AND languageCode = :languageCode LIMIT 1")
    suspend fun findByHash(wordHash: String, languageCode: String): PersonalDictionaryEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsertEntry(entry: PersonalDictionaryEntity)

    @Query("DELETE FROM personal_dictionary WHERE id = :id")
    suspend fun deleteById(id: Long)

    @Query("DELETE FROM personal_dictionary")
    suspend fun clearAll()
}

@Database(
    entities = [KeyVaultContactEntity::class, PersonalDictionaryEntity::class],
    version = 1,
    exportSchema = false
)
abstract class CboardDatabase : RoomDatabase() {
    abstract fun keyVaultDao(): KeyVaultDao
    abstract fun personalDictionaryDao(): PersonalDictionaryDao

    companion object {
        @Volatile
        private var INSTANCE: CboardDatabase? = null

        fun getInstance(context: Context): CboardDatabase {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Room.databaseBuilder(
                    context.applicationContext,
                    CboardDatabase::class.java,
                    "cboard_vault.db"
                ).build().also { INSTANCE = it }
            }
        }
    }
}
